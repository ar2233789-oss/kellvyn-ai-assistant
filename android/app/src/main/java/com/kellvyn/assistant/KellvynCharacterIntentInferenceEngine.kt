package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynCharacterIntentBundle
import java.nio.charset.StandardCharsets

/**
 * Restricted single-core inference adapter for the calibrated local intent head.
 *
 * It can answer only the intents represented by its TRAIN labels. It never invents a
 * generative fallback, calls a tool, delegates, or uses a network. Low-confidence and
 * out-of-coverage messages receive an explicit abstention instead of a guessed answer.
 */
internal class KellvynCharacterIntentInferenceEngine(
    private val bundle: KellvynCharacterIntentBundle
) : KellvynInferenceEngine {

    override suspend fun next(
        history: List<KellvynAgentMessage>,
        @Suppress("UNUSED_PARAMETER") availableTools: List<KellvynToolSpec>
    ): KellvynModelDecision {
        val latestUserText = history.lastOrNull { it.role == KellvynMessageRole.USER }
            ?.content
            ?.trim()
            ?: return KellvynModelDecision.Final(ABSTENTION_MESSAGE)

        if (
            latestUserText.isBlank() ||
            latestUserText.toByteArray(StandardCharsets.UTF_8).size !in 1..8_000
        ) {
            return KellvynModelDecision.Final(ABSTENTION_MESSAGE)
        }

        val prediction = bundle.head.predict(latestUserText)
        return if (bundle.calibration.accepts(prediction)) {
            KellvynModelDecision.Final(prediction.answer)
        } else {
            KellvynModelDecision.Final(ABSTENTION_MESSAGE)
        }
    }

    companion object {
        const val ABSTENTION_MESSAGE =
            "Ainda não tenho confiança suficiente para responder a essa solicitação. " +
                "Meu modo atual reconhece apenas um conjunto limitado de intenções conhecidas."
    }
}
