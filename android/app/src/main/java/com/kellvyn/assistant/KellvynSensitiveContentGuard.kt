package com.kellvyn.assistant

/** Shared local secret detector used before project text is exposed to the neural context. */
internal object KellvynSensitiveContentGuard {
    private val secretAssignment = Regex(
        """(?i)\b(?:api[_ -]?key|access[_ -]?token|refresh[_ -]?token|password|passwd|client[_ -]?secret)\b\s*[:=]\s*['"]?[A-Za-z0-9._~+/=-]{8,}"""
    )
    private val bearerToken = Regex(
        """(?i)\bauthorization\s*:\s*bearer\s+[A-Za-z0-9._~+/=-]{12,}"""
    )
    private val privateKey = Regex("""-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----""")
    private val commonToken = Regex(
        """\b(?:gh[pousr]_[A-Za-z0-9]{20,}|sk-[A-Za-z0-9_-]{20,}|xox[baprs]-[A-Za-z0-9-]{16,})\b"""
    )

    fun containsSensitiveMaterial(value: String): Boolean =
        secretAssignment.containsMatchIn(value) ||
            bearerToken.containsMatchIn(value) ||
            privateKey.containsMatchIn(value) ||
            commonToken.containsMatchIn(value)
}
