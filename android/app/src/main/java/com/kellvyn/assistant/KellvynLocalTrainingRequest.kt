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

        val command = Regex(
            "^(?:por favor[,]?\\s*)?(?:pode\\s+)?(?:treinar|treine|iniciar treinamento(?:\\s+do)?)\\s+(?:o\\s+)?(?:cerebro local|kn[- ]?004)\\b"
        )
        return command.containsMatchIn(normalized)
    }

    fun isJsonlFile(displayName: String?): Boolean {
        val safeName = displayName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            ?: return false
        return safeName.endsWith(".jsonl", ignoreCase = true)
    }
}
