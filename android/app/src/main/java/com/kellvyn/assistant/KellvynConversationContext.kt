package com.kellvyn.assistant

/**
 * Short-lived, bounded dialogue state owned by the single central KN runtime.
 *
 * It is intentionally in-memory only. The approved chat screen remains the durable
 * transcript owner and can rehydrate a new runtime after process death.
 */
internal class KellvynConversationContext(
    private val maxTurns: Int = 4,
    private val maxTotalChars: Int = 6_000,
    private val maxMessageChars: Int = 2_500
) {
    private data class Turn(
        val user: String,
        val assistant: String,
        val chars: Int
    )

    private val turns = ArrayDeque<Turn>()
    private var totalChars = 0

    init {
        require(maxTurns in 1..12)
        require(maxTotalChars in 512..16_000)
        require(maxMessageChars in 128..8_000)
    }

    @Synchronized
    fun appendTurn(userText: String, assistantText: String) {
        val user = bound(userText.trim())
        val assistant = bound(assistantText.trim())
        require(user.isNotBlank()) { "A mensagem do usuário não pode estar vazia." }
        require(assistant.isNotBlank()) { "A resposta registrada não pode estar vazia." }

        val turn = Turn(user, assistant, user.length + assistant.length)
        turns.addLast(turn)
        totalChars += turn.chars

        while (turns.size > maxTurns || totalChars > maxTotalChars) {
            totalChars -= turns.removeFirst().chars
        }
    }

    @Synchronized
    fun snapshot(): List<KellvynAgentMessage> = turns.flatMap { turn ->
        listOf(
            KellvynAgentMessage(
                role = KellvynMessageRole.USER,
                trust = KellvynTrustLevel.USER_PROVIDED,
                source = "conversation-history",
                content = turn.user
            ),
            KellvynAgentMessage(
                role = KellvynMessageRole.ASSISTANT,
                trust = KellvynTrustLevel.UNTRUSTED,
                source = "conversation-history",
                content = turn.assistant
            )
        )
    }

    @Synchronized
    fun hasConversation(): Boolean = turns.isNotEmpty()

    @Synchronized
    fun clear() {
        turns.clear()
        totalChars = 0
    }

    private fun bound(value: String): String {
        if (value.length <= maxMessageChars) return value
        val marker = "\n[trecho intermediário omitido para limitar o contexto]\n"
        val available = (maxMessageChars - marker.length).coerceAtLeast(2)
        val first = (available + 1) / 2
        val last = available - first
        return value.take(first) + marker + value.takeLast(last)
    }
}
