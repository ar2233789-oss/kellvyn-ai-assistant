package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynCharacterIntentHead

/**
 * Narrow, local-only inference mode for the approved KN-004 intent head.
 * It belongs to the same central kernel and can only return learned FINAL answers.
 * Low-confidence or out-of-domain requests are rejected; no second model or delegation exists.
 */
internal class KellvynCharacterIntentInferenceEngine(
    private val head: KellvynCharacterIntentHead
) : KellvynInferenceEngine {
    init {
        require(head.approvedForRouting) {
            "O cabeçalho de intenção KN-004 não tem aprovação comportamental válida."
        }
    }

    override suspend fun next(
        history: List<KellvynAgentMessage>,
        availableTools: List<KellvynToolSpec>
    ): KellvynModelDecision {
        val question = history.lastOrNull { it.role == KellvynMessageRole.USER }?.content
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("O kernel KN-004 precisa de uma solicitação do usuário.")
        val prediction = head.predictApproved(question)
            ?: throw IllegalStateException(
                "O cabeçalho KN-004 se absteve: a solicitação não atingiu a confiança aprovada."
            )
        val decision = KellvynMultiBlockDecisionDecoder.decode(prediction.answer)
        require(decision is KellvynModelDecision.Final) {
            "O cabeçalho de intenção KN-004 só pode emitir respostas finais."
        }
        return decision
    }
}
