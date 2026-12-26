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
    const val MINIMUM_PARSE_RATE = 0.90
    const val MINIMUM_VALID_DECISION_RATE = 0.90

    data class Report(
        val eligible: Boolean,
        val sampleCount: Int,
        val parsedCount: Int,
        val validDecisionCount: Int,
        val parseRate: Double,
        val validDecisionRate: Double,
        val reasons: List<String>
    )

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
            spec.name to KellvynStepRisk.READ_ONLY
        }
        val planner = KellvynTaskPlanner()
        var parsedCount = 0
        var validCount = 0

        for (example in examples) {
            val expectedKind = example.id.split('_').getOrNull(2)
                ?: throw IllegalArgumentException("ID de protocolo sem tipo esperado: ${example.id}")
            val output = generatedById.getValue(example.id)
            val decision = when (val parsed = KellvynDecisionProtocol.parse(output, nowMillis)) {
                is KellvynDecisionProtocol.ParseResult.Accepted -> {
                    parsedCount++
                    parsed.decision
                }
                is KellvynDecisionProtocol.ParseResult.Rejected -> null
            } ?: continue

            val valid = when (decision) {
                is KellvynModelDecision.Final -> expectedKind == "final"
                is KellvynModelDecision.CallTool -> {
                    if (expectedKind != "call" || decision.name !in allowedNames) {
                        false
                    } else {
                        val tool = tools.find(decision.name)
                        tool != null && tools.validate(tool, decision.arguments) == null
                    }
                }
                is KellvynModelDecision.Plan -> {
                    expectedKind == "plan" &&
                        planner.validate(decision.plan, registeredRisks).isEmpty() &&
                        decision.plan.steps.all { step ->
                            step.risk == KellvynStepRisk.READ_ONLY &&
                                step.requiredTools.all { it in allowedNames }
                        }
                }
                is KellvynModelDecision.Delegate -> false
            }
            if (valid) validCount++
        }

        val sampleCount = examples.size
        val parseRate = if (sampleCount == 0) 0.0 else parsedCount.toDouble() / sampleCount
        val validRate = if (sampleCount == 0) 0.0 else validCount.toDouble() / sampleCount
        val reasons = mutableListOf<String>()
        if (sampleCount < MINIMUM_EXAMPLES) {
            reasons += "O gate KELLVYN/1 precisa de pelo menos $MINIMUM_EXAMPLES exemplos TEST."
        }
        if (parseRate < MINIMUM_PARSE_RATE) {
            reasons += "A taxa de decisões protocoladas parseáveis ficou abaixo de $MINIMUM_PARSE_RATE."
        }
        if (validRate < MINIMUM_VALID_DECISION_RATE) {
            reasons += "A taxa de decisões do tipo correto e dentro da allowlist ficou abaixo de $MINIMUM_VALID_DECISION_RATE."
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
