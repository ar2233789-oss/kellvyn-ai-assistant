package com.kellvyn.assistant

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cross-checks policy against the actual ToolSpecs registered by the Android runtime.
 * This test detects both missing engines and accidental capability leakage.
 */
@RunWith(AndroidJUnit4::class)
class KellvynAgentToolAvailabilityInstrumentedTest {

    @Test
    fun realInventoryReportsCreativeEnginesAsRegisteredLazyWithoutLoadingThem() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = KellvynRuntime(context)
        try {
            val registry = runtime.createProjectWorkspaceToolRegistry()
            val inventoryTool = requireNotNull(
                registry.find(KellvynInvisibleStudioCatalogTool.TOOL_NAME)
            )
            val result = inventoryTool.execute(emptyMap())

            assertTrue(result.success)
            assertTrue(result.content.contains("VECTOR_GRAPHICS status=REGISTERED_LAZY"))
            assertTrue(result.content.contains("RASTER_IMAGE_EDIT status=REGISTERED_LAZY"))
            assertTrue(result.content.contains("ANIMATION status=REGISTERED_LAZY"))
            assertTrue(result.content.contains("IMAGE_GENERATION status=NOT_REGISTERED"))
            assertTrue(result.content.contains("state=REGISTERED_LAZY"))
            assertTrue(result.content.contains("Execução=NOT_CHECKED"))
            assertTrue(result.content.contains("verificação independente=NOT_VERIFIED"))
            assertTrue(result.content.contains("vector_render_artwork[ARTIFACT_CREATE]"))
            assertTrue(result.content.contains("animation_render_spritesheet[ARTIFACT_CREATE]"))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun centralBrainCanDispatchVisualCallAndReceiveTheVerifiedArtifactResult() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = KellvynRuntime(context)
        try {
            val registry = runtime.createProjectWorkspaceToolRegistry()
            val design = """{"width":256,"height":256,"background":"#07130F","shapes":[{"type":"circle","cx":128,"cy":128,"radius":72,"fill":"#20CD8F"},{"type":"text","x":104,"y":146,"text":"KN","font_size":32,"fill":"#07130F"}]}"""
            var inferenceCalls = 0
            var observedArtifact = false
            val inference = object : KellvynInferenceEngine {
                override suspend fun next(
                    history: List<KellvynAgentMessage>,
                    availableTools: List<KellvynToolSpec>
                ): KellvynModelDecision {
                    inferenceCalls++
                    if (inferenceCalls == 1) {
                        assertTrue(
                            "O pedido visual precisa expor o renderizador ao cérebro central.",
                            availableTools.any { it.name == "vector_render_artwork" }
                        )
                        return KellvynModelDecision.CallTool(
                            "vector_render_artwork",
                            mapOf("task_id" to "central-vector-smoke", "design_json" to design)
                        )
                    }
                    val result = history.lastOrNull {
                        it.role == KellvynMessageRole.TOOL && it.source == "tool:vector_render_artwork"
                    }
                    observedArtifact = result?.content?.contains("png_download=Downloads/Kellvyn/") == true &&
                        result.content.contains("svg_download=Downloads/Kellvyn/")
                    return KellvynModelDecision.Final("Arte vetorial criada e recebida do Laboratório Invisível.")
                }
            }
            val engine = KellvynCentralExecutionEngine(
                inference = inference,
                tools = registry,
                authorization = KellvynProjectWorkspaceTools.authorization(KellvynProjectWriteApprovalGate())
            )
            val result = engine.run("Crie um logotipo PNG de alta definição para meu aplicativo.")
            assertTrue("A execução central não concluiu: $result", result is KellvynAgentResult.Completed)
            val completed = result as KellvynAgentResult.Completed
            assertEquals(1, completed.toolCalls)
            assertEquals(2, inferenceCalls)
            assertTrue("O cérebro não recebeu o resultado verificável do renderizador.", observedArtifact)
            assertEquals(
                "Arte vetorial criada e recebida do Laboratório Invisível.",
                completed.answer
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun centralSingleCoreExposesOnlyRegisteredProtocolToolsWithoutAgents() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = KellvynRuntime(context)
        try {
            val registry = runtime.createProjectWorkspaceToolRegistry()
            val registeredSpecs = registry.descriptions()
            val protocolSpecs = registry.descriptionsForKn004Protocol()
            val expectedReadOnly = setOf(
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
                "studio_capability_inventory"
            )
            assertEquals(15, protocolSpecs.size)
            assertEquals(
                expectedReadOnly,
                protocolSpecs.filter { it.risk == KellvynToolRisk.READ_ONLY }.map { it.name }.toSet()
            )
            assertEquals(
                setOf("vector_render_artwork"),
                protocolSpecs.filter { it.risk == KellvynToolRisk.ARTIFACT_CREATE }.map { it.name }.toSet()
            )
            assertTrue(protocolSpecs.none { KellvynStudioCapability.IMAGE_GENERATION in it.capabilities })
            assertTrue(protocolSpecs.none {
                val name = it.name.lowercase()
                name.startsWith("agent_") || name.contains("specialist") || name.contains("delegate")
            })
            assertTrue(registeredSpecs.none {
                val name = it.name.lowercase()
                name.startsWith("agent_") || name.contains("specialist") || name.contains("delegate")
            })
            assertTrue(protocolSpecs.last().capabilities.contains(KellvynStudioCapability.DOWNLOAD_EXPORT))
        } finally {
            runtime.close()
        }
    }
}
