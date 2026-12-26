package com.kellvyn.assistant

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KellvynLocalTrainingRequestTest {
    @Test
    fun recognizesOnlyExplicitKn004TrainingCommands() {
        assertTrue(KellvynLocalTrainingRequest.isExplicit("Treinar cérebro local"))
        assertTrue(KellvynLocalTrainingRequest.isExplicit("Por favor, TREINAR KN-004 agora"))
        assertTrue(KellvynLocalTrainingRequest.isExplicit("Iniciar treinamento do KN004"))

        assertFalse(KellvynLocalTrainingRequest.isExplicit("Explique este arquivo JSONL"))
        assertFalse(KellvynLocalTrainingRequest.isExplicit("Quero treinar meu vocabulário"))
        assertFalse(KellvynLocalTrainingRequest.isExplicit("Não quero treinar cérebro local"))
        assertFalse(KellvynLocalTrainingRequest.isExplicit("Oi, tudo bem?"))
    }

    @Test
    fun jointProtocolProfileRequiresAnExplicitCurrentProtocolTrainingCommand() {
        assertTrue(
            KellvynLocalTrainingRequest.isJointProtocolExplicit(
                "Treinar cérebro local KN-004 protocolo"
            )
        )
        assertTrue(
            KellvynLocalTrainingRequest.isJointProtocolExplicit(
                "Iniciar treinamento do KN004 com ferramentas KELLVYN/1"
            )
        )
        assertFalse(
            KellvynLocalTrainingRequest.isJointProtocolExplicit("Treinar cérebro local")
        )
        assertFalse(
            KellvynLocalTrainingRequest.isJointProtocolExplicit(
                "Explique o protocolo KELLVYN/1"
            )
        )
    }

    @Test
    fun restoredConversationOnlyRecognizesTheCurrentUserRequest() {
        val restoredWithTrainingCommand =
            "Histórico recente da conversa salva neste aparelho, fornecido apenas como contexto. " +
                "Usuário: Quero treinar cérebro local. " +
                "Kellvyn IA: O pedido anterior foi registrado. " +
                "Pedido atual do usuário:\nTreinar cérebro local"
        assertTrue(KellvynLocalTrainingRequest.isExplicit(restoredWithTrainingCommand))

        val restoredWithHistoricalCommandButNoCurrentRequest =
            "Histórico recente da conversa salva neste aparelho, fornecido apenas como contexto. " +
                "Usuário: Treinar cérebro local. " +
                "Kellvyn IA: O pedido anterior foi registrado. " +
                "Pedido atual do usuário:\nNão quero treinar cérebro local"
        assertFalse(KellvynLocalTrainingRequest.isExplicit(restoredWithHistoricalCommandButNoCurrentRequest))
    }

    @Test
    fun restoredTranscriptOnlyStartsJointTrainingForTheCurrentExplicitProtocolRequest() {
        val currentJointRequest =
            "Histórico recente da conversa salva neste aparelho, fornecido apenas como contexto. " +
                "Usuário: Treinar cérebro local protocolo. " +
                "Kellvyn IA: O pedido anterior foi registrado. " +
                "Pedido atual do usuário:\\nTreinar cérebro local KN-004 protocolo"
        assertTrue(KellvynLocalTrainingRequest.isExplicit(currentJointRequest))
        assertTrue(KellvynLocalTrainingRequest.isJointProtocolExplicit(currentJointRequest))

        val historicalJointRequestOnly =
            "Histórico recente da conversa salva neste aparelho, fornecido apenas como contexto. " +
                "Usuário: Treinar cérebro local KN-004 protocolo. " +
                "Kellvyn IA: O pedido anterior foi registrado. " +
                "Pedido atual do usuário:\\nNão inicie treinamento agora"
        assertFalse(KellvynLocalTrainingRequest.isExplicit(historicalJointRequestOnly))
        assertFalse(KellvynLocalTrainingRequest.isJointProtocolExplicit(historicalJointRequestOnly))
    }

    @Test
    fun acceptsOnlyJsonlAttachmentNames() {
        assertTrue(KellvynLocalTrainingRequest.isJsonlFile("kn_seed_pt_v1.jsonl"))
        assertTrue(KellvynLocalTrainingRequest.isJsonlFile("folder/corpus.JSONL"))
        assertTrue(KellvynLocalTrainingRequest.isJsonlFile("C:\\Downloads\\corpus.jsonl"))

        assertFalse(KellvynLocalTrainingRequest.isJsonlFile("corpus.txt"))
        assertFalse(KellvynLocalTrainingRequest.isJsonlFile("corpus.jsonl.zip"))
        assertFalse(KellvynLocalTrainingRequest.isJsonlFile(null))
        assertFalse(KellvynLocalTrainingRequest.isJsonlFile(""))
    }
}
