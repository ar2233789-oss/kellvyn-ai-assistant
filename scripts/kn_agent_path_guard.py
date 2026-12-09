#!/usr/bin/env python3
"""Fail closed when an agent branch changes protected KN interface files.

This is a CI enforcement check, not a sandbox: it detects a prohibited diff
before merge. Repository branch rules should require this check to pass.
"""
from __future__ import annotations

import argparse
import fnmatch
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LOCK_PATH = ".github/interface-lock.sha"
PROTECTED_PATTERNS = (
    LOCK_PATH,
    "src/components/kellvyn/**",
    "src/routes/**",
    "src/styles.css",
    "src/routeTree.gen.ts",
    "android/app/src/main/java/com/kellvyn/assistant/MainActivity.java",
    "android/app/src/main/res/layout/**",
    "android/app/src/main/res/drawable*/**",
    "android/app/src/main/res/anim/**",
    "android/app/src/main/res/animator/**",
    "android/app/src/main/res/menu/**",
    "android/app/src/main/res/font/**",
    "android/app/src/main/res/values*/styles.xml",
    "android/app/src/main/res/values*/themes.xml",
)


class GuardError(RuntimeError):
    pass


def parse_interface_lock(contents: str) -> dict[str, str]:
    entries: dict[str, str] = {}
    for line_number, raw in enumerate(contents.splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        match = re.fullmatch(r"([0-9a-f]{40})\s+(.+)", line)
        if not match:
            raise GuardError(f"Invalid interface-lock entry at line {line_number}.")
        blob_sha, path = match.groups()
        if path in entries:
            raise GuardError(f"Duplicate interface-lock path: {path}")
        entries[path] = blob_sha
    if not entries:
        raise GuardError("The interface lock is empty; refusing to disable protection.")
    return entries


def is_protected(path: str, locked_paths: set[str] | None = None) -> bool:
    if path in (locked_paths or set()):
        return True
    return any(fnmatch.fnmatchcase(path, pattern) for pattern in PROTECTED_PATTERNS)


def locked_blob_status(expected: str, base_blob: str, current_blob: str) -> str:
    """Distinguish inherited lock drift from a new change on the working branch."""
    if current_blob != base_blob:
        return "MODIFIED"
    if base_blob != expected:
        return "BASELINE_DRIFT"
    return "MATCH"


def git(*args: str) -> str:
    result = subprocess.run(
        ["git", *args],
        cwd=ROOT,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=False,
    )
    if result.returncode:
        message = result.stderr.strip() or f"git {' '.join(args)} failed"
        raise GuardError(message)
    return result.stdout.strip()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", required=True, help="Remote base branch to compare against.")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9._/-]{1,120}", args.base) or args.base.startswith("-"):
        raise GuardError("Invalid base branch name.")

    lock_file = ROOT / LOCK_PATH
    if not lock_file.is_file():
        raise GuardError("Protected interface-lock file is missing.")
    locked = parse_interface_lock(lock_file.read_text(encoding="utf-8"))

    git("fetch", "--no-tags", "origin", f"+refs/heads/{args.base}:refs/remotes/origin/{args.base}")
    baseline_drift: list[tuple[str, str, str]] = []
    for path, expected_sha in locked.items():
        target = ROOT / path
        if not target.is_file():
            raise GuardError(f"Protected interface file is missing: {path}")
        base_blob = git("rev-parse", f"origin/{args.base}:{path}")
        current_blob = git("rev-parse", f"HEAD:{path}")
        status = locked_blob_status(expected_sha, base_blob, current_blob)
        if status == "MODIFIED":
            raise GuardError(f"Protected interface file changed relative to base: {path}")
        if status == "BASELINE_DRIFT":
            baseline_drift.append((path, expected_sha, base_blob))

    changed = [
        item for item in git(
            "diff", "--name-only", "--no-renames",
            f"origin/{args.base}...HEAD"
        ).splitlines() if item
    ]
    locked_paths = set(locked)
    violations = sorted(path for path in changed if is_protected(path, locked_paths))
    if violations:
        print("BLOCKED: prohibited changes to protected KN interface files:")
        for path in violations:
            print(f" - {path}")
        return 1

    print(f"PASS: {len(changed)} changed path(s); {len(locked)} protected interface files unchanged relative to base.")
    print(f"Base: origin/{args.base}")
    for path, expected_sha, base_sha in baseline_drift:
        print(
            f"WARNING: pre-existing interface-lock drift for {path}: "
            f"lock={expected_sha}, base={base_sha}; not changed by this branch."
        )
    print("Protected interface files and patterns were not changed.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except GuardError as exc:
        print(f"BLOCKED: {exc}", file=sys.stderr)
        raise SystemExit(2)
