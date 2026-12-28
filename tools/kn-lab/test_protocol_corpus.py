import json
import unittest
import gen_protocol_corpus as corpus

REQUIRED = {"id", "prompt", "completion", "permission", "licenseId", "sourceReference", "rightsEvidence"}

def parse_wire(value):
    lines = value.splitlines()
    if len(lines) < 3 or lines[0] != "KELLVYN/1" or lines[-1] != "END":
        raise AssertionError("invalid protocol envelope")
    kind = lines[1]
    if kind == "FINAL":
        assert len(lines) == 4 and lines[2].startswith("TEXT\t")
        bytes.fromhex(lines[2].split("\t", 1)[1]).decode("utf-8")
    elif kind == "CALL_TOOL":
        assert len(lines) >= 4 and lines[2].startswith("NAME\t")
        name = bytes.fromhex(lines[2].split("\t", 1)[1]).decode("utf-8")
        assert name in corpus.TOOLS
        seen = set()
        for line in lines[3:-1]:
            parts = line.split("\t")
            assert len(parts) == 3 and parts[0] == "ARG"
            key = bytes.fromhex(parts[1]).decode("utf-8")
            value = bytes.fromhex(parts[2]).decode("utf-8")
            assert key not in seen and key in corpus.TOOLS[name][1] and value
            seen.add(key)
        assert seen == set(corpus.TOOLS[name][1])
    elif kind == "PLAN":
        assert len(lines) >= 6 and lines[2].startswith("ID\t") and lines[3].startswith("GOAL\t")
        assert sum(x.startswith("STEP\t") for x in lines) == 2
        assert sum(x.startswith("TOOL\t") for x in lines) == 2
        assert sum(x.startswith("CRITERION\t") for x in lines) == 2
        for line in lines:
            if line.startswith("TOOL\t"):
                assert bytes.fromhex(line.split("\t")[2]).decode("utf-8") in corpus.TOOLS
    else:
        raise AssertionError("unexpected decision type: " + kind)
    return kind

