package com.kellvyn.assistant

import java.text.Normalizer
import java.util.Locale

/** Explicit owner command gate for starting the local KN-004 JSONL training path. */
internal object KellvynLocalTrainingRequest {
    fun isExplicit(prompt: String): Boolean {
        val normalized = Normalizer.normalize(prompt, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trim()

        // MainActivity may prepend a saved transcript after process recreation. Only
        // the segment after its explicit current-request marker may start training.
        val currentRequest = if (
            normalized.startsWith(RESTORED_HISTORY_PREFIX)
        ) {
            val markerIndex = normalized.lastIndexOf(RESTORED_CURRENT_REQUEST_MARKER)
            if (markerIndex < 0) return false
            normalized.substring(markerIndex + RESTORED_CURRENT_REQUEST_MARKER.length).trim()
        } else {
            normalized
        }

        val command = Regex(
            "^(?:por favor[,]?\\s*)?(?:pode\\s+)?(?:treinar|treine|iniciar treinamento(?:\\s+do)?)\\s+(?:o\\s+)?(?:cerebro local|kn[- ]?004)\\b"
        )
        return command.containsMatchIn(currentRequest)
    }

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
