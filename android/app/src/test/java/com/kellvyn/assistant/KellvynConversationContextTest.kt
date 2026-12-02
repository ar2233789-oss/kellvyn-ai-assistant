package com.kellvyn.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KellvynConversationContextTest {
    @Test
    fun keepsUserAndAssistantRolesSeparateAndMarksBothAsUntrustedContext() {
        val context = KellvynConversationContext()

        context.appendTurn("Lembre que o projeto se chama Aurora.", "O projeto se chama Aurora.")

        val history = context.snapshot()
        assertEquals(2, history.size)
        assertEquals(KellvynMessageRole.USER, history[0].role)
        assertEquals(KellvynTrustLevel.USER_PROVIDED, history[0].trust)
        assertEquals(KellvynMessageRole.ASSISTANT, history[1].role)
        assertEquals(KellvynTrustLevel.UNTRUSTED, history[1].trust)
        assertTrue(context.hasConversation())
    }

    @Test
    fun evictsWholeOldestTurnsWhenTheTurnLimitIsReached() {
        val context = KellvynConversationContext(
            maxTurns = 2,
            maxTotalChars = 2_000,
            maxMessageChars = 500
        )

        context.appendTurn("Usuário 1", "Assistente 1")
        context.appendTurn("Usuário 2", "Assistente 2")
        context.appendTurn("Usuário 3", "Assistente 3")

        val history = context.snapshot()
        assertEquals(4, history.size)
        assertEquals("Usuário 2", history[0].content)
        assertEquals("Assistente 2", history[1].content)
        assertEquals("Usuário 3", history[2].content)
        assertEquals("Assistente 3", history[3].content)
    }

    @Test
    fun trimsOldestTurnsToRespectTheTotalCharacterBudget() {
        val context = KellvynConversationContext(
            maxTurns = 4,
            maxTotalChars = 512,
            maxMessageChars = 300
        )

        context.appendTurn("U".repeat(160), "A".repeat(160))
        context.appendTurn("B".repeat(160), "C".repeat(160))

        val history = context.snapshot()
        assertEquals(2, history.size)
        assertEquals("B".repeat(160), history[0].content)
        assertEquals("C".repeat(160), history[1].content)
        assertTrue(history.sumOf { it.content.length } <= 512)
    }

    @Test
    fun clearRemovesConversationAndReadinessSignal() {
        val context = KellvynConversationContext()
        context.appendTurn("Oi", "Olá!")

        context.clear()

        assertFalse(context.hasConversation())
        assertTrue(context.snapshot().isEmpty())
    }

    @Test
    fun oversizedMessagesKeepTheirBeginningAndEndingWithinTheLimit() {
        val context = KellvynConversationContext(
            maxTurns = 1,
            maxTotalChars = 1_000,
            maxMessageChars = 128
        )
        val longUserMessage = "INÍCIO-" + "x".repeat(500) + "-FIM"

        context.appendTurn(longUserMessage, "Registrado.")

        val saved = context.snapshot().first().content
        assertTrue(saved.startsWith("INÍCIO-"))
        assertTrue(saved.contains("trecho intermediário omitido"))
        assertTrue(saved.endsWith("-FIM"))
        assertTrue(saved.length <= 128)
    }
}