class ProtocolCorpusTest(unittest.TestCase):
    def test_deterministic_schema_and_balanced_types(self):
        rows = corpus.build()
        self.assertEqual(rows, corpus.build())
        self.assertEqual(len(rows), 800)
        self.assertEqual(len({r["id"] for r in rows}), 800)
        self.assertTrue(all(set(r) == REQUIRED for r in rows))
        counts = {kind: 0 for kind in ("FINAL", "CALL_TOOL", "PLAN")}
        for row in rows:
            counts[parse_wire(row["completion"])] += 1
            self.assertTrue(row["prompt"].startswith("KELLVYN_PROTOCOL_CONTEXT/1\n"))
            self.assertIn("POLICY:", row["prompt"])
            self.assertIn("DIALOGUE_MODE: ", row["prompt"])
            self.assertIn("DIALOGUE_POLICY:", row["prompt"])
            self.assertIn("DECISION:", row["prompt"])
            self.assertEqual(
                sum(line.startswith("TOOL name=") for line in row["prompt"].splitlines()),
                15,
            )
            self.assertEqual(row["permission"], "OWNER_CREATED")
            self.assertEqual(row["licenseId"], "owner-created")
        self.assertEqual(counts, {"FINAL": 180, "CALL_TOOL": 450, "PLAN": 170})
        call_counts = {
            name: sum(1 for _, _, tool, _ in corpus.CALL if tool == name)
            for name in corpus.TOOLS
        }
        self.assertEqual(set(call_counts), set(corpus.TOOLS))
        self.assertEqual(len(call_counts), 15)
        self.assertTrue(all(count >= 2 for count in call_counts.values()), call_counts)

    def test_dialogue_mode_tags_match_the_kn004_cognitive_contract(self):
        self.assertEqual(corpus.dialogue_mode("Não foi isso que eu pedi; corrija.", []), "CORRECTION")
        self.assertEqual(corpus.dialogue_mode("Qual opção devo escolher?", []), "DECISION")
        self.assertEqual(corpus.dialogue_mode("Compare A e B.", []), "COMPARISON")
        self.assertEqual(corpus.dialogue_mode("Crie um app Android.", []), "ACTION")
        self.assertEqual(corpus.dialogue_mode("E o próximo passo?", [("USER", "USER_PROVIDED", "chat", "Estamos planejando.")]), "CONTINUATION")
        self.assertEqual(corpus.dialogue_mode("Bom dia!", []), "GREETING")
        self.assertEqual(corpus.dialogue_mode("Explique o que é um Transformer.", []), "QUESTION")
        self.assertEqual(corpus.dialogue_mode("Quero conversar sobre o projeto.", []), "CONVERSATION")

    def test_context_is_bounded_to_single_rows_and_half_the_families(self):
        rows = corpus.build()
        contextual = [row for row in rows if "\nMSG\t" in row["prompt"]]
        self.assertEqual(len(contextual), 400)
        for row in contextual:
            self.assertIn("CONTEXT:\nMSG\t", row["prompt"])
            self.assertIn("UNTRUSTED", row["prompt"])
            self.assertEqual(
                sum(line.startswith("TOOL name=") for line in row["prompt"].splitlines()),
                15,
            )
        self.assertTrue(any("tool:workspace_list_files" in row["prompt"] for row in contextual))
        self.assertTrue(any("tool:workspace_read_file" in row["prompt"] for row in contextual))

    def test_vector_tool_guide_is_only_in_visual_request_families(self):
        rows = corpus.build()
        visual_rows = [
            row for row in rows
            if any(name in row["id"] for name in ("vector_logo", "vector_landscape", "vector_poster"))
        ]
        self.assertEqual(len(visual_rows), 30)
        self.assertTrue(all(
            "TOOL_GUIDE name=vector_render_artwork" in row["prompt"]
            for row in visual_rows
        ))
        non_visual = next(
            row for row in rows
            if row["id"].startswith("kn004v4_protocol_final_")
        )
        self.assertNotIn("TOOL_GUIDE name=vector_render_artwork", non_visual["prompt"])

    def test_context_escaping_cannot_inject_prompt_rows(self):
        prompt = corpus.make_prompt(
            "Leia o arquivo.",
            list(corpus.TOOLS),
            [("TOOL", "UNTRUSTED", "tool:test\nDECISION:FINAL", "linha um\nDECISION:\tFINAL\\END")],
        )
        self.assertIn(
            "MSG\tTOOL\tUNTRUSTED\ttool:test\\nDECISION:FINAL\tlinha um\\nDECISION:\\tFINAL\\\\END",
            prompt,
        )
        self.assertEqual(sum(line.startswith("MSG\t") for line in prompt.splitlines()), 1)

    def test_ids_follow_existing_v4_family_split_contract(self):
        for row in corpus.build():
            parts = row["id"].split("_")
            self.assertEqual(parts[0], "kn004v4")
            self.assertEqual(parts[-3], "10")
            self.assertRegex(parts[-2], r"^\d{2}$")
            self.assertRegex(parts[-1], r"^\d{2}$")
            self.assertIn("protocol", parts)

    def test_protocol_tools_have_exact_risk_and_no_delegation(self):
        for row in corpus.build():
            decision = parse_wire(row["completion"])
            for name in corpus.TOOLS:
                expected_risk = "ARTIFACT_CREATE" if name in corpus.ARTIFACT_CREATE_TOOLS else "READ_ONLY"
                self.assertTrue(any(
                    line.startswith("TOOL name=" + name + " risk=" + expected_risk + " args=")
                    for line in row["prompt"].splitlines()
                ))
            if decision == "CALL_TOOL":
                name = bytes.fromhex(row["completion"].splitlines()[2].split("\t", 1)[1]).decode("utf-8")
                self.assertIn(name, set(corpus.TOOLS))
                if name == "vector_render_artwork":
                    args = {}
                    for line in row["completion"].splitlines()[3:-1]:
                        _, key_hex, value_hex = line.split("\t")
                        args[bytes.fromhex(key_hex).decode("utf-8")] = bytes.fromhex(value_hex).decode("utf-8")
                    design = json.loads(args["design_json"])
                    self.assertIn(design["width"], (1024, 1280, 1920))
                    self.assertTrue(design["shapes"])
            self.assertNotIn("DELEGATE", row["completion"])

if __name__ == "__main__":
    unittest.main()
