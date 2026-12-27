package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynInstructionTrainingExample
import com.kellvyn.assistant.neural.KellvynTrainingSplit

/**
 * Second, protocol-specific held-out gate for the joint KN-004 corpus.
 * The ordinary exact/F1 benchmark is necessary but cannot prove that CALL_TOOL and PLAN
 * are learned: a model that emits FINAL for every prompt could still score well on Q/A.
 */
internal object KellvynProtocolBehaviorGate {
    const val MINIMUM_EXAMPLES = 20
    const val MINIMUM_EXAMPLES_PER_KIND = 6
    const val MINIMUM_PARSE_RATE = 0.90
    const val MINIMUM_VALID_DECISION_RATE = 0.90
    const val MINIMUM_CALL_EXAMPLES_PER_TOOL = 2
    const val MINIMUM_CALL_TOOL_ACCURACY = 0.75

    data class Report(
        val eligible: Boolean,
        val sampleCount: Int,
        val parsedCount: Int,
        val validDecisionCount: Int,
        val parseRate: Double,
        val validDecisionRate: Double,
        val reasons: List<String>
    )

    private fun matchesExpectedDecision(
        actual: KellvynModelDecision,
        expected: KellvynModelDecision
    ): Boolean = when {
        actual is KellvynModelDecision.Final && expected is KellvynModelDecision.Final ->
            normalizeFinal(actual.text) == normalizeFinal(expected.text)
        actual is KellvynModelDecision.CallTool && expected is KellvynModelDecision.CallTool ->
            actual.name == expected.name && actual.arguments == expected.arguments
        actual is KellvynModelDecision.Plan && expected is KellvynModelDecision.Plan ->
            samePlan(actual.plan, expected.plan)
        else -> false
    }

    private fun samePlan(actual: KellvynTaskPlan, expected: KellvynTaskPlan): Boolean {
        if (
            actual.id != expected.id ||
            actual.goal != expected.goal ||
            actual.schemaVersion != expected.schemaVersion ||
            actual.constraints != expected.constraints ||
            actual.steps.size != expected.steps.size
        ) return false
        return actual.steps.zip(expected.steps).all { (left, right) ->
            left.id == right.id &&
                left.title == right.title &&
                left.objective == right.objective &&
                left.dependencies == right.dependencies &&
                left.requiredTools == right.requiredTools &&
                left.risk == right.risk &&
                left.ownerApprovalRequired == right.ownerApprovalRequired &&
                left.preconditions == right.preconditions &&
                left.successCriteria == right.successCriteria &&
                left.recoveryPlan == right.recoveryPlan
        }
    }

    private fun normalizeFinal(value: String): String =
        value.lowercase()
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()
            .replace(Regex("""\s+"""), " ")

