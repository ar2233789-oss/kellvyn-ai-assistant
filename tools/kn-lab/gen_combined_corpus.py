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
    # Preserve the closed-set head's raw training source in the separate legacy corpus;
    # the joint Transformer sees a single KELLVYN/1 prompt and FINAL wire contract.
    for row in direct:
        prompt = row["prompt"]
        if not prompt.startswith("Pergunta: ") or not prompt.endswith(" Resposta:"):
            raise RuntimeError("Direct Q/A record does not match the seven-field seed prompt contract.")
        question = prompt[len("Pergunta: "):-len(" Resposta:")].strip()
        row["prompt"] = gen_protocol_corpus.make_prompt(
            question, list(gen_protocol_corpus.TOOLS.keys())
        )
        row["completion"] = gen_protocol_corpus.final_wire(row["completion"].strip())
        row["sourceReference"] = "tools/kn-lab/gen_combined_corpus.py v10"
    protocol = gen_protocol_corpus.build()
    rows = direct + protocol
    ids = [row["id"] for row in rows]
    if len(rows) != 3_200 or len(set(ids)) != len(ids):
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
        else "tools/kn-lab/kn_joint_seed_v10.jsonl"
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
