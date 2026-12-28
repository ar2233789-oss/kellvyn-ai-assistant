package com.kellvyn.assistant

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-layer contract test: wire protocol -> typed decision -> main agent ->
 * specialist orchestration -> read-only tool -> untrusted handoff -> main response.
 *
 * The scripted engine deliberately supplies valid KELLVYN/1 messages. This verifies
 * the integration contract, not the competence of a trained neural checkpoint.
 */
class KellvynKNAgentIntegrationContractTest {
    @Test
    fun protocolDelegationIsRejectedByTheSingleCentralBrain() = runBlocking {
        val engine = ProtocolScriptedEngine(
            delegate(
                role = KellvynSpecialistRole.CODE_EXPLORER,
                task = "Leia o arquivo e identifique a validação.",
                context = "Somente o trecho autorizado.",
                tools = setOf("read_source", "delete_source")
            ),
            final("Resolvi a solicitação diretamente, sem delegar.")
        )
        val readTool = RecordingTool(
            KellvynToolSpec(
                name = "read_source",
                description = "Lê um arquivo do workspace.",
                requiredArguments = setOf("path"),
                capabilities = setOf(KellvynStudioCapability.CODE_NAVIGATION)
            ),
            KellvynToolResult(true, "conteúdo que não deve ser lido")
        )
        val deleteTool = RecordingTool(
            KellvynToolSpec(
                name = "delete_source",
                description = "Remove um arquivo do workspace.",
                risk = KellvynToolRisk.DESTRUCTIVE,
                capabilities = setOf(KellvynStudioCapability.CODE_NAVIGATION)
            ),
            KellvynToolResult(true, "deleted")
        )
        val recorder = RecordingTraceRecorder()
        val engineUnderTest = KellvynAgent(
            inference = engine,
            tools = KellvynToolRegistry(listOf(readTool, deleteTool)),
            config = KellvynAgentConfig(maxDelegations = 1, allowDelegation = true),
            skillRegistry = KellvynSkillRegistry.empty(),
            traceSessionFactory = { KellvynAgentLabTraceSession.create(recorder) }
        )

        val result = engineUnderTest.run("Revise o validador sem delegar.")

        assertTrue(result is KellvynAgentResult.Completed)
        assertTrue((result as KellvynAgentResult.Completed).answer.contains("diretamente"))
        assertEquals(2, engine.histories.size)
        assertTrue(engine.histories[1].any {
            it.source == "central-policy" &&
                it.trust == KellvynTrustLevel.UNTRUSTED &&
                it.content.contains("Não há agentes ou especialistas disponíveis")
        })
        assertEquals(0, readTool.executions)
        assertEquals(0, deleteTool.executions)
        assertFalse(recorder.events.any {
            it.kind == KellvynAgentLabEventKind.DELEGATION_STARTED ||
                it.kind == KellvynAgentLabEventKind.DELEGATION_FINISHED
        })
    }

    @Test
    fun malformedWireDecisionFailsBeforeAnyToolExecution() = runBlocking {
        val engine = ProtocolScriptedEngine(
            "KELLVYN/1\nCALL_TOOL\nNAME\t../delete\nEND"
        )
        val tool = RecordingTool(
            KellvynToolSpec(
                name = "read_source",
                description = "Lê um arquivo.",
                requiredArguments = setOf("path"),
                capabilities = setOf(KellvynStudioCapability.CODE_NAVIGATION)
            ),
            KellvynToolResult(true, "conteúdo")
        )
        val agent = KellvynAgent(
            inference = engine,
            tools = KellvynToolRegistry(listOf(tool)),
            skillRegistry = KellvynSkillRegistry.empty()
        )

        val result = agent.run("Leia o arquivo.")

        assertTrue(result is KellvynAgentResult.Failed)
        assertEquals(0, tool.executions)
    }

    private fun final(text: String): String = listOf(
        "KELLVYN/1",
        "FINAL",
        "TEXT\t${KellvynDecisionProtocol.encodeText(text)}",
        "END"
    ).joinToString("\n")

    private fun callTool(name: String, arguments: Map<String, String>): String = buildList {
        add("KELLVYN/1")
        add("CALL_TOOL")
        add("NAME\t${KellvynDecisionProtocol.encodeText(name)}")
        arguments.toSortedMap().forEach { (key, value) ->
            add("ARG\t${KellvynDecisionProtocol.encodeText(key)}\t${KellvynDecisionProtocol.encodeText(value)}")
        }
        add("END")
    }.joinToString("\n")

    private fun delegate(
        role: KellvynSpecialistRole,
        task: String,
        context: String,
        tools: Set<String>
    ): String = buildList {
        add("KELLVYN/1")
        add("DELEGATE")
        add("ROLE\t${role.name}")
        add("TASK\t${KellvynDecisionProtocol.encodeText(task)}")
        add("CONTEXT\t${KellvynDecisionProtocol.encodeText(context)}")
        tools.sorted().forEach { add("TOOL\t${KellvynDecisionProtocol.encodeText(it)}") }
        add("END")
    }.joinToString("\n")

    private class ProtocolScriptedEngine(
        vararg wireDecisions: String
    ) : KellvynInferenceEngine {
        private val pending = ArrayDeque(wireDecisions.toList())
        val histories = mutableListOf<List<KellvynAgentMessage>>()
        val toolsSeen = mutableListOf<List<KellvynToolSpec>>()

        override suspend fun next(
            history: List<KellvynAgentMessage>,
            availableTools: List<KellvynToolSpec>
        ): KellvynModelDecision {
            histories += history.toList()
            toolsSeen += availableTools.toList()
            val wire = pending.removeFirst()
            return when (val parsed = KellvynDecisionProtocol.parse(wire)) {
                is KellvynDecisionProtocol.ParseResult.Accepted -> parsed.decision
                is KellvynDecisionProtocol.ParseResult.Rejected ->
                    throw IllegalArgumentException(parsed.reason)
            }
        }
    }

    private class RecordingTool(
        override val spec: KellvynToolSpec,
        private val result: KellvynToolResult
    ) : KellvynAgentTool {
        var executions = 0
        override suspend fun execute(arguments: Map<String, String>): KellvynToolResult {
            executions++
            return result
        }
    }

    private class RecordingTraceRecorder : KellvynAgentLabTraceRecorder {
        val events = mutableListOf<KellvynAgentLabEvent>()
        override suspend fun record(event: KellvynAgentLabEvent) {
            events += event
        }
    }
}
