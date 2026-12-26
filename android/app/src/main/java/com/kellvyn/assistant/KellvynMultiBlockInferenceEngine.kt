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
 * Local decoder-only inference adapter for the joint KN-004 KELLVYN/1 corpus.
 * Model output is parsed as a typed decision; only the fixed read-only allowlist is exposed.
 */
internal class KellvynMultiBlockInferenceEngine(
    private val model: KellvynMultiBlockTransformer,
    private val tokenizer: KellvynBpeTokenizer,
    private val config: Config = Config(),
    private val intentHead: KellvynCharacterIntentHead? = null,
    private val transformerFallbackEnabled: Boolean = true
) : KellvynInferenceEngine {

    data class Config(
        val maxGenerationTokens: Int = 1_024,
        val temperature: Float = 0.1f,
        val repetitionPenalty: Float = 0.0f,
        val maxPromptChars: Int = 12_000,
        val maxToolsInPrompt: Int = 6,
        val maxToolDescriptionChars: Int = 80,
        val maxMessageChars: Int = 2_000
    ) {
        init {
            require(maxGenerationTokens in 1..1_024)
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
            return@withContext KellvynModelDecision.Final(routed.answer)
        }
        if (!transformerFallbackEnabled) {
            throw IllegalStateException(
                "O cabeçalho KN-004 se absteve: a solicitação não atingiu a confiança aprovada e o Transformer ainda não está liberado."
            )
        }

        val boundedPrompt = buildBoundedPrompt(history, availableTools)
        val encodedPrompt = tokenizer.encode(boundedPrompt)
        require(encodedPrompt.isNotEmpty()) { "O prompt KN-004 não produziu tokens." }
        require(encodedPrompt.size <= model.config.contextLength) {
            "O prompt KN-004 excede o contexto treinado; a solicitação não será truncada."
        }
        val prefix = encodedPrompt.toIntArray()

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
     * Mirrors gen_protocol_corpus.make_prompt exactly. The central registry supplies
     * the fixed read-only inventory used during training.
     */
    internal fun buildBoundedPrompt(
        history: List<KellvynAgentMessage>,
        availableTools: List<KellvynToolSpec>
    ): String {
        val latestUser = history.lastOrNull { it.role == KellvynMessageRole.USER }
            ?: throw IllegalArgumentException("A inferência KN-004 exige uma mensagem do usuário.")
        val question = latestUser.content
            .replace('\\t', ' ')
            .lineSequence()
            .joinToString(" ")
            .trim()
        require(question.isNotEmpty()) { "A solicitação do usuário está vazia." }

        val expectedNames = listOf(
            "code_find_symbols",
            "code_find_references",
            "code_file_outline",
            "automation_queue_status",
            "automation_task_status"
        )
        require(availableTools.map { it.name } == expectedNames) {
            "O prompt KN-004 exige o inventário fixo de cinco ferramentas somente leitura."
        }
        val lines = mutableListOf(
            "KELLVYN_PROTOCOL_CONTEXT/1",
            "POLICY: núcleo único; sem delegação; use somente ferramenta READ_ONLY listada; não invente evidência; escolha CALL_TOOL, PLAN ou FINAL.",
            "USER: $question",
            "AVAILABLE_TOOLS:"
        )
        availableTools.forEach { tool ->
            require(tool.risk == KellvynToolRisk.READ_ONLY) {
                "O protocolo KN-004 só aceita ferramentas READ_ONLY."
            }
            val arguments = (tool.requiredArguments + tool.optionalArguments).sorted()
            lines += "TOOL name=${tool.name} risk=READ_ONLY args=${arguments.joinToString(",").ifBlank { "none" }}"
        }
        lines += "DECISION:"
        val prompt = lines.joinToString("\n")
        require(prompt.length <= config.maxPromptChars) {
            "O prompt KN-004 excedeu o limite de caracteres."
        }
        require(tokenizer.encode(prompt).isNotEmpty()) {
            "O prompt KN-004 não produziu tokens."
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
 * Strict KELLVYN/1 decoder. Free-form output and DELEGATE are rejected.
 * Tool calls and plans are limited to the fixed READ_ONLY allowlist before kernel execution.
 */
internal object KellvynMultiBlockDecisionDecoder {
    private val allowedTools = setOf(
        "code_find_symbols",
        "code_find_references",
        "code_file_outline",
        "automation_queue_status",
        "automation_task_status"
    )

    fun decode(output: String): KellvynModelDecision {
        val normalized = output.trim()
        require(normalized.isNotEmpty()) { "A saída neural KN-004 está vazia." }
        require(normalized.startsWith("KELLVYN/1\\n")) {
            "A saída neural KN-004 não respeita o protocolo KELLVYN/1."
        }
        val decision = when (val parsed = KellvynDecisionProtocol.parse(normalized)) {
            is KellvynDecisionProtocol.ParseResult.Accepted -> parsed.decision
            is KellvynDecisionProtocol.ParseResult.Rejected -> throw IllegalArgumentException(
                "A decisão estruturada do Transformer KN-004 foi recusada: ${parsed.reason}"
            )
        }
        when (decision) {
            is KellvynModelDecision.Final -> Unit
            is KellvynModelDecision.CallTool -> require(decision.name in allowedTools) {
                "A chamada neural solicitou ferramenta fora da allowlist READ_ONLY."
            }
            is KellvynModelDecision.Plan -> require(decision.plan.steps.all { step ->
                step.risk == KellvynStepRisk.READ_ONLY &&
                    step.requiredTools.all { it in allowedTools }
            }) {
                "O plano neural contém ferramenta ou risco fora da allowlist READ_ONLY."
            }
            is KellvynModelDecision.Delegate -> throw IllegalArgumentException(
                "DELEGATE está permanentemente desabilitado no cérebro central KN-004."
            )
        }
        return decision
    }
}
