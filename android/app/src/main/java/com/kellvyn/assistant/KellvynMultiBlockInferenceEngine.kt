package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynBpeTokenizer
import com.kellvyn.assistant.neural.KellvynMultiBlockTransformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Single-turn Q/A inference adapter for the KN-004 seed checkpoint.
 * Natural completions become final answers; structured tool/plan actions remain disabled
 * until the model is trained and benchmarked on those protocol decisions.
 */
internal class KellvynMultiBlockInferenceEngine(
    private val model: KellvynMultiBlockTransformer,
    private val tokenizer: KellvynBpeTokenizer,
    private val config: Config = Config()
) : KellvynInferenceEngine {

    data class Config(
        val maxGenerationTokens: Int = 64,
        val maxPromptChars: Int = 12_000,
        val maxToolsInPrompt: Int = 6,
        val maxToolDescriptionChars: Int = 80,
        val maxMessageChars: Int = 2_000
    ) {
        init {
            require(maxGenerationTokens in 1..256)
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
        require(config.maxGenerationTokens < model.config.contextLength) {
            "A geração precisa reservar espaço de contexto para o Transformer KN-004."
        }
    }

    override suspend fun next(
        history: List<KellvynAgentMessage>,
        availableTools: List<KellvynToolSpec>
    ): KellvynModelDecision = withContext(Dispatchers.Default) {
        val coroutine = currentCoroutineContext()
        coroutine.ensureActive()
        val boundedPrompt = buildBoundedPrompt(history, availableTools)
        val prefix = tokenizer.encode(boundedPrompt)
        val promptBudget = model.config.contextLength - config.maxGenerationTokens
        require(prefix.isNotEmpty() && prefix.size <= promptBudget) {
            "O prompt KN-004 ocupa ${prefix.size} tokens; o orçamento é $promptBudget."
        }

        val eos = requireNotNull(tokenizer.endOfSequenceTokenId) {
            "O tokenizer KN-004 não possui token EOS dedicado."
        }
        val session = model.newGenerationSession(prefix)
        val generated = ArrayList<Int>(config.maxGenerationTokens)
        var terminated = false
        for (index in 0 until config.maxGenerationTokens) {
            coroutine.ensureActive()
            val token = session.predictNext()
            if (token == eos) {
                terminated = true
                break
            }
            generated += token
            session.appendToken(token)
        }
        coroutine.ensureActive()
        if (!terminated) {
            throw IllegalArgumentException(
                "O Transformer KN-004 atingiu o limite de geração sem emitir EOS."
            )
        }

        val output = tokenizer.decode(generated.toIntArray()).trim()
        KellvynMultiBlockDecisionDecoder.decode(output)
    }

    /**
     * The seed corpus teaches direct Q/A completion ("Pergunta: ... Resposta:").
     * Until protocol examples for tool calls and plans are trained, keep the model input
     * on that exact contract. Tool authorization remains enforced by the app; this seed
     * checkpoint is not yet qualified to choose tools or consume multi-turn context.
     */
    internal fun buildBoundedPrompt(
        history: List<KellvynAgentMessage>,
        availableTools: List<KellvynToolSpec>
    ): String {
        require(availableTools.size <= config.maxToolsInPrompt) {
            "O catálogo de ferramentas excedeu o limite do prompt KN-004."
        }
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
        val tokenCount = tokenizer.encode(prompt).size
        val budget = model.config.contextLength - config.maxGenerationTokens
        require(tokenCount in 1..budget) {
            "A pergunta KN-004 ocupa $tokenCount tokens; o orçamento é $budget."
        }
        return prompt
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

