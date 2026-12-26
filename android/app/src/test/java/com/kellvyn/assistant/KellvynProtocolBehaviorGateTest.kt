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
        val examples = List(20) { index ->
            val kind = when (index % 3) {
                0 -> "final"
                1 -> "call"
                else -> "plan"
            }
            example("kn004v4_protocol_${kind}_case${index.toString().padStart(2, '0')}_10_00_00")
        }
        val generated = examples.associate { example ->
            val kind = example.id.split('_')[2]
            example.id to when (kind) {
                "final" -> finalWire("Resposta.")
                "call" -> callWire()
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
        assertEquals(20, report.sampleCount)
        assertEquals(20, report.parsedCount)
        assertEquals(20, report.validDecisionCount)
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
        val id = "kn004v4_protocol_call_example_00_10_00_00"
        val expected = example(id)
        val wrongAllowedTool = listOf(
            "KELLVYN/1",
            "CALL_TOOL",
            "NAME\t${KellvynDecisionProtocol.encodeText("code_find_references")}",
            "ARG\t${KellvynDecisionProtocol.encodeText("identifier")}\t${KellvynDecisionProtocol.encodeText("KellvynRuntime")}",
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

    private fun example(id: String): KellvynInstructionTrainingExample {
        val kind = id.split('_').getOrNull(2)
        val expectedCompletion = when (kind) {
            "final" -> finalWire("Resposta.")
            "call" -> callWire()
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

    private fun callWire() = listOf(
        "KELLVYN/1",
        "CALL_TOOL",
        "NAME\t${KellvynDecisionProtocol.encodeText("code_find_symbols")}",
        "ARG\t${KellvynDecisionProtocol.encodeText("project_id")}\t${KellvynDecisionProtocol.encodeText("kn004-protocolo")}",
        "ARG\t${KellvynDecisionProtocol.encodeText("query")}\t${KellvynDecisionProtocol.encodeText("KellvynRuntime")}",
        "END"
    ).joinToString("\n")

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
            tool("automation_queue_status", emptySet()),
            tool("automation_task_status", setOf("task_id"))
        )
    )

    private fun tool(name: String, required: Set<String>) = object : KellvynAgentTool {
        override val spec = KellvynToolSpec(
            name = name,
            description = "Ferramenta local somente leitura: $name",
            requiredArguments = required,
            risk = KellvynToolRisk.READ_ONLY
        )

        override suspend fun execute(arguments: Map<String, String>) =
            KellvynToolResult(false, "Stub de contrato; execução não permitida.")
    }
}
