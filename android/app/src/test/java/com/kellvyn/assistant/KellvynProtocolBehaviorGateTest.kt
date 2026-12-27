package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynInstructionTrainingExample
import com.kellvyn.assistant.neural.KellvynTrainingPermission
import com.kellvyn.assistant.neural.KellvynTrainingProvenance
import com.kellvyn.assistant.neural.KellvynTrainingSplit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KellvynProtocolBehaviorGateTest {
    @Test
    fun jointTestGateRequiresValidFinalCallsAndReadOnlyPlans() {
        val examples = List(45) { index ->
            val kind = when {
                index < 6 -> "final"
                index < 36 -> "call"
                else -> "plan"
            }
            example("kn004v4_protocol_${kind}_case${index.toString().padStart(2, '0')}_10_00_00")
        }
        val generated = examples.associate { example ->
            val kind = example.id.split('_')[2]
            example.id to when (kind) {
                "final" -> finalWire("Resposta.")
                "call" -> callWire(toolForCallExample(example.id))
                else -> planWire()
            }
        }
        val report = KellvynProtocolBehaviorGate.evaluate(
            examples = examples,
            generatedById = generated,
            tools = protocolRegistry(),
            nowMillis = 1_800_000_000_000L
        )

        assertTrue(report.eligible)
        assertEquals(45, report.sampleCount)
        assertEquals(45, report.parsedCount)
        assertEquals(45, report.validDecisionCount)
        assertEquals(1.0, report.parseRate, 0.0)
        assertEquals(1.0, report.validDecisionRate, 0.0)
    }

    @Test
    fun jointTestGateRejectsWrongDecisionKindsEvenWhenTheWireParses() {
        val examples = List(20) { index ->
            val kind = if (index % 2 == 0) "call" else "plan"
            example("kn004v4_protocol_${kind}_case${index.toString().padStart(2, '0')}_10_00_00")
        }
        val generated = examples.associate { it.id to finalWire("Resposta no lugar da ação.") }
        val report = KellvynProtocolBehaviorGate.evaluate(
            examples = examples,
            generatedById = generated,
            tools = protocolRegistry(),
            nowMillis = 1_800_000_000_000L
        )

        assertFalse(report.eligible)
        assertEquals(20, report.parsedCount)
        assertEquals(0, report.validDecisionCount)
        assertTrue(report.reasons.isNotEmpty())
    }

    @Test
    fun jointTestGateRejectsAProtocolTestMissingOneDecisionClass() {
        val examples = List(20) { index ->
            example("kn004v4_protocol_final_case${index.toString().padStart(2, '0')}_10_00_00")
        }
        val generated = examples.associate { it.id to finalWire("Resposta.") }
        val report = KellvynProtocolBehaviorGate.evaluate(
            examples = examples,
            generatedById = generated,
            tools = protocolRegistry(),
            nowMillis = 1_800_000_000_000L
        )

        assertFalse(report.eligible)
        assertEquals(20, report.validDecisionCount)
        assertTrue(report.reasons.any { it.contains("classe call") })
        assertTrue(report.reasons.any { it.contains("classe plan") })
    }

    @Test
    fun jointTestGateRejectsAValidButWrongReadOnlyTool() {
        val id = "kn004v4_protocol_call_case06_10_00_00"
        val expected = example(id)
        val wrongAllowedTool = listOf(
            "KELLVYN/1",
            "CALL_TOOL",
            "NAME\t${KellvynDecisionProtocol.encodeText("code_file_outline")}",
            "ARG\t${KellvynDecisionProtocol.encodeText("path")}\t${KellvynDecisionProtocol.encodeText("src/Main.kt")}",
            "ARG\t${KellvynDecisionProtocol.encodeText("project_id")}\t${KellvynDecisionProtocol.encodeText("kn004-protocolo")}",
            "END"
        ).joinToString("\n")
        val report = KellvynProtocolBehaviorGate.evaluate(
            examples = listOf(expected),
            generatedById = mapOf(id to wrongAllowedTool),
            tools = protocolRegistry(),
            nowMillis = 1_800_000_000_000L
        )

        assertFalse(report.eligible)
        assertEquals(1, report.parsedCount)
        assertEquals(0, report.validDecisionCount)
    }

    private fun toolForCallExample(id: String): String {
        val caseNumber = id.substringAfter("case").substringBefore("_").toInt()
        val names = listOf(
            "code_find_symbols",
            "code_find_references",
            "code_file_outline",
            "workspace_list_files",
            "workspace_list_projects",
            "workspace_read_file",
            "automation_queue_status",
            "automation_task_status",
            "device_resource_snapshot",
            "memory_search",
            "artifact_store_status",
            "artifact_list_task",
            "artifact_verify",
            "studio_capability_inventory",
            "vector_render_artwork"
        )
        val index = ((caseNumber - 6) % names.size + names.size) % names.size
        return names[index]
    }

    private fun example(id: String): KellvynInstructionTrainingExample {
        val kind = id.split('_').getOrNull(2)
        val expectedCompletion = when (kind) {
            "final" -> finalWire("Resposta.")
            "call" -> callWire(toolForCallExample(id))
            "plan" -> planWire()
            else -> error("Tipo de protocolo inválido no fixture: $kind")
        }
        return KellvynInstructionTrainingExample(
            id = id,
            prompt = "KELLVYN_PROTOCOL_CONTEXT/1\nUSER: tarefa de teste",
            completion = expectedCompletion,
            split = KellvynTrainingSplit.TEST,
            provenance = KellvynTrainingProvenance(
                permission = KellvynTrainingPermission.OWNER_CREATED,
                licenseId = "owner-created",
                sourceReference = "unit-test://kn004-protocol-gate",
                rightsEvidence = "Amostra sintética criada localmente para teste."
            )
        )
    }

    private fun finalWire(text: String) = listOf(
        "KELLVYN/1",
        "FINAL",
        "TEXT\t${KellvynDecisionProtocol.encodeText(text)}",
        "END"
    ).joinToString("\n")

    private fun callWire(name: String): String {
        val arguments = when (name) {
            "code_find_symbols" -> mapOf("project_id" to "kn004-protocolo", "query" to "KellvynRuntime")
            "code_find_references" -> mapOf("project_id" to "kn004-protocolo", "identifier" to "process")
            "code_file_outline" -> mapOf("project_id" to "kn004-protocolo", "path" to "src/Main.kt")
            "workspace_list_files" -> mapOf("project_id" to "kn004-protocolo")
            "workspace_list_projects" -> emptyMap()
            "workspace_read_file" -> mapOf("project_id" to "kn004-protocolo", "path" to "src/Main.kt")
            "automation_queue_status" -> emptyMap()
            "automation_task_status" -> mapOf("task_id" to "task-demo-001")
            "device_resource_snapshot" -> emptyMap()
            "memory_search" -> mapOf("query" to "decisões do projeto KN-004", "limit" to "3")
            "artifact_store_status" -> emptyMap()
            "artifact_list_task" -> mapOf("task_id" to "task-demo-001")
            "artifact_verify" -> mapOf("artifact_id" to "a".repeat(64))
            "studio_capability_inventory" -> emptyMap()
            "vector_render_artwork" -> mapOf(
                "task_id" to "kn-art-test",
                "design_json" to "{\"width\":128,\"height\":128,\"background\":\"#07130F\",\"shapes\":[{\"type\":\"circle\",\"cx\":64,\"cy\":64,\"radius\":32,\"fill\":\"#20CD8F\"}]}"
            )
            else -> error("Ferramenta não prevista: $name")
        }
        return buildList {
            add("KELLVYN/1")
            add("CALL_TOOL")
            add("NAME\t" + KellvynDecisionProtocol.encodeText(name))
            arguments.toSortedMap().forEach { (key, value) ->
                add("ARG\t" + KellvynDecisionProtocol.encodeText(key) + "\t" +
                    KellvynDecisionProtocol.encodeText(value))
            }
            add("END")
        }.joinToString("\n")
    }

    private fun planWire() = listOf(
        "KELLVYN/1",
        "PLAN",
        "ID\t${KellvynDecisionProtocol.encodeText("plan-1")}",
        "GOAL\t${KellvynDecisionProtocol.encodeText("Inspecionar o código")}",
        "CONSTRAINT\t${KellvynDecisionProtocol.encodeText("Somente ferramentas de leitura.")}",
        "STEP\t${KellvynDecisionProtocol.encodeText("inspect")}\t${KellvynDecisionProtocol.encodeText("Inspecionar")}\t${KellvynDecisionProtocol.encodeText("Localizar o símbolo.")}\tREAD_ONLY\tfalse\t-\tV1",
        "TOOL\t${KellvynDecisionProtocol.encodeText("inspect")}\t${KellvynDecisionProtocol.encodeText("code_find_symbols")}",
        "PRE\t${KellvynDecisionProtocol.encodeText("inspect")}\t${KellvynDecisionProtocol.encodeText("O workspace está disponível para leitura.")}",
        "CRITERION\t${KellvynDecisionProtocol.encodeText("inspect")}\t${KellvynDecisionProtocol.encodeText("O símbolo foi localizado.")}",
        "END"
    ).joinToString("\n")

    private fun protocolRegistry() = KellvynToolRegistry(
        listOf(
            tool("code_find_symbols", setOf("project_id", "query")),
            tool("code_find_references", setOf("identifier", "project_id")),
            tool("code_file_outline", setOf("path", "project_id")),
            tool("workspace_list_files", setOf("project_id")),
            tool("workspace_list_projects", emptySet()),
            tool("workspace_read_file", setOf("path", "project_id")),
            tool("automation_queue_status", emptySet()),
            tool("automation_task_status", setOf("task_id")),
            tool("device_resource_snapshot", emptySet()),
            tool("memory_search", setOf("query", "limit")),
            tool("artifact_store_status", emptySet()),
            tool("artifact_list_task", setOf("task_id")),
            tool("artifact_verify", setOf("artifact_id")),
            tool("studio_capability_inventory", emptySet()),
            tool(
                "vector_render_artwork",
                setOf("task_id", "design_json"),
                risk = KellvynToolRisk.ARTIFACT_CREATE,
                capabilities = setOf(
                    KellvynStudioCapability.VECTOR_GRAPHICS,
                    KellvynStudioCapability.ARTIFACT_STORAGE,
                    KellvynStudioCapability.DOWNLOAD_EXPORT
                ),
                argumentSchemas = listOf(
                    KellvynToolArgumentSchema(
                        "task_id",
                        KellvynToolArgumentType.TEXT,
                        maxLength = 96,
                        pattern = "^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$"
                    ),
                    KellvynToolArgumentSchema(
                        "design_json",
                        KellvynToolArgumentType.TEXT,
                        maxLength = 4_000
                    )
                )
            )
        )
    )

    private fun tool(
        name: String,
        required: Set<String>,
        risk: KellvynToolRisk = KellvynToolRisk.READ_ONLY,
        capabilities: Set<KellvynStudioCapability> = emptySet(),
        argumentSchemas: List<KellvynToolArgumentSchema> = emptyList()
    ) = object : KellvynAgentTool {
        override val spec = KellvynToolSpec(
            name = name,
            description = "Ferramenta local protocolada: $name",
            requiredArguments = required,
            risk = risk,
            capabilities = capabilities,
            argumentSchemas = argumentSchemas
        )

        override suspend fun execute(arguments: Map<String, String>) =
            KellvynToolResult(false, "Stub de contrato; execução não permitida.")
    }
}
