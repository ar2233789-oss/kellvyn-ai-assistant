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
    fun eachSpecialistReceivesOnlyTheReadOnlyToolsBackedByRegisteredModules() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = KellvynRuntime(context)
        try {
            val registry = runtime.createProjectWorkspaceToolRegistry()
            val registeredSpecs = registry.descriptions()
            val protocolSpecs = registry.descriptionsForKn004Protocol()
            assertEquals(15, protocolSpecs.size)
            assertEquals(14, protocolSpecs.count { it.risk == KellvynToolRisk.READ_ONLY })
            assertEquals(15, protocolSpecs.size)
            assertEquals("vector_render_artwork", protocolSpecs.last().name)
            assertEquals(KellvynToolRisk.ARTIFACT_CREATE, protocolSpecs.last().risk)
            assertTrue(protocolSpecs.none { it.name.contains("specialist", ignoreCase = true) })
            assertTrue(protocolSpecs.none { it.name.contains("delegate", ignoreCase = true) })
            assertTrue(KellvynStudioCapability.DOWNLOAD_EXPORT in protocolSpecs.last().capabilities)
            assertTrue(protocolSpecs.none { KellvynStudioCapability.IMAGE_GENERATION in it.capabilities })

            val visualRequestTools = registry.descriptionsForPrompt(
                history = listOf(
                    KellvynAgentMessage(
                        role = KellvynMessageRole.USER,
                        trust = KellvynTrustLevel.USER_PROVIDED,
                        source = "user",
                        content = "Crie um logotipo PNG de alta definição para meu aplicativo."
                    )
                ),
                maxTools = 6
            )
            assertTrue(
                "O cérebro não recebeu o renderizador quando o usuário pediu um logotipo PNG.",
                visualRequestTools.any { it.name == "vector_render_artwork" }
            )

            val artifactToolNames = registeredSpecs
                .filter { KellvynStudioCapability.ARTIFACT_STORAGE in it.capabilities }
                .map { it.name }
                .toSet()
            assertEquals(
                setOf(
                    "artifact_store_status", "artifact_list_task", "artifact_verify",
                    "image_inspect", "image_resize", "animation_render_spritesheet",
                    "vector_render_artwork"
                ),
                artifactToolNames
            )
            assertTrue(registeredSpecs.any {
                KellvynStudioCapability.RASTER_IMAGE_EDIT in it.capabilities
            })
            assertTrue(registeredSpecs.any {
                KellvynStudioCapability.ANIMATION in it.capabilities
            })
            assertTrue(registeredSpecs.any {
                KellvynStudioCapability.VECTOR_GRAPHICS in it.capabilities
            })
            assertFalse(KellvynStudioCapability.IMAGE_GENERATION in registeredSpecs
                .flatMap { it.capabilities }.toSet())
            assertEquals(
                KellvynToolRisk.READ_ONLY,
                registeredSpecs.single { it.name == KellvynInvisibleStudioCatalogTool.TOOL_NAME }.risk
            )
            assertTrue(registeredSpecs.any {
                KellvynStudioCapability.ANDROID_BUILD_DIAGNOSTICS in it.capabilities
            })
            assertFalse(registeredSpecs.any {
                KellvynStudioCapability.ANDROID_BUILD in it.capabilities
            })
            assertTrue(registeredSpecs.any {
                KellvynStudioCapability.TASK_QUEUE_DIAGNOSTICS in it.capabilities
            })
            assertTrue(registeredSpecs.any {
                KellvynStudioCapability.BOT_DIAGNOSTICS in it.capabilities
            })
            val workflowToolNames = registeredSpecs
                .filter { KellvynStudioCapability.WORKFLOW_AUTOMATION in it.capabilities }
                .map { it.name }
                .toSet()
            assertEquals(
                setOf("automation_schedule_resource_snapshot", "automation_cancel_queued_task"),
                workflowToolNames
            )
            assertEquals(
                KellvynToolRisk.READ_ONLY,
                registeredSpecs.single { it.name == "automation_task_status" }.risk
            )
            val notImplementedYet = setOf(
                KellvynStudioCapability.IMAGE_GENERATION,
                KellvynStudioCapability.VIDEO_GENERATION,
                KellvynStudioCapability.AUDIO_GENERATION,
                KellvynStudioCapability.GAME_INTERACTION,
                KellvynStudioCapability.APP_CONTROL,
                KellvynStudioCapability.SCENE_3D,
                KellvynStudioCapability.CODE_EXECUTION
            )
            assertTrue(registeredSpecs.none { spec ->
                spec.capabilities.any { it in notImplementedYet }
            })

            val codeNavigation = setOf(
                "workspace_list_projects",
                "workspace_list_files",
                "workspace_read_file",
                "code_find_symbols",
                "code_find_references",
                "code_file_outline"
            )
            val securityAudit = setOf("security_scan_project")
            val dataModeling = setOf("data_inspect_structure")
            val deviceDiagnostics = setOf("device_resource_snapshot")
            val workflowAutomation = setOf(
                "automation_queue_status",
                "automation_task_status",
                KellvynBotOperationsStudio.HEALTH_TOOL
            )
            val agentDesign = setOf(
                KellvynAgentCreationStudio.CATALOG_TOOL,
                KellvynAgentCreationStudio.INSPECT_TOOL,
                KellvynAgentCreationStudio.PROFILE_HISTORY_TOOL,
                KellvynAgentCreationStudio.PROFILE_PENDING_DIFF_TOOL,
                KellvynAgentCreationStudio.PROFILE_REVISION_PREVIEW_TOOL
            )
            val agentLabTools = setOf(
                KellvynAgentLabStudio.ENVIRONMENT_STATUS_TOOL,
                KellvynAgentLabStudio.TRACE_LIST_TOOL,
                KellvynAgentLabStudio.TRACE_INSPECT_TOOL,
                KellvynAgentLabStudio.TRACE_COMPARE_TOOL,
                KellvynAgentLabStudio.SPECIALIST_MATRIX_TOOL,
                KellvynAgentLabStudio.DELEGATION_METRICS_TOOL,
                KellvynAgentLabStudio.BENCHMARK_READINESS_TOOL
            )
            val agentEvaluation = setOf(
                KellvynAgentCreationStudio.VALIDATE_TOOL,
                KellvynAgentCreationStudio.BENCHMARK_CATALOG_TOOL
            ) + agentLabTools

            val expectedByRole = mapOf(
                KellvynSpecialistRole.RESEARCHER to dataModeling,
                KellvynSpecialistRole.CODE_EXPLORER to codeNavigation + dataModeling,
                KellvynSpecialistRole.REVIEWER to codeNavigation + securityAudit + dataModeling + agentEvaluation,
                KellvynSpecialistRole.TEST_ANALYST to deviceDiagnostics +
                    setOf("android_build_environment_status") + agentEvaluation,
                KellvynSpecialistRole.REASONING_ANALYST to dataModeling + deviceDiagnostics +
                    setOf(KellvynAgentLabStudio.ENVIRONMENT_STATUS_TOOL),
                KellvynSpecialistRole.LEARNING_ANALYST to dataModeling + agentEvaluation,
                KellvynSpecialistRole.PROGRAMMING_ARCHITECT to codeNavigation + dataModeling + agentDesign + agentEvaluation,
                KellvynSpecialistRole.MEMORY_ANALYST to setOf("memory_search"),
                KellvynSpecialistRole.SECURITY_ANALYST to codeNavigation + securityAudit + setOf("android_build_environment_status") + agentEvaluation,
                KellvynSpecialistRole.PLANNING_ANALYST to workflowAutomation + deviceDiagnostics + dataModeling + agentDesign + agentEvaluation,
                KellvynSpecialistRole.DEBUGGER to codeNavigation + deviceDiagnostics + setOf("android_build_environment_status") + agentEvaluation,
                KellvynSpecialistRole.AUDITOR to codeNavigation + securityAudit + dataModeling +
                    setOf("android_build_environment_status", "image_inspect") + agentDesign + agentEvaluation,
                KellvynSpecialistRole.OPERATIONS_ANALYST to deviceDiagnostics + workflowAutomation + agentEvaluation,
                KellvynSpecialistRole.VISUAL_ANALYST to setOf("image_inspect")
            )

            assertEquals(KellvynSpecialistRole.values().toSet(), expectedByRole.keys)

            expectedByRole.forEach { (role, expectedNames) ->
                assertEquals(
                    "Ferramentas READ_ONLY reais divergiram da matriz para $role.",
                    expectedNames,
                    KellvynSpecialistToolPolicy.permittedReadOnlyToolNames(role, registeredSpecs)
                )
            }

            assertEquals(
                setOf("wikipedia_search"),
                registeredSpecs
                    .filter { it.risk == KellvynToolRisk.NETWORK_READ }
                    .map { it.name }
                    .toSet()
            )
            assertEquals(
                "Somente o Pesquisador pode receber NETWORK_READ para WEB_RESEARCH quando habilitado.",
                setOf("wikipedia_search"),
                KellvynSpecialistToolPolicy.permittedToolNames(
                    KellvynSpecialistRole.RESEARCHER,
                    registeredSpecs,
                    allowNetworkRead = true
                ) - KellvynSpecialistToolPolicy.permittedReadOnlyToolNames(
                    KellvynSpecialistRole.RESEARCHER,
                    registeredSpecs
                )
            )
            KellvynSpecialistRole.values()
                .filter { it != KellvynSpecialistRole.RESEARCHER }
                .forEach { role ->
                    assertEquals(
                        emptySet<String>(),
                        KellvynSpecialistToolPolicy.permittedToolNames(
                            role,
                            registeredSpecs,
                            allowNetworkRead = true
                        ) - KellvynSpecialistToolPolicy.permittedReadOnlyToolNames(role, registeredSpecs)
                    )
                }

            // Only explicit side-effecting tools remain outside read-only specialist subsets.
            assertEquals(
                setOf(
                    "workspace_write_file", "workspace_delete_file", "wikipedia_search",
                    "image_resize", "animation_render_spritesheet", "vector_render_artwork",
                    "automation_schedule_resource_snapshot", "automation_cancel_queued_task"
                ),
                registeredSpecs
                    .filter { it.risk != KellvynToolRisk.READ_ONLY }
                    .map { it.name }
                    .toSet()
            )
        } finally {
            runtime.close()
        }
    }
}