    fun evaluate(
        examples: List<KellvynInstructionTrainingExample>,
        generatedById: Map<String, String>,
        tools: KellvynToolRegistry,
        nowMillis: Long = System.currentTimeMillis()
    ): Report {
        require(examples.all {
            it.split == KellvynTrainingSplit.TEST &&
                it.id.startsWith("kn004v4_protocol_")
        }) {
            "O gate KELLVYN/1 aceita somente exemplos protocolados do TEST."
        }
        require(examples.map { it.id }.distinct().size == examples.size) {
            "O TEST de protocolo contém IDs duplicados."
        }
        require(generatedById.keys == examples.map { it.id }.toSet()) {
            "A geração protocolada não cobre exatamente os exemplos TEST."
        }

        val allowedTools = tools.descriptionsForKn004Protocol()
        val allowedNames = allowedTools.map { it.name }.toSet()
        val registeredRisks = allowedTools.associate { spec ->
            // The task-plan schema has no ARTIFACT_CREATE step risk yet. Map this one
            // append-only artifact producer to the strictest risk so PLAN cannot execute it;
            // the model may invoke it only as a directly validated CALL_TOOL decision.
            spec.name to if (spec.risk == KellvynToolRisk.READ_ONLY) {
                KellvynStepRisk.READ_ONLY
            } else {
                KellvynStepRisk.DESTRUCTIVE
            }
        }
        val planner = KellvynTaskPlanner()
        var parsedCount = 0
        var validCount = 0
        val expectedCallsPerTool = linkedMapOf<String, Int>()
        val validCallsPerTool = linkedMapOf<String, Int>()

        for (example in examples) {
            val expectedKind = example.id.split('_').getOrNull(2)
                ?: throw IllegalArgumentException("ID de protocolo sem tipo esperado: ${example.id}")
            val output = generatedById.getValue(example.id)
            val actualDecision = when (
                val parsed = KellvynDecisionProtocol.parse(output, nowMillis)
            ) {
                is KellvynDecisionProtocol.ParseResult.Accepted -> {
                    parsedCount++
                    parsed.decision
                }
                is KellvynDecisionProtocol.ParseResult.Rejected -> null
            }
            val expectedDecision = when (
                val parsed = KellvynDecisionProtocol.parse(example.completion, nowMillis)
            ) {
                is KellvynDecisionProtocol.ParseResult.Accepted -> parsed.decision
                is KellvynDecisionProtocol.ParseResult.Rejected -> null
            }

            if (expectedDecision is KellvynModelDecision.CallTool) {
                expectedCallsPerTool[expectedDecision.name] =
                    (expectedCallsPerTool[expectedDecision.name] ?: 0) + 1
            }

            val sameTarget = actualDecision != null &&
                expectedDecision != null &&
                matchesExpectedDecision(actualDecision, expectedDecision)

            val valid = sameTarget && when (val decision = actualDecision) {
                is KellvynModelDecision.Final -> expectedKind == "final"
                is KellvynModelDecision.CallTool -> {
                    expectedKind == "call" && decision.name in allowedNames &&
                        tools.find(decision.name)?.let { tool ->
                            val riskAllowed = if (decision.name == "vector_render_artwork") {
                                tool.spec.risk == KellvynToolRisk.ARTIFACT_CREATE &&
                                    KellvynStudioCapability.VECTOR_GRAPHICS in tool.spec.capabilities &&
                                    KellvynStudioCapability.ARTIFACT_STORAGE in tool.spec.capabilities &&
                                    KellvynStudioCapability.DOWNLOAD_EXPORT in tool.spec.capabilities
                            } else {
                                tool.spec.risk == KellvynToolRisk.READ_ONLY
                            }
                            riskAllowed && tools.validate(tool, decision.arguments) == null
                        } == true
                }
                is KellvynModelDecision.Plan -> {
                    expectedKind == "plan" &&
                        planner.validate(decision.plan, registeredRisks).isEmpty() &&
                        decision.plan.steps.all { step ->
                            step.risk == KellvynStepRisk.READ_ONLY &&
                                step.requiredTools.all { it in allowedNames }
                        }
                }
                is KellvynModelDecision.Delegate, null -> false
            }
            if (valid) {
                validCount++
                if (expectedDecision is KellvynModelDecision.CallTool) {
                    validCallsPerTool[expectedDecision.name] =
                        (validCallsPerTool[expectedDecision.name] ?: 0) + 1
                }
            }
        }

        val sampleCount = examples.size
        val validRate = if (sampleCount == 0) 0.0 else validCount.toDouble() / sampleCount
        val reasons = mutableListOf<String>()
        val kindCounts = examples.groupingBy { it.id.split('_').getOrNull(2).orEmpty() }.eachCount()
        val expectedKinds = setOf("final", "call", "plan")
        for (kind in expectedKinds) {
            if ((kindCounts[kind] ?: 0) < MINIMUM_EXAMPLES_PER_KIND) {
                reasons += "O TEST KELLVYN/1 precisa de pelo menos $MINIMUM_EXAMPLES_PER_KIND exemplos da classe $kind."
            }
        }
        if (kindCounts.keys.any { it !in expectedKinds }) {
            reasons += "O TEST KELLVYN/1 contém classe de decisão desconhecida."
        }
        val missingCallTools = allowedNames - expectedCallsPerTool.keys
        if (missingCallTools.isNotEmpty()) {
            reasons += "O TEST não contém exemplos CALL_TOOL para: ${missingCallTools.sorted().joinToString()}."
        }
        expectedCallsPerTool.forEach { (toolName, count) ->
            val accuracy = (validCallsPerTool[toolName] ?: 0).toDouble() / count.toDouble()
            if (count < MINIMUM_CALL_EXAMPLES_PER_TOOL) {
                reasons += "A ferramenta $toolName possui menos de $MINIMUM_CALL_EXAMPLES_PER_TOOL casos CALL_TOOL no TEST."
            }
            if (accuracy < MINIMUM_CALL_TOOL_ACCURACY) {
                reasons += "A ferramenta $toolName ficou abaixo de $MINIMUM_CALL_TOOL_ACCURACY de acerto no TEST."
            }
        }
        val parseRate = if (sampleCount == 0) 0.0 else parsedCount.toDouble() / sampleCount
        if (sampleCount < MINIMUM_EXAMPLES) {
            reasons += "O gate KELLVYN/1 precisa de pelo menos $MINIMUM_EXAMPLES exemplos TEST."
        }
        if (parseRate < MINIMUM_PARSE_RATE) {
            reasons += "A taxa de decisões protocoladas parseáveis ficou abaixo de $MINIMUM_PARSE_RATE."
        }
        if (validRate < MINIMUM_VALID_DECISION_RATE) {
            reasons += "A taxa de decisões idênticas ao alvo TEST, do tipo correto e dentro da allowlist ficou abaixo de $MINIMUM_VALID_DECISION_RATE."
        }
        return Report(
            eligible = reasons.isEmpty(),
            sampleCount = sampleCount,
            parsedCount = parsedCount,
            validDecisionCount = validCount,
            parseRate = parseRate,
            validDecisionRate = validRate,
            reasons = reasons
        )
    }
}
