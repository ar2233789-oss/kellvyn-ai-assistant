#!/usr/bin/env python3
"""Build the deterministic KN-004 joint Q/A + KELLVYN/1 training corpus."""
from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path

import gen_corpus
import gen_protocol_corpus


def build() -> list[dict[str, str]]:
    direct = gen_corpus.build()
    protocol = gen_protocol_corpus.build()
    rows = direct + protocol
    ids = [row["id"] for row in rows]
    if len(rows) != 2_880 or len(set(ids)) != len(ids):
        raise RuntimeError(
            f"Combined corpus contract failed: rows={len(rows)} unique_ids={len(set(ids))}"
        )
    required = {
        "id", "prompt", "completion", "permission",
        "licenseId", "sourceReference", "rightsEvidence",
    }
    if any(set(row) != required for row in rows):
        raise RuntimeError("Combined corpus contains a record outside the seven-field contract.")
    # Stable ordering independent from filesystem and dictionary iteration details.
    rows.sort(key=lambda row: row["id"])
    return rows


def main() -> None:
    destination = Path(
        sys.argv[1] if len(sys.argv) > 1
        else "tools/kn-lab/kn_joint_seed_v1.jsonl"
    )
    destination.parent.mkdir(parents=True, exist_ok=True)
    rows = build()
    payload = "".join(
        json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n"
        for row in rows
    ).encode("utf-8")
    destination.write_bytes(payload)
    protocol = [row for row in rows if row["id"].startswith("kn004v4_protocol_")]
    print(
        f"KN004_JOINT_CORPUS rows={len(rows)} direct={len(rows)-len(protocol)} "
        f"protocol={len(protocol)} bytes={len(payload)} "
        f"sha256={hashlib.sha256(payload).hexdigest()} -> {destination}",
        flush=True,
    )


if __name__ == "__main__":
    main()
