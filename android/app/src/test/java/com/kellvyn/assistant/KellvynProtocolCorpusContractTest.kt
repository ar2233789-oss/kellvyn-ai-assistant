package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynJsonlCorpusReader
import com.kellvyn.assistant.neural.KellvynMultiBlockTrainingConfig
import java.io.File
import java.io.FileInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class KellvynProtocolCorpusContractTest {
    @Test
    fun generatedProtocolCorpusPassesJsonlParserToolSchemasAndPlanValidation() {
        val path = System.getenv("KN004_PROTOCOL_CORPUS_PATH")
        assumeTrue("A etapa de preparação precisa gerar o corpus.", !path.isNullOrBlank())
        val file = File(requireNotNull(path))
        assertTrue("O corpus experimental precisa existir.", file.isFile)

        val selection = FileInputStream(file).use { input ->
            KellvynJsonlCorpusReader.read(
                input = input,
                config = KellvynMultiBlockTrainingConfig(epochsPerExample = 1),
                maxExamples = 1_000,
                minimumTrainExamples = 100,
                minimumValidationExamples = 20,
                minimumTestExamples = 20
            )
        }
        val report = selection.report
        assertEquals("Leitor recusou registros: " + report, 800L, report.validRecords)
        assertEquals(0L, report.malformedRecords)
        assertEquals(0L, report.sensitiveRecords)
        assertFalse(report.needsManualReview)
        assertTrue(report.selectedTrain >= 100)
        assertTrue(report.selectedValidation >= 20)
        assertTrue(report.selectedTest >= 20)

        val registry = KellvynToolRegistry(protocolTools())
        val risks = registry.descriptions().associate { spec ->
    spec.name to if (spec.risk == KellvynToolRisk.READ_ONLY) {
        KellvynStepRisk.READ_ONLY
    } else {
        KellvynStepRisk.DESTRUCTIVE
    }
}
        val planner = KellvynTaskPlanner()
        // report.validRecords covers the complete JSONL (800 rows); selection.examples
        // is intentionally smaller because the reader applies the training/resource budget.
        val counts = mutableMapOf("FINAL" to 0, "CALL_TOOL" to 0, "PLAN" to 0)
        val selectedCallTools = mutableSetOf<String>()

        selection.examples.forEach { example ->
            val parsed = KellvynDecisionProtocol.parse(
                example.completion,
                nowMillis = 1_800_000_000_000L
            )
            assertTrue("Decisão inválida no exemplo " + example.id + ": " + parsed,
                parsed is KellvynDecisionProtocol.ParseResult.Accepted)
            val decision = (parsed as KellvynDecisionProtocol.ParseResult.Accepted).decision
            when (decision) {
                is KellvynModelDecision.Final ->
                    counts["FINAL"] = counts.getValue("FINAL") + 1
                is KellvynModelDecision.CallTool -> {
                    counts["CALL_TOOL"] = counts.getValue("CALL_TOOL") + 1
                    val tool = registry.find(decision.name)
                    assertTrue("Ferramenta fora da allowlist: " + decision.name, tool != null)
                    selectedCallTools += decision.name
                    assertEquals(null, registry.validate(requireNotNull(tool), decision.arguments))
                    val expectedRisk = if (decision.name == "vector_render_artwork") {
                        KellvynToolRisk.ARTIFACT_CREATE
                    } else {
                        KellvynToolRisk.READ_ONLY
                    }
                    assertEquals(expectedRisk, requireNotNull(tool).spec.risk)
                }
                is KellvynModelDecision.Plan -> {
                    counts["PLAN"] = counts.getValue("PLAN") + 1
                    assertTrue(planner.validate(decision.plan, risks).isEmpty())
                }
                is KellvynModelDecision.Delegate ->
                    throw AssertionError("Corpus de protocolo não pode ensinar delegação.")
            }
        }
        assertEquals(selection.examples.size, counts.values.sum())
        assertTrue("A amostra selecionada precisa conter FINAL.", counts.getValue("FINAL") >= 8)
        assertTrue("A amostra selecionada precisa conter CALL_TOOL.", counts.getValue("CALL_TOOL") >= 8)
        assertTrue("A amostra selecionada precisa conter PLAN.", counts.getValue("PLAN") >= 8)
        assertEquals(
            "A amostra selecionada precisa cobrir as 15 ferramentas.",
            registry.names().toSet(),
            selectedCallTools
        )
    }

    private fun protocolTools(): List<KellvynAgentTool> {
        val project = KellvynToolArgumentSchema(
            "project_id", KellvynToolArgumentType.TEXT, maxLength = 61,
            pattern = "^[a-z0-9][a-z0-9-]{0,60}$"
        )
        val query = KellvynToolArgumentSchema(
            "query", KellvynToolArgumentType.TEXT, maxLength = 80,
            pattern = "^[A-Za-z_][A-Za-z0-9_]*$"
        )
        val identifier = KellvynToolArgumentSchema(
            "identifier", KellvynToolArgumentType.TEXT, maxLength = 80,
            pattern = "^[A-Za-z_][A-Za-z0-9_]*$"
        )
        val path = KellvynToolArgumentSchema(
            "path", KellvynToolArgumentType.RELATIVE_PATH, maxLength = 240
        )
        val taskId = KellvynToolArgumentSchema(
            "task_id", KellvynToolArgumentType.TEXT, maxLength = 96,
            pattern = "^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$"
        )
        val specs = listOf(
            KellvynToolSpec(
                name = "code_find_symbols", description = "Busca símbolos Kotlin/Java.",
                requiredArguments = setOf("project_id", "query"),
                argumentSchemas = listOf(project, query),
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "code_find_references", description = "Busca referências Kotlin/Java.",
                requiredArguments = setOf("project_id", "identifier"),
                argumentSchemas = listOf(project, identifier),
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "code_file_outline", description = "Lê estrutura Kotlin/Java.",
                requiredArguments = setOf("project_id", "path"),
                argumentSchemas = listOf(project, path),
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "workspace_list_files", description = "Lista caminhos relativos do projeto local.",
                requiredArguments = setOf("project_id"),
                argumentSchemas = listOf(project),
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "workspace_list_projects", description = "Lista projetos locais disponíveis.",
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "workspace_read_file", description = "Lê trecho UTF-8 limitado do workspace.",
                requiredArguments = setOf("project_id", "path"),
                argumentSchemas = listOf(project, path),
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "automation_queue_status", description = "Consulta fila local.",
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "automation_task_status", description = "Consulta tarefa local.",
                requiredArguments = setOf("task_id"),
                argumentSchemas = listOf(taskId),
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "device_resource_snapshot", description = "Consulta recursos do aparelho.",
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "memory_search", description = "Pesquisa memória não sensível.",
                requiredArguments = setOf("query"),
                optionalArguments = setOf("limit"),
                argumentSchemas = listOf(
                    KellvynToolArgumentSchema("query", KellvynToolArgumentType.TEXT, maxLength = 160),
                    KellvynToolArgumentSchema(
                        "limit", KellvynToolArgumentType.INTEGER, required = false,
                        maxLength = 2, minInteger = 1L, maxInteger = 5L
                    )
                ),
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "artifact_store_status", description = "Consulta armazenamento de artefatos.",
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "artifact_list_task", description = "Lista metadados de tarefa.",
                requiredArguments = setOf("task_id"),
                argumentSchemas = listOf(taskId),
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "artifact_verify", description = "Verifica artefato sem abrir binário.",
                requiredArguments = setOf("artifact_id"),
                argumentSchemas = listOf(
                    KellvynToolArgumentSchema(
                        "artifact_id", KellvynToolArgumentType.TEXT, maxLength = 64,
                        pattern = "^[a-f0-9]{64}$"
                    )
                ),
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "studio_capability_inventory", description = "Lista capacidades registradas.",
                risk = KellvynToolRisk.READ_ONLY
            ),
            KellvynToolSpec(
                name = "vector_render_artwork", description = "Renderiza SVG e PNG vetorial offline.",
                requiredArguments = setOf("task_id", "design_json"),
                argumentSchemas = listOf(
                    KellvynToolArgumentSchema(
                        "task_id", KellvynToolArgumentType.TEXT, maxLength = 96,
                        pattern = "^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$"
                    ),
                    KellvynToolArgumentSchema(
                        "design_json", KellvynToolArgumentType.TEXT, maxLength = 4_000
                    )
                ),
                risk = KellvynToolRisk.ARTIFACT_CREATE,
                capabilities = setOf(
                    KellvynStudioCapability.VECTOR_GRAPHICS,
                    KellvynStudioCapability.ARTIFACT_STORAGE,
                    KellvynStudioCapability.DOWNLOAD_EXPORT
                )
            )
        )
        return specs.map { item ->
            object : KellvynAgentTool {
                override val spec: KellvynToolSpec = item
                override suspend fun execute(arguments: Map<String, String>) =
                    KellvynToolResult(false, "Stub de contrato; execução não permitida.")
            }
        }
    }
}
