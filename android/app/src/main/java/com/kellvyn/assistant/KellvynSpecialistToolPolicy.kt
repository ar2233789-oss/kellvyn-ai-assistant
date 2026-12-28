package com.kellvyn.assistant

/**
 * Static, fail-closed capability matrix for specialist delegation.
 *
 * A model may request a smaller subset, but it cannot grant a role a capability absent from
 * this policy. Risk filtering is still performed independently by KellvynToolRegistry.
 */
internal object KellvynSpecialistToolPolicy {
    // Compatibility-only subsets for the retired specialist API. None of these roles or
    // legacy agent studios is registered in the central KN-004 runtime.
    private val roleCapabilities: Map<KellvynSpecialistRole, Set<KellvynStudioCapability>> = mapOf(
        KellvynSpecialistRole.RESEARCHER to setOf(
            KellvynStudioCapability.WEB_RESEARCH,
            KellvynStudioCapability.DATA_MODELING
        ),
        KellvynSpecialistRole.CODE_EXPLORER to setOf(
            KellvynStudioCapability.CODE_NAVIGATION,
            KellvynStudioCapability.DATA_MODELING
        ),
        KellvynSpecialistRole.REVIEWER to setOf(
            KellvynStudioCapability.CODE_NAVIGATION,
            KellvynStudioCapability.SECURITY_AUDIT,
            KellvynStudioCapability.DATA_MODELING
        ),
        KellvynSpecialistRole.TEST_ANALYST to setOf(
            KellvynStudioCapability.ANDROID_BUILD_DIAGNOSTICS,
            KellvynStudioCapability.DEVICE_DIAGNOSTICS
        ),
        KellvynSpecialistRole.REASONING_ANALYST to setOf(
            KellvynStudioCapability.DATA_MODELING,
            KellvynStudioCapability.DEVICE_DIAGNOSTICS
        ),
        KellvynSpecialistRole.LEARNING_ANALYST to setOf(
            KellvynStudioCapability.DATA_MODELING
        ),
        KellvynSpecialistRole.PROGRAMMING_ARCHITECT to setOf(
            KellvynStudioCapability.CODE_NAVIGATION,
            KellvynStudioCapability.DATA_MODELING
        ),
        KellvynSpecialistRole.MEMORY_ANALYST to setOf(
            KellvynStudioCapability.MEMORY_READ
        ),
        KellvynSpecialistRole.SECURITY_ANALYST to setOf(
            KellvynStudioCapability.SECURITY_AUDIT,
            KellvynStudioCapability.CODE_NAVIGATION,
            KellvynStudioCapability.ANDROID_BUILD_DIAGNOSTICS
        ),
        KellvynSpecialistRole.PLANNING_ANALYST to setOf(
            KellvynStudioCapability.WORKFLOW_AUTOMATION,
            KellvynStudioCapability.TASK_QUEUE_DIAGNOSTICS,
            KellvynStudioCapability.BOT_DIAGNOSTICS,
            KellvynStudioCapability.DEVICE_DIAGNOSTICS,
            KellvynStudioCapability.DATA_MODELING
        ),
        KellvynSpecialistRole.DEBUGGER to setOf(
            KellvynStudioCapability.CODE_NAVIGATION,
            KellvynStudioCapability.ANDROID_BUILD_DIAGNOSTICS,
            KellvynStudioCapability.DEVICE_DIAGNOSTICS
        ),
        KellvynSpecialistRole.AUDITOR to setOf(
            KellvynStudioCapability.CODE_NAVIGATION,
            KellvynStudioCapability.ANDROID_BUILD_DIAGNOSTICS,
            KellvynStudioCapability.VISUAL_ANALYSIS,
            KellvynStudioCapability.SECURITY_AUDIT,
            KellvynStudioCapability.DATA_MODELING
        ),
        KellvynSpecialistRole.OPERATIONS_ANALYST to setOf(
            KellvynStudioCapability.DEVICE_DIAGNOSTICS,
            KellvynStudioCapability.WORKFLOW_AUTOMATION,
            KellvynStudioCapability.TASK_QUEUE_DIAGNOSTICS,
            KellvynStudioCapability.BOT_DIAGNOSTICS
        ),
        KellvynSpecialistRole.VISUAL_ANALYST to setOf(
            KellvynStudioCapability.VISUAL_ANALYSIS
        )
    )

    fun capabilitiesFor(role: KellvynSpecialistRole): Set<KellvynStudioCapability> =
        roleCapabilities[role].orEmpty()

    fun permittedReadOnlyToolNames(
        role: KellvynSpecialistRole,
        specs: List<KellvynToolSpec>
    ): Set<String> = permittedToolNames(role, specs, allowNetworkRead = false)

    /**
     * Network reads are a separate risk class. Only the Researcher may receive a tool that
     * declares WEB_RESEARCH, and only when the owner-controlled web-access switch is enabled.
     */
    fun permittedToolNames(
        role: KellvynSpecialistRole,
        specs: List<KellvynToolSpec>,
        allowNetworkRead: Boolean
    ): Set<String> {
        val capabilities = capabilitiesFor(role)
        if (capabilities.isEmpty()) return emptySet()
        return specs.asSequence()
            .filter { spec ->
                spec.risk == KellvynToolRisk.READ_ONLY ||
                    (
                        allowNetworkRead &&
                            spec.risk == KellvynToolRisk.NETWORK_READ &&
                            KellvynStudioCapability.WEB_RESEARCH in spec.capabilities &&
                            KellvynStudioCapability.WEB_RESEARCH in capabilities
                        )
            }
            .filter { it.capabilities.isNotEmpty() && it.capabilities.any { capability ->
                capability in capabilities
            } }
            .map { it.name }
            .toSet()
    }

    fun deniedRequestedNames(
        role: KellvynSpecialistRole,
        requestedNames: Set<String>,
        specs: List<KellvynToolSpec>,
        allowNetworkRead: Boolean = false
    ): Set<String> = requestedNames - permittedToolNames(role, specs, allowNetworkRead)
}
