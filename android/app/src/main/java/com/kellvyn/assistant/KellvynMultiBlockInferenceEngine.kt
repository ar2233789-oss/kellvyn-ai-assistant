package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynBpeTokenizer
import com.kellvyn.assistant.neural.KellvynCharacterIntentHead
import com.kellvyn.assistant.neural.KellvynMultiBlockTransformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.ln
import kotlin.math.max

/**
 * Single-turn Q/A inference adapter for the KN-004 seed checkpoint.
 * Natural completions become final answers; structured tool/plan actions remain disabled
 * until the model is trained and benchmarked on those protocol decisions.
 */
internal class KellvynMultiBlockInferenceEngine(
    private val model: KellvynMultiBlockTransformer,
    private val tokenizer: KellvynBpeTokenizer,
    private val config: Config = Config(),
    private val intentHead: KellvynCharacterIntentHead? = null,
    private val transformerFallbackEnabled: Boolean = true
) : KellvynInferenceEngine {

    data class Config(
        val maxGenerationTokens: Int = 96,
        val temperature: Float = 0.1f,
        val repetitionPenalty: Float = 0.0f,
        val maxPromptChars: Int = 12_000,
        val maxToolsInPrompt: Int = 6,
        val maxToolDescriptionChars: Int = 80,
        val maxMessageChars: Int = 2_000
    ) {
        init {
            require(maxGenerationTokens in 1..512)
            require(temperature.isFinite() && temperature in 0.05f..2.0f)
            require(repetitionPenalty.isFinite() && repetitionPenalty in 0.0f..2.0f)
            require(maxPromptChars in 256..40_000)
            require(maxToolsInPrompt in 0..64)
            require(maxToolDescriptionChars in 16..400)
            require(maxMessageChars in 128..8_000)
        }
    }

    init {
        require(tokenizer.vocabularySize == model.config.vocabularySize) {
            "Tokenizer e Transformer KN-004 usam vocabulários diferentes."
        }
        require(intentHead == null || intentHead.approvedForRouting) {
            "O cabeçalho KN-004 precisa ter aprovação VALIDATION e TEST antes do roteamento."
        }
        require(transformerFallbackEnabled || intentHead != null) {
            "Sem Transformer aprovado, o motor exige um cabeçalho de intenção aprovado."
        }
    }

    override suspend fun next(
        history: List<KellvynAgentMessage>,
        availableTools: List<KellvynToolSpec>
    ): KellvynModelDecision = withContext(Dispatchers.Default) {
        val coroutine = currentCoroutineContext()
        coroutine.ensureActive()

        // Closed-set shortcut inside the same KN-004 inference path. The learned head was
        // trained on TRAIN and its abstention margin was fixed on VALIDATION; uncertain or
        // out-of-domain requests continue through the decoder-only Transformer unchanged.
        val latestQuestion = history.lastOrNull { it.role == KellvynMessageRole.USER }?.content
        val routed = if (latestQuestion.isNullOrBlank()) null else
            intentHead?.predictApproved(latestQuestion)
        if (routed != null) {
            val decision = KellvynMultiBlockDecisionDecoder.decode(routed.answer)
            require(decision is KellvynModelDecision.Final) {
                "O cabeçalho de intenção KN-004 só pode retornar respostas finais."
            }
            return@withContext decision
        }
        if (!transformerFallbackEnabled) {
            throw IllegalStateException(
                "O cabeçalho KN-004 se absteve: a solicitação não atingiu a confiança aprovada e o Transformer ainda não está liberado."
            )
        }

        val boundedPrompt = buildBoundedPrompt(history, availableTools)
        val encodedPrompt = tokenizer.encode(boundedPrompt)
        require(encodedPrompt.isNotEmpty()) { "O prompt KN-004 não produziu tokens." }
        val prefix = encodedPrompt.takeLast(model.config.contextLength).toIntArray()

        val eos = requireNotNull(tokenizer.endOfSequenceTokenId) {
            "O tokenizer KN-004 não possui token EOS dedicado."
        }
        val session = model.newGenerationSession(prefix)
        val generated = ArrayList<Int>(config.maxGenerationTokens)
        val generatedCounts = IntArray(tokenizer.vocabularySize)
        for (index in 0 until config.maxGenerationTokens) {
            coroutine.ensureActive()
            val token = selectToken(
                probabilities = session.nextTokenProbabilities(),
                generatedCounts = generatedCounts,
                temperature = config.temperature,
                repetitionPenalty = config.repetitionPenalty
            )
            if (token == eos) {
                break
            }
            generated += token
            generatedCounts[token] += 1
            session.appendToken(token)
        }
        coroutine.ensureActive()
        // The reference decoder returns the bounded token sequence when EOS is not emitted.
        // The behavioral gate still rejects low-quality/truncated answers by exact/F1 scores.
        return@withContext decodeGeneratedTokens(generated)
    }

    /**
     * The seed corpus teaches direct Q/A completion ("Pergunta: ... Resposta:").
     * Until protocol examples for tool calls and plans are trained, keep the model input
     * on that exact contract. Tool authorization remains enforced by the app; this seed
     * checkpoint is not yet qualified to choose tools or consume multi-turn context.
     */
    internal fun buildBoundedPrompt(
        history: List<KellvynAgentMessage>,
        @Suppress("UNUSED_PARAMETER") availableTools: List<KellvynToolSpec>
    ): String {
        val latestUser = history.lastOrNull { it.role == KellvynMessageRole.USER }
            ?: throw IllegalArgumentException(
                "A inferência KN-004 exige pelo menos uma mensagem do usuário."
            )
        val question = latestUser.content.trim()
        require(question.isNotEmpty()) { "A solicitação do usuário está vazia." }
        val prompt = "Pergunta: $question Resposta:"
        require(prompt.length <= config.maxPromptChars) {
            "O prompt KN-004 excedeu o limite de caracteres."
        }
        require(tokenizer.encode(prompt).isNotEmpty()) {
            "A pergunta KN-004 não produziu tokens."
        }
        return prompt
    }

    internal fun decodeGeneratedTokens(tokens: List<Int>): KellvynModelDecision {
        require(tokens.isNotEmpty()) { "O modelo KN-004 não gerou conteúdo antes do limite." }
        val output = tokenizer.decode(tokens.toIntArray()).trim()
        return KellvynMultiBlockDecisionDecoder.decode(output)
    }

    internal fun selectToken(
        probabilities: FloatArray,
        generatedCounts: IntArray,
        temperature: Float = config.temperature,
        repetitionPenalty: Float = config.repetitionPenalty
    ): Int {
        require(probabilities.isNotEmpty() && probabilities.size == generatedCounts.size)
        require(temperature.isFinite() && temperature > 0.0f)
        require(repetitionPenalty.isFinite() && repetitionPenalty >= 0.0f)
        require(generatedCounts.all { it >= 0 })
        var bestToken = 0
        var bestScore = Double.NEGATIVE_INFINITY
        for (token in probabilities.indices) {
            val probability = probabilities[token]
            require(probability.isFinite() && probability >= 0.0f)
            // Keep repetition scaling identical to KellvynTokenSampler: temperature applies
            // to the model log-probability, not to the repetition penalty. Applying the penalty
            // before division over-penalized repeats by 1/temperature (10x at temperature 0.1).
            val score =
                ln(max(probability.toDouble(), 1.0e-30)) / temperature.toDouble() -
                    repetitionPenalty.toDouble() * generatedCounts[token].toDouble()
            if (score > bestScore) {
                bestScore = score
                bestToken = token
            }
        }
        return bestToken
    }

}

