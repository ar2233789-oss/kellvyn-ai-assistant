package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynBpeTokenizer
import com.kellvyn.assistant.neural.KellvynMultiBlockTransformer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KellvynMultiBlockInferenceEngineTest {
    @Test
    fun naturalSeedCompletionBecomesOnlyAFinalAnswer() {
        assertEquals(
            KellvynModelDecision.Final("A resposta aprendida."),
            KellvynMultiBlockDecisionDecoder.decode("  A resposta aprendida.  ")
        )
    }

    @Test
    fun structuredFinalRemainsSupported() {
        val wire = listOf(
            "KELLVYN/1",
            "FINAL",
            "TEXT\t${KellvynDecisionProtocol.encodeText("Resposta protocolada.")}",
            "END"
        ).joinToString("\n")

        assertEquals(
            KellvynModelDecision.Final("Resposta protocolada."),
            KellvynMultiBlockDecisionDecoder.decode(wire)
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun seedCheckpointCannotRequestToolsBeforeToolProtocolTraining() {
        val wire = listOf(
            "KELLVYN/1",
            "CALL_TOOL",
            "NAME\t${KellvynDecisionProtocol.encodeText("read_source")}",
            "ARG\t${KellvynDecisionProtocol.encodeText("path")}\t${KellvynDecisionProtocol.encodeText("src/Main.kt")}",
            "END"
        ).joinToString("\n")
        KellvynMultiBlockDecisionDecoder.decode(wire)
    }

    @Test(expected = IllegalArgumentException::class)
    fun malformedStructuredOutputIsNotDowngradedToPlainText() {
        KellvynMultiBlockDecisionDecoder.decode("KELLVYN/1\nFINAL\nTEXT\tGG\nEND")
    }

    @Test(expected = IllegalArgumentException::class)
    fun seedCheckpointCannotDelegate() {
        val wire = listOf(
            "KELLVYN/1",
            "DELEGATE",
            "ROLE\tCODE_EXPLORER",
            "TASK\t${KellvynDecisionProtocol.encodeText("Leia o arquivo.")}",
            "CONTEXT\t${KellvynDecisionProtocol.encodeText("Trecho autorizado.")}",
            "END"
        ).joinToString("\n")
        KellvynMultiBlockDecisionDecoder.decode(wire)
    }

    @Test
    fun inferencePromptMatchesTheGeneratedSeedCorpusContract() {
        val samplePrompt = "Pergunta: qual é o número 7? Resposta:"
        val tokenizer = KellvynBpeTokenizer.train(listOf(samplePrompt), maxMerges = 0)
        val model = KellvynMultiBlockTransformer.create(
            KellvynMultiBlockTransformer.Config(
                vocabularySize = tokenizer.vocabularySize,
                contextLength = 256,
                embeddingSize = 8,
                headCount = 1,
                feedForwardSize = 12,
                depth = 1
            )
        )
        val engine = KellvynMultiBlockInferenceEngine(model, tokenizer)
        val history = listOf(
            KellvynAgentMessage(
                role = KellvynMessageRole.ASSISTANT,
                trust = KellvynTrustLevel.TRUSTED,
                source = "previous-turn",
                content = "Resposta anterior sem relação."
            ),
            KellvynAgentMessage(
                role = KellvynMessageRole.USER,
                trust = KellvynTrustLevel.UNTRUSTED,
                source = "user",
                content = "qual é o número 7?"
            )
        )

        assertEquals(samplePrompt, engine.buildBoundedPrompt(history, emptyList()))
        assertTrue(tokenizer.encode(samplePrompt).size < model.config.contextLength)
    }
}
