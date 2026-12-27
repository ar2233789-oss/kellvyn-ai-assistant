import unittest

import gen_combined_corpus
import gen_protocol_corpus


REQUIRED = {
    "id", "prompt", "completion", "permission",
    "licenseId", "sourceReference", "rightsEvidence",
}


class CombinedCorpusTest(unittest.TestCase):
    def test_combined_corpus_is_deterministic_and_preserves_contracts(self):
        first = gen_combined_corpus.build()
        second = gen_combined_corpus.build()
        self.assertEqual(first, second)
        self.assertEqual(len(first), 3_200)
        self.assertEqual(len({row["id"] for row in first}), 3_200)
        self.assertTrue(all(set(row) == REQUIRED for row in first))

        direct = [row for row in first if not row["id"].startswith("kn004v4_protocol_")]
        protocol = [row for row in first if row["id"].startswith("kn004v4_protocol_")]
        self.assertEqual(len(direct), 2_400)
        self.assertEqual(len(protocol), 800)
        self.assertEqual(protocol, sorted(protocol, key=lambda row: row["id"]))
        # All 3,200 examples teach the exact input/output envelope consumed by the central runtime.
        for row in first:
            self.assertTrue(row["prompt"].startswith("KELLVYN_PROTOCOL_CONTEXT/1\n"))
            self.assertTrue(row["completion"].startswith("KELLVYN/1\n"))
            self.assertTrue(row["completion"].endswith("\nEND"))
            self.assertEqual(
                sum(line.startswith("TOOL name=") for line in row["prompt"].splitlines()),
                15,
            )
        direct_final = [row for row in direct if "\nFINAL\n" in row["completion"]]
        self.assertEqual(len(direct_final), 2_400)

    def test_protocol_types_remain_balanced_and_non_delegating(self):
        rows = gen_protocol_corpus.build()
        counts = {"final": 0, "call": 0, "plan": 0}
        for row in rows:
            parts = row["id"].split("_")
            self.assertEqual(parts[0], "kn004v4")
            self.assertEqual(parts[1], "protocol")
            kind = parts[2]
            self.assertIn(kind, counts)
            counts[kind] += 1
            self.assertNotIn("DELEGATE", row["completion"])
        self.assertEqual(counts, {"final": 180, "call": 450, "plan": 170})
        tool_counts = {
            name: sum(1 for _, _, tool, _ in gen_protocol_corpus.CALL if tool == name)
            for name in gen_protocol_corpus.TOOLS
        }
        self.assertEqual(len(tool_counts), 15)
        self.assertTrue(all(count >= 2 for count in tool_counts.values()), tool_counts)


if __name__ == "__main__":
    unittest.main()