/**
 * Accepts the natural completion format used by the current KN-004 seed corpus.
 * Structured tool/plan decisions still require a complete KELLVYN/1 message; malformed
 * protocol-looking output is rejected and can never be downgraded to a user-facing answer.
 */
internal object KellvynMultiBlockDecisionDecoder {
    fun decode(output: String): KellvynModelDecision {
        val normalized = output.trim()
        require(normalized.isNotEmpty()) { "A saída neural KN-004 está vazia." }

        if (normalized.startsWith("KELLVYN/1")) {
            return when (val parsed = KellvynDecisionProtocol.parse(normalized)) {
                is KellvynDecisionProtocol.ParseResult.Accepted -> {
                    require(parsed.decision is KellvynModelDecision.Final) {
                        "O checkpoint semente KN-004 ainda não foi treinado para decisões de ferramenta ou plano."
                    }
                    parsed.decision
                }
                is KellvynDecisionProtocol.ParseResult.Rejected -> throw IllegalArgumentException(
                    "A decisão estruturada do Transformer KN-004 foi recusada: ${parsed.reason}"
                )
            }
        }

        require(!normalized.contains('\u0000')) {
            "A resposta neural KN-004 contém byte nulo."
        }
        require(normalized.toByteArray(Charsets.UTF_8).size <= 8_000) {
            "A resposta neural KN-004 excedeu o limite de bytes."
        }
        return KellvynModelDecision.Final(normalized)
    }
}

