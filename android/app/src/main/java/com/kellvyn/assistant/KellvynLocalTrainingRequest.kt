package com.kellvyn.assistant

import java.text.Normalizer
import java.util.Locale

/** Explicit owner command gate for starting the local KN-004 JSONL training path. */
internal object KellvynLocalTrainingRequest {
    fun isExplicit(prompt: String): Boolean {
        val currentRequest = currentRequest(prompt) ?: return false
        return TRAINING_COMMAND.containsMatchIn(currentRequest)
    }

    /** The joint profile is selected only by an explicit protocol-training command. */
    fun isJointProtocolExplicit(prompt: String): Boolean {
        val currentRequest = currentRequest(prompt) ?: return false
        return TRAINING_COMMAND.containsMatchIn(currentRequest) &&
            JOINT_PROTOCOL_MARKER.containsMatchIn(currentRequest)
    }

    private fun currentRequest(prompt: String): String? {
        val normalized = Normalizer.normalize(prompt, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trim()

        // MainActivity may prepend a saved transcript after process recreation. Only
        // the segment after its explicit current-request marker may start training.
        return if (normalized.startsWith(RESTORED_HISTORY_PREFIX)) {
            val markerIndex = normalized.lastIndexOf(RESTORED_CURRENT_REQUEST_MARKER)
            if (markerIndex < 0) null
            else normalized.substring(markerIndex + RESTORED_CURRENT_REQUEST_MARKER.length).trim()
        } else {
            normalized
        }
    }

    private val TRAINING_COMMAND = Regex(
        "^(?:por favor[,]?\\\\s*)?(?:pode\\\\s+)?(?:treinar|treine|iniciar treinamento(?:\\\\s+do)?)\\\\s+(?:o\\\\s+)?(?:cerebro local|kn[- ]?004)\\\\b"
    )
    private val JOINT_PROTOCOL_MARKER = Regex(
        "\\\\b(?:protocolo|ferramentas?|kellvyn/?1)\\\\b"
    )

    private const val RESTORED_HISTORY_PREFIX =
        "historico recente da conversa salva neste aparelho"
    private const val RESTORED_CURRENT_REQUEST_MARKER = "pedido atual do usuario:"

    fun isJsonlFile(displayName: String?): Boolean {
        val safeName = displayName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            ?: return false
        return safeName.endsWith(".jsonl", ignoreCase = true)
    }
}
