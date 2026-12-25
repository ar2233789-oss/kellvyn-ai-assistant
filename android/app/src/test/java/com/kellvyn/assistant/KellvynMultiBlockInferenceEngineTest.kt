package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynBpeTokenizer
import com.kellvyn.assistant.neural.KellvynMultiBlockTransformer
import com.kellvyn.assistant.neural.KellvynSamplingConfig
import com.kellvyn.assistant.neural.KellvynTokenSampler
import java.util.Random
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
    fun boundedGenerationCanReturnNaturalTextWithoutAnEosToken() {
        val tokenizer = KellvynBpeTokenizer.train(listOf("resposta limitada"), maxMerges = 0)
        val model = KellvynMultiBlockTransformer.create(
            KellvynMultiBlockTransformer.Config(
                vocabularySize = tokenizer.vocabularySize,
                contextLength = 32,
                embeddingSize = 8,
                headCount = 1,
                feedForwardSize = 12,
                depth = 1
            )
        )
        val engine = KellvynMultiBlockInferenceEngine(model, tokenizer)
        val generated = tokenizer.encode("resposta limitada").filter {
            it != tokenizer.endOfSequenceTokenId
        }

        assertEquals(
            KellvynModelDecision.Final("resposta limitada"),
            engine.decodeGeneratedTokens(generated)
        )
        assertEquals(96, KellvynMultiBlockInferenceEngine.Config().maxGenerationTokens)
    }

    @Test
    fun defaultInferenceUsesUnpenalizedGreedyTokensForBytePairFragments() {
        val config = KellvynMultiBlockInferenceEngine.Config()
        assertEquals(0.0f, config.repetitionPenalty, 0.0f)

        val tokenizer = KellvynBpeTokenizer.train(listOf("a a"), maxMerges = 0)
        val model = KellvynMultiBlockTransformer.create(
            KellvynMultiBlockTransformer.Config(
                vocabularySize = tokenizer.vocabularySize,
                contextLength = 32,
                embeddingSize = 8,
                headCount = 1,
                feedForwardSize = 12,
                depth = 1
            )
        )
        val engine = KellvynMultiBlockInferenceEngine(model, tokenizer, config)
        val probabilities = FloatArray(tokenizer.vocabularySize)
        probabilities[' '.code] = 0.42f
        probabilities['a'.code] = 0.41f
        probabilities['b'.code] = 0.17f

        // A repeated space/letter is common in UTF-8 byte fallback and must not be
        // suppressed by a whole-answer cumulative penalty.
        assertEquals(
            ' '.code,
            engine.selectToken(
                probabilities = probabilities,
                generatedCounts = IntArray(tokenizer.vocabularySize).also {
                    it[' '.code] = 12
                    it['a'.code] = 8
                },
                temperature = config.temperature,
                repetitionPenalty = config.repetitionPenalty
            )
        )
    }

    @Test
    fun greedySelectionMatchesSharedSamplerTemperatureAndRepetitionOrder() {
        val tokenizer = KellvynBpeTokenizer.train(listOf("a b"), maxMerges = 0)
        val model = KellvynMultiBlockTransformer.create(
            KellvynMultiBlockTransformer.Config(
                vocabularySize = tokenizer.vocabularySize,
                contextLength = 32,
                embeddingSize = 8,
                headCount = 1,
                feedForwardSize = 12,
                depth = 1
            )
        )
        val engine = KellvynMultiBlockInferenceEngine(model, tokenizer)
        val probabilities = floatArrayOf(0.7f, 0.3f)
        val generatedCounts = intArrayOf(1, 0)
        val recentTokens = listOf(0)
        val expected = KellvynTokenSampler.sample(
            probabilities = probabilities,
            recentTokens = recentTokens,
            config = KellvynSamplingConfig(
                temperature = 0.1f,
                topK = 1,
                topP = 1.0f,
                repetitionPenalty = 2.0f
            ),
            random = Random(0L)
        )

        assertEquals(0, expected)
        assertEquals(
            expected,
            engine.selectToken(
                probabilities = probabilities,
                generatedCounts = generatedCounts,
                temperature = 0.1f,
                repetitionPenalty = 2.0f
            )
        )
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
