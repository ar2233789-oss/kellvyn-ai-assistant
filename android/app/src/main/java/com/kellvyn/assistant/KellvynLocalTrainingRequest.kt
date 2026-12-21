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

        return normalized.contains("treinar cerebro local") ||
            Regex("\\btreinar\\s+kn[- ]?004\\b").containsMatchIn(normalized) ||
            (
                normalized.contains("iniciar treinamento") &&
                    Regex("\\bkn[- ]?004\\b").containsMatchIn(normalized)
                )
    }

    fun isJsonlFile(displayName: String?): Boolean {
        val safeName = displayName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\\\')
            ?.trim()
            ?: return false
        return safeName.endsWith(".jsonl", ignoreCase = true)
    }
}
