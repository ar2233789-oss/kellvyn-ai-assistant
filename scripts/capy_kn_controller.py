#!/usr/bin/env python3
"""Durable Capy thread dispatcher and recovery controller for the KN Laboratory.

Uses only Python's standard library. It never stores or prints API credentials.
The mission state is committed to Git so a replacement runner can resume.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from urllib.parse import urlencode
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
STATE_PATH = ROOT / "docs" / "agent-control" / "active-mission.json"
API_BASE = "https://api.capy.ai/api/v1"
VALID_STATUSES = {"working", "waiting", "idle", "failed", "archived"}


class ControllerError(RuntimeError):
    pass


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def required_env(name: str) -> str:
    value = os.environ.get(name, "").strip()
    if not value:
        raise ControllerError(f"Missing required configuration: {name}")
    return value


def api(method: str, path: str, payload: dict[str, Any] | None = None) -> dict[str, Any]:
    token = required_env("CAPY_API_KEY")
    data = None if payload is None else json.dumps(payload).encode("utf-8")
    request = urllib.request.Request(
        API_BASE + path,
        data=data,
        method=method,
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/json",
            "Content-Type": "application/json",
            "User-Agent": "KN-Laboratory-Recovery-Controller/1.0",
        },
    )
    for attempt in range(4):
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                raw = response.read().decode("utf-8")
                return json.loads(raw) if raw else {}
        except urllib.error.HTTPError as exc:
            if exc.code in {500, 502, 503, 504} and attempt < 3:
                time.sleep(2 ** attempt)
                continue
            if exc.code == 429 and attempt < 3:
                retry_after = exc.headers.get("Retry-After", "5")
                try:
                    delay = max(1, min(int(retry_after), 90))
                except ValueError:
                    delay = 5
                time.sleep(delay)
                continue
            if exc.code == 401:
                raise ControllerError("Capy authentication expired or revoked; human reauthentication is required.") from None
            # Do not echo arbitrary remote error bodies into Actions logs.
            exc.read()
            raise ControllerError(f"Capy API returned HTTP {exc.code}; inspect the Capy project and API permissions.") from None
        except (urllib.error.URLError, TimeoutError) as exc:
            if attempt < 3:
                time.sleep(2 ** attempt)
                continue
            raise ControllerError(f"Capy API is temporarily unreachable: {exc}") from None
        except json.JSONDecodeError:
            raise ControllerError("Capy API returned invalid JSON.") from None
    raise ControllerError("Capy API retry limit reached.")


def read_state() -> dict[str, Any]:
    if not STATE_PATH.exists():
        raise ControllerError(f"Mission state does not exist: {STATE_PATH.relative_to(ROOT)}")
    try:
        state = json.loads(STATE_PATH.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise ControllerError(f"Mission state is unreadable: {exc}") from None
    if state.get("schema") != "kn-capy-mission/v1":
        raise ControllerError("Unsupported mission-state schema.")
    return state


def write_state(state: dict[str, Any]) -> None:
    STATE_PATH.parent.mkdir(parents=True, exist_ok=True)
    state["updated_at_utc"] = utc_now()
    temporary = STATE_PATH.with_suffix(".json.tmp")
    temporary.write_text(json.dumps(state, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(STATE_PATH)


def make_request_id(mission_id: str) -> str:
    safe = re.sub(r"[^A-Za-z0-9._:-]", "-", mission_id)[:120]
    return f"kn-lab-{safe}"


MISSION_MARKER_RE = re.compile(r"KN_MISSION_STATE:\s*(completed|paused_for_human|paused_external|active)")


def parse_mission_marker(text: str) -> str | None:
    """Accept only an exact mission marker on the final non-empty assistant line."""
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    if not lines:
        return None
    match = MISSION_MARKER_RE.fullmatch(lines[-1])
    return match.group(1) if match else None


def read_transcript_marker(
    state: dict[str, Any], thread_id: str, page_limit: int = 25
) -> tuple[str | None, str | None, bool]:
    """Scan the Capy transcript from the beginning and return its latest assistant marker.

    Capy exposes the transcript from oldest to newest using opaque after cursors.
    Large transcripts resume from the last saved scan cursor on the next controller
    invocation. A terminal marker is trusted only after the scan reaches cursor=null.
    """
    continuing = bool(state.get("transcript_scan_active"))
    cursor: str | None = state.get("transcript_scan_cursor") if continuing else None
    latest_marker: str | None = state.get("transcript_scan_marker") if continuing else None
    latest_message_id: str | None = state.get("transcript_scan_message_id") if continuing else None

    ignored_marker_id = state.get("ignore_mission_marker_through_id")
    ignore_old_messages = bool(ignored_marker_id)
    ignored_marker_found = (
        bool(state.get("transcript_scan_ignored_marker_found", False))
        if continuing
        else not ignore_old_messages
    )

    pages = 0
    while pages < page_limit:
        query: dict[str, Any] = {"limit": 200}
        if cursor:
            query["after"] = cursor
        page = api("GET", f"/threads/{thread_id}/messages?{urlencode(query)}")
        items = page.get("items", [])
        if not isinstance(items, list):
            raise ControllerError("Capy transcript response has an invalid items field.")

        for item in items:
            if not isinstance(item, dict):
                continue
            message_id = str(item.get("id") or "")
            if ignore_old_messages and not ignored_marker_found:
                if message_id == ignored_marker_id:
                    ignored_marker_found = True
                continue
            if item.get("source") != "assistant":
                continue
            marker = parse_mission_marker(str(item.get("text", "")))
            if marker:
                latest_marker = marker
                latest_message_id = message_id or None

        next_cursor = page.get("cursor")
        pages += 1
        if next_cursor is None:
            state["transcript_initialized"] = True
            state["transcript_caught_up_at_utc"] = utc_now()
            for key in (
                "transcript_scan_active",
                "transcript_scan_cursor",
                "transcript_scan_marker",
                "transcript_scan_message_id",
                "transcript_scan_ignored_marker_found",
            ):
                state.pop(key, None)
            if ignore_old_messages and ignored_marker_found:
                state.pop("ignore_mission_marker_through_id", None)
            if ignore_old_messages and not ignored_marker_found:
                # The resume anchor was not found. Fail closed rather than trusting a stale terminal marker.
                latest_marker = None
                latest_message_id = None
            if latest_marker:
                state["mission_marker_message_id"] = latest_message_id
            return latest_marker, latest_message_id, True

        if cursor is not None and next_cursor == cursor:
            # Capy documents an unchanged cursor as an unsettled page. Retry later.
            break
        cursor = next_cursor

    state["transcript_scan_active"] = True
    state["transcript_scan_cursor"] = cursor
    state["transcript_scan_marker"] = latest_marker
    state["transcript_scan_message_id"] = latest_message_id
    state["transcript_scan_ignored_marker_found"] = ignored_marker_found
    return None, None, False

def apply_mission_marker(
    state: dict[str, Any], marker: str, message_id: str | None, thread_status: str
) -> None:
    state["thread_status"] = thread_status
    state["mission_status"] = marker
    state["mission_marker_message_id"] = message_id
    state["mission_marker_seen_at_utc"] = utc_now()
    state["last_error"] = None
    state["human_action_required"] = marker == "paused_for_human"
    state["transcript_initialized"] = True


def resume() -> None:
    state = read_state()
    current = state.get("mission_status")
    if current not in {"paused_for_human", "paused_external"}:
        raise ControllerError(
            f"Mission cannot be resumed from state {current!r}; only explicitly paused missions can be resumed."
        )
    previous_marker_id = state.get("mission_marker_message_id")
    if previous_marker_id:
        # Ignore the old terminal marker once the owner explicitly resumes this mission.
        state["ignore_mission_marker_through_id"] = previous_marker_id
    state["mission_status"] = "active"
    state["last_error"] = None
    state["human_action_required"] = False
    state["resumed_at_utc"] = utc_now()
    write_state(state)
    print(
        f"Mission {state.get('mission_id')} resumed. "
        "The next recovery cycle will continue the existing Capy thread."
    )

def dispatch() -> None:
    mission_id = required_env("MISSION_ID")
    mission_text = required_env("MISSION_TEXT")
    project_id = required_env("CAPY_PROJECT_ID")
    if len(mission_text) > 24000:
        raise ControllerError("MISSION_TEXT exceeds the 24,000 character safety limit.")

    request_id = make_request_id(mission_id)
    existing = read_state()
    if existing.get("mission_id") == mission_id and existing.get("thread_id"):
        if existing.get("project_id") not in (None, project_id):
            raise ControllerError("The existing mission is bound to a different Capy project.")
        if existing.get("mission_status") == "active":
            thread = api("GET", f"/threads/{existing['thread_id']}")
            status = thread.get("status")
            if status not in VALID_STATUSES:
                raise ControllerError(f"Existing Capy thread has an unknown status: {status!r}.")
            existing["thread_status"] = status
            write_state(existing)
            print(f"Mission {mission_id} already has Capy thread {existing['thread_id']} ({status}); no duplicate thread created.")
            return
        raise ControllerError(
            f"Mission {mission_id} already exists with status {existing.get('mission_status')!r}; "
            "refusing to replace or silently restart it."
        )
    if existing.get("mission_status") == "active":
        raise ControllerError(
            f"Another mission is already active: {existing.get('mission_id')!r}. "
            "Finish or explicitly close it before dispatching a new mission."
        )
    if existing.get("mission_status") not in {"awaiting_configuration", "not_dispatched"}:
        raise ControllerError(
            f"Mission ledger is not dispatchable: {existing.get('mission_status')!r}."
        )

    prompt = (
        "You are the external engineering executor for the KN Laboratory.\n"
        "MISSION ID: " + mission_id + "\n\n"
        + mission_text
        + "\n\nMANDATORY EXECUTION RULES:\n"
        "- Read repository AGENTS.md and .agents/skills/kn-lab-engineer/SKILL.md first.\n"
        "- Inspect the current KN-004 brain branch and the R&D Lab; reconcile by evidence, never overwrite either history.\n"
        "- Keep the single native KN brain architecture. The Capy executor stays external.\n"
        "- Do not use Copilot. Do not add multi-agent orchestration or third-party model inference to KN.\n"
        "- Do not touch approved UI, MainActivity layout, menus, animations, effects, or interface-lock files.\n"
        "- Work in a dedicated branch; push small milestones so machine replacement cannot lose progress.\n"
        "- After each milestone update docs/agent-control/PROGRESS.md with commit, files, exact tests and next step.\n"
        "- Run real builds/tests, capture logs/artifacts, and never report an unrun check as passed.\n"
        "- Continue after CI/review feedback. If a decision or credential is genuinely required, state the exact blocker.\n"
        "- Never merge, release, publish APK, or change default branch. Open an unmerged PR only when evidence supports it.\n"
        "- Do not stop after producing an audit/report: implement the next safe, verifiable task and continue the backlog.\n"
        "- Do not mark the mission complete until every acceptance gate has real passing evidence.\n"
        "- Once all gates pass, update docs/agent-control/active-mission.json to mission_status=completed and record the final commit/evidence; the recovery controller will then stop.\n"
        "- If a human decision is required, record the exact question and mark the mission paused_for_human rather than repeatedly retrying or inventing approval.\n"
    )
    response = api("POST", "/threads", {
        "requestId": request_id,
        "projectId": project_id,
        "title": "KN Laboratory — autonomous engineering mission",
        "message": prompt,
    })
    thread_id = response.get("id")
    if not thread_id:
        raise ControllerError("Capy accepted no thread identifier; mission was not recorded as dispatched.")
    state = {
        "schema": "kn-capy-mission/v1",
        "mission_id": mission_id,
        "mission_status": "active",
        "project_id": project_id,
        "thread_id": thread_id,
        "request_id": request_id,
        "thread_status": response.get("status", "unknown"),
        "transcript_initialized": False,
        "last_messages_cursor": None,
        "created_at_utc": utc_now(),
        "updated_at_utc": utc_now(),
        "last_recovery_key": None,
        "last_recovery_at_utc": None,
        "last_error": None,
    }
    write_state(state)
    print(f"Dispatched mission {mission_id}; Capy thread {thread_id}; status={state['thread_status']}.")


def recovery_key(state: dict[str, Any], status: str, activity: str) -> str:
    raw = f"{state['mission_id']}|{status}|{activity}"
    return "knrc-" + hashlib.sha256(raw.encode("utf-8")).hexdigest()[:56]


def recover() -> None:
    state = read_state()
    if state.get("mission_status") != "active":
        print(f"Mission is {state.get('mission_status')}; recovery is disabled.")
        return
    thread_id = state.get("thread_id")
    if not thread_id:
        raise ControllerError("Active mission has no Capy thread id.")

    thread = api("GET", f"/threads/{thread_id}")
    status = thread.get("status")
    previous_status = state.get("thread_status")
    if status not in VALID_STATUSES:
        raise ControllerError(f"Unknown Capy thread status: {status!r}; refusing to guess.")
    state["thread_status"] = status
    state["last_checked_at_utc"] = utc_now()

    marker, marker_id, transcript_caught_up = read_transcript_marker(state, thread_id)
    if not transcript_caught_up:
        state["last_error"] = "Transcript pagination has not caught up; automatic recovery deferred to avoid a false completion decision."
        write_state(state)
        print("Transcript is still paging or unsettled; automatic recovery deferred until the full transcript is inspected.")
        return

    if marker in {"completed", "paused_for_human", "paused_external"}:
        apply_mission_marker(state, marker, marker_id, status)
        write_state(state)
        if marker == "completed":
            print("Mission marked completed by the latest assistant transcript marker; automatic recovery stopped.")
        elif marker == "paused_for_human":
            print("::warning::Mission paused by the latest assistant marker pending a human decision.")
        else:
            print("::notice::Mission paused by the latest assistant marker pending an external dependency.")
        return
    if marker == "active":
        state["mission_marker_message_id"] = marker_id

    if thread.get("needsYou") or thread.get("ask"):
        reason = "Capy is explicitly waiting for a human decision."
        changed = (
            state.get("last_error") != reason
            or not state.get("human_action_required", False)
        )
        state["last_error"] = reason
        state["human_action_required"] = True
        state["mission_status"] = "paused_for_human"
        if changed:
            write_state(state)
        print("::warning::Mission paused: Capy needs a human decision. No automatic reply was invented.")
        return

    if status in {"working", "waiting"}:
        changed = (
            previous_status != status
            or state.get("last_error") is not None
            or state.get("human_action_required", False)
        )
        state["last_error"] = None
        state["human_action_required"] = False
        if changed or marker == "active":
            write_state(state)
        print(f"Thread {thread_id} is {status}; no duplicate message sent.")
        return
    if state.get("human_action_required"):
        state["human_action_required"] = False

    if status == "archived":
        thread = api("POST", f"/threads/{thread_id}/unarchive")
        status = thread.get("status")
        if status not in {"idle", "failed"}:
            state["thread_status"] = status or "unknown"
            write_state(state)
            print(f"Unarchived thread; current status={state['thread_status']}.")
            return

    if status not in {"idle", "failed"}:
        write_state(state)
        print(f"Thread status={status}; safe recovery is not defined.")
        return

    activity = str(thread.get("lastActivityAt") or thread.get("updatedAt") or "unknown")
    key = recovery_key(state, status, activity)
    if state.get("last_recovery_key") == key:
        print("This exact recovery signal was already sent; duplicate suppressed.")
        return

    message = (
        "AUTOMATIC RECOVERY SIGNAL — the KN mission is still marked ACTIVE in the durable "
        "repository ledger. Resume from the latest pushed commit and docs/agent-control/PROGRESS.md. "
        "First inspect git status, branch and HEAD; preserve all existing work. Do not restart "
        "completed steps, do not duplicate a PR, and continue the next safe implementation task. "
        "If the last turn ended because a human decision is required, do not guess: mark the mission "
        "blocked and explain the exact decision needed. Keep all KN architecture and protected UI rules."
    )
    receipt = api("POST", f"/threads/{thread_id}/message", {
        "text": message,
        "delivery": "interrupt",
        "clientKey": key,
    })
    state["last_recovery_key"] = key
    state["last_recovery_at_utc"] = utc_now()
    state["last_error"] = None
    state["last_message_receipt"] = receipt.get("id")
    write_state(state)
    print(f"Recovery message admitted for thread {thread_id}; deduped={receipt.get('deduped', False)}.")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=("dispatch", "recover", "resume", "status"))
    args = parser.parse_args()
    try:
        if args.command == "dispatch":
            dispatch()
        elif args.command == "recover":
            recover()
        elif args.command == "resume":
            resume()
        else:
            state = read_state()
            print(json.dumps(state, ensure_ascii=False, indent=2))
        return 0
    except ControllerError as exc:
        print(f"CONTROLLER_BLOCKED: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
