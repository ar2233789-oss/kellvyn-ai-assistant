package com.kellvyn.assistant.neural

import com.kellvyn.assistant.KellvynProtocolBehaviorGate
import java.util.Random

/**
 * Small, single-model chat inference boundary for the original KN-004 brain.
 *
 * The caller supplies the conversation/context text from the main chat. This class owns
 * only model loading and autoregressive generation; it does not create agents, tools,
 * another conversation surface, or a fallback model.
 */
internal class KellvynNeuralChatRuntime(
    private val modelStore: KellvynNeuralModelStore
) {
    data class Status(
        val ready: Boolean,
        val detail: String,
        val qualityApprovedForBenchmark: Boolean = false,
        val qualityReasons: List<String> = emptyList(),
        val depth: Int? = null,
        val contextLength: Int? = null,
        val vocabularySize: Int? = null,
        val modelFingerprint: String? = null,
        val protocolCorpusPresent: Boolean = false
    )

    private data class LoadedModel(
        val tokenizer: KellvynBpeTokenizer,
        val model: KellvynMultiBlockTransformer,
        val endTokenId: Int,
        val fingerprint: String,
        val qualityGate: KellvynMultiBlockTrainingQualityGate.Report,
        val manifest: KellvynMultiBlockTrainingManifest,
        val decoderStrategy: KellvynDecoderStrategy = KellvynDecoderStrategy.GREEDY
    )

    @Volatile
    private var loadedModel: LoadedModel? = null

    @Volatile
    private var behaviorApprovedFingerprint: String? = null

    private val benchmarkThread = ThreadLocal.withInitial { false }

    val isReady: Boolean
        get() = loadedModel != null

    /** Returns a decoder only after the same checkpoint fingerprint passes the TEST gate. */
    fun approvedDecoderStrategy(modelFingerprint: String): KellvynDecoderStrategy? {
        val active = loadedModel ?: return null
        if (active.fingerprint != modelFingerprint ||
            behaviorApprovedFingerprint != modelFingerprint
        ) return null
        return active.decoderStrategy
    }

    /**
     * Loads a checksum-verified KN-004 checkpoint while omitting optimizer moments.
     * No random-weight or third-party fallback is created when the checkpoint is missing.
     */
    @Synchronized
    fun initialize(): Status {
        behaviorApprovedFingerprint = null
        return try {
            val restored = modelStore.loadMultiBlockForInference()
                ?: run {
                    loadedModel = null
                    return Status(
                        ready = false,
                        detail = "Nenhum checkpoint KN-004 treinado foi instalado."
                    )
                }

            val endTokenId = restored.tokenizer.endOfSequenceTokenId
                ?: run {
                    loadedModel = null
                    return Status(
                        ready = false,
                        detail = "O tokenizer salvo não possui token de encerramento; gere um checkpoint KN-004 v2."
                    )
                }

            check(!restored.model.hasTrainingState()) {
                "O carregamento de inferência manteve estados de treinamento na memória."
            }
            val qualityGate = KellvynMultiBlockTrainingQualityGate.evaluate(restored.manifest)
            // Inference weights are immutable after load. Compute their identity once rather
            // than serializing/hashing every parameter again on each generated response.
            val fingerprint = restored.model.parameterFingerprint()
            behaviorApprovedFingerprint = null
            loadedModel = LoadedModel(
                tokenizer = restored.tokenizer,
                model = restored.model,
                endTokenId = endTokenId,
                fingerprint = fingerprint,
                qualityGate = qualityGate,
                manifest = restored.manifest
            )
            Status(
                ready = true,
                detail = if (qualityGate.eligibleForProtocolBenchmark) {
                    "Checkpoint KN-004 carregado; passou pelo gate numérico e pode seguir para benchmark comportamental."
                } else {
                    "Checkpoint KN-004 carregado apenas para inspeção experimental; ainda não pode responder no chat."
                },
                qualityApprovedForBenchmark = qualityGate.eligibleForProtocolBenchmark,
                qualityReasons = qualityGate.reasons,
                depth = restored.model.config.depth,
                contextLength = restored.model.config.contextLength,
                vocabularySize = restored.tokenizer.vocabularySize,
                modelFingerprint = fingerprint,
                protocolCorpusPresent = restored.manifest.entries.count {
                    it.id.startsWith("kn004v4_protocol_")
                } >= KellvynProtocolBehaviorGate.MINIMUM_EXAMPLES
            )
        } catch (error: Exception) {
            loadedModel = null
            Status(
                ready = false,
                detail = error.message?.takeIf { it.isNotBlank() }
                    ?: "Não foi possível validar o checkpoint KN-004."
            )
        }
    }

    /**
     * Loads a just-trained candidate directly from memory for the held-out benchmark.
     * No checkpoint is written or replaced until the benchmark approves this exact model.
     */
    @Synchronized
    fun initializeCandidate(candidate: KellvynMultiBlockTrainingResult): Status {
        behaviorApprovedFingerprint = null
        return try {
            require(candidate.tokenizer.vocabularySize == candidate.model.config.vocabularySize) {
                "O tokenizer e o Transformer candidato usam vocabulários diferentes."
            }
            val endTokenId = candidate.tokenizer.endOfSequenceTokenId
                ?: return Status(
                    ready = false,
                    detail = "O candidato KN-004 não possui token EOS dedicado."
                )
            val qualityGate = KellvynMultiBlockTrainingQualityGate.evaluate(candidate.manifest)
            val fingerprint = candidate.model.parameterFingerprint()
            loadedModel = LoadedModel(
                tokenizer = candidate.tokenizer,
                model = candidate.model,
                endTokenId = endTokenId,
                fingerprint = fingerprint,
                qualityGate = qualityGate,
                manifest = candidate.manifest
            )
            Status(
                ready = true,
                detail = if (qualityGate.eligibleForProtocolBenchmark) {
                    "Candidato KN-004 em memória aprovado no gate numérico; pronto para benchmark TEST."
                } else {
                    "Candidato KN-004 recusado pelo gate numérico; checkpoint anterior preservado."
                },
                qualityApprovedForBenchmark = qualityGate.eligibleForProtocolBenchmark,
                qualityReasons = qualityGate.reasons,
                depth = candidate.model.config.depth,
                contextLength = candidate.model.config.contextLength,
                vocabularySize = candidate.tokenizer.vocabularySize,
                modelFingerprint = fingerprint,
                protocolCorpusPresent = candidate.manifest.entries.count {
                    it.id.startsWith("kn004v4_protocol_")
                } >= KellvynProtocolBehaviorGate.MINIMUM_EXAMPLES
            )
        } catch (error: Exception) {
            loadedModel = null
            Status(
                ready = false,
                detail = error.message?.takeIf { it.isNotBlank() }
                    ?: "Não foi possível validar o candidato KN-004."
            )
        }
    }

    /** Releases the in-memory model reference; the verified checkpoint remains on disk. */
    @Synchronized
    fun unload() {
        loadedModel = null
        behaviorApprovedFingerprint = null
    }

    /**
     * Creates a one-turn prompt using the current supervised format. For multi-turn chat,
     * the caller should include the required history/memory in userContext before calling.
     */
    fun generateReply(
        userText: String,
        maxNewTokens: Int = DEFAULT_MAX_NEW_TOKENS,
        sampling: KellvynSamplingConfig = KellvynSamplingConfig(),
        randomSeed: Long = System.nanoTime(),
        cancellationCheck: () -> Unit = {},
        onPartial: (String) -> Unit = {}
    ): String {
        require(userText.isNotBlank()) { "A mensagem do usuário está vazia." }
        return generateContinuation(
            prompt = "Pergunta: ${userText.trim()} Resposta:",
            maxNewTokens = maxNewTokens,
            sampling = sampling,
            randomSeed = randomSeed,
            cancellationCheck = cancellationCheck,
            onPartial = onPartial
        )
    }

    /**
     * Emits cumulative UTF-8-valid response snapshots from the same local model used by the main chat.
     * Each onPartial callback receives the full response accumulated so far (not a token delta).
     * Cancellation is checked between tokens so a UI/service can stop generation promptly.
     */
    fun generateContinuation(
        prompt: String,
        maxNewTokens: Int = DEFAULT_MAX_NEW_TOKENS,
        sampling: KellvynSamplingConfig = KellvynSamplingConfig(),
        randomSeed: Long = System.nanoTime(),
        cancellationCheck: () -> Unit = {},
        onPartial: (String) -> Unit = {},
        decoderOverride: KellvynDecoderStrategy? = null
    ): String {
        require(prompt.isNotBlank()) { "O contexto de geração está vazio." }
        require(prompt.length <= MAX_PROMPT_CHARS) { "O contexto excede o limite de texto KN-004." }
        require(maxNewTokens in 1..MAX_GENERATION_TOKENS) {
            "Quantidade de tokens de resposta fora do limite KN-004."
        }
        cancellationCheck()

        val active = loadedModel ?: throw IllegalStateException(
            "O cérebro neural KN-004 ainda não está carregado. Inicialize um checkpoint validado."
        )
        check(active.qualityGate.eligibleForProtocolBenchmark) {
            "O checkpoint KN-004 ainda não passou pelo quality gate: " +
                active.qualityGate.reasons.joinToString(" ")
        }
        check(
            benchmarkThread.get() == true ||
                behaviorApprovedFingerprint == active.fingerprint
        ) {
            "O checkpoint KN-004 ainda precisa passar pelo benchmark comportamental TEST antes de responder."
        }
        val maxTokenizerSafeChars = minOf(
            MAX_PROMPT_CHARS,
            (MAX_TOKENIZER_WORK_BYTES / (maxOf(1, active.tokenizer.mergeCount).toLong() * 4L))
                .coerceAtLeast(1L)
                .toInt()
        )
        val safePrompt = if (prompt.length <= maxTokenizerSafeChars) {
            prompt
        } else {
            // Keep the newest context without cutting a UTF-16 surrogate pair in half.
            var start = prompt.length - maxTokenizerSafeChars
            if (start > 0 && start < prompt.length &&
                Character.isLowSurrogate(prompt[start]) &&
                Character.isHighSurrogate(prompt[start - 1])
            ) {
                start++
            }
            prompt.substring(start)
        }
        val encoded = active.tokenizer.encode(safePrompt)
        require(encoded.isNotEmpty()) { "O tokenizer não produziu tokens para o contexto." }

        // Keep the tail of a long context so the newest user instruction and answer prefix
        // remain visible inside the model's fixed context window.
        val contextLength = active.model.config.contextLength
        val prefix = if (encoded.size <= contextLength) {
            encoded
        } else {
            encoded.copyOfRange(encoded.size - contextLength, encoded.size)
        }

        val decoder = decoderOverride ?: active.decoderStrategy
        if (decoder == KellvynDecoderStrategy.BEAM_SEARCH) {
            val beamTokens = active.model.generateBeamSearch(
                prefixTokenIds = prefix,
                maxNewTokens = maxNewTokens,
                endTokenId = active.endTokenId,
                beamWidth = DEFAULT_BEAM_WIDTH,
                candidatesPerBeam = DEFAULT_BEAM_CANDIDATES,
                lengthPenalty = DEFAULT_BEAM_LENGTH_PENALTY,
                cancellationCheck = cancellationCheck
            )
            cancellationCheck()
            val answer = active.tokenizer.decode(beamTokens).trim()
            check(!answer.contains('\uFFFD')) {
                "O checkpoint KN-004 produziu uma sequência UTF-8 inválida; a resposta foi recusada."
            }
            if (answer.isEmpty()) {
                throw IllegalStateException(
                    "O checkpoint KN-004 não gerou texto. Não vou apresentar uma resposta vazia como sucesso."
                )
            }
            onPartial(answer)
            return answer
        }

        val session = active.model.newGenerationSession(prefix)
        val generatedTokens = ArrayList<Int>(maxNewTokens)
        val random = Random(randomSeed)
        var streamedText = ""
        for (step in 0 until maxNewTokens) {
            cancellationCheck()
            val nextToken = KellvynTokenSampler.sample(
                probabilities = session.nextTokenProbabilities(),
                recentTokens = generatedTokens,
                config = sampling,
                random = random
            )
            if (nextToken == active.endTokenId) break

            session.appendToken(nextToken)
            generatedTokens += nextToken

            // BPE tokens represent UTF-8 byte fragments. Decode the full generated sequence
            // so a multibyte Portuguese character is never split and corrupted per token.
            val decoded = active.tokenizer.decode(generatedTokens.toIntArray())
            if (!decoded.contains('\uFFFD')) {
                streamedText = decoded
                onPartial(streamedText)
            }
        }
        cancellationCheck()

        val answer = active.tokenizer.decode(generatedTokens.toIntArray()).trim()
        check(!answer.contains('\uFFFD')) {
            "O checkpoint KN-004 produziu uma sequência UTF-8 inválida; a resposta foi recusada."
        }
        if (answer != streamedText) onPartial(answer)
        if (answer.isEmpty()) {
            throw IllegalStateException(
                "O checkpoint KN-004 não gerou texto. Não vou apresentar uma resposta vazia como sucesso."
            )
        }
        return answer
    }

    /**
     * Selects a decoder using a deterministic, class-stratified VALIDATION sample (direct
     * answers plus every protocol example), then evaluates held-out TEST exactly once with that
     * decoder. Both partitions are checked against their original IDs, content hashes and
     * provenance before generation.
     * A successful TEST report unlocks controlled local inference for this fingerprint.
     * Call from a worker thread; generation is CPU-bound.
     */
    fun runBehaviorBenchmark(
        examples: List<KellvynInstructionTrainingExample>,
        maxNewTokens: Int = MAX_GENERATION_TOKENS,
        cancellationCheck: () -> Unit = {},
        onGenerated: ((KellvynInstructionTrainingExample, String) -> Unit)? = null,
        validationExamples: List<KellvynInstructionTrainingExample> = emptyList()
    ): KellvynNeuralBehaviorBenchmark.Report {
        require(maxNewTokens in 1..MAX_GENERATION_TOKENS)
        val active = loadedModel ?: throw IllegalStateException(
            "Carregue um checkpoint KN-004 antes do benchmark comportamental."
        )
        check(active.qualityGate.eligibleForProtocolBenchmark) {
            "O quality gate numérico precisa passar antes do benchmark comportamental."
        }

        fun verifyPartition(
            partitionExamples: List<KellvynInstructionTrainingExample>,
            expectedSplit: KellvynTrainingSplit
        ) {
            val manifestEntries = active.manifest.entries
                .filter { it.split == expectedSplit }
                .associateBy { it.id }
            val ids = partitionExamples.map { it.id }
            require(
                partitionExamples.size == manifestEntries.size &&
                    ids.distinct().size == ids.size &&
                    ids.toSet() == manifestEntries.keys &&
                    partitionExamples.all { it.split == expectedSplit }
            ) {
                "O benchmark $expectedSplit precisa usar exatamente os exemplos dessa partição."
            }
            require(partitionExamples.all { example ->
                val entry = manifestEntries[example.id] ?: return@all false
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((example.prompt + "\u0000" + example.completion).toByteArray(Charsets.UTF_8))
                    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
                digest == entry.contentSha256 &&
                    example.provenance.permission == entry.permission &&
                    example.provenance.licenseId == entry.licenseId &&
                    example.provenance.sourceReference == entry.sourceReference &&
                    example.provenance.rightsEvidence == entry.rightsEvidence
            }) {
                "O benchmark $expectedSplit contém texto ou proveniência divergente do manifesto."
            }
        }

        require(examples.map { it.id }.distinct().size == examples.size) {
            "O benchmark TEST precisa conter cada ID exatamente uma vez."
        }
        verifyPartition(examples, KellvynTrainingSplit.TEST)
        if (validationExamples.isNotEmpty()) {
            verifyPartition(validationExamples, KellvynTrainingSplit.VALIDATION)
        }

        fun normalizeScoreText(value: String): String =
            value.lowercase()
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
                .replace(Regex("\\s+"), " ")

        fun tokenF1(actualText: String, expectedText: String): Double {
            val actual = normalizeScoreText(actualText).split(' ').filter { it.isNotBlank() }
            val expected = normalizeScoreText(expectedText).split(' ').filter { it.isNotBlank() }
            if (actual.isEmpty() || expected.isEmpty()) return 0.0
            val remaining = expected.toMutableList()
            var overlap = 0
            actual.forEach { token ->
                val index = remaining.indexOf(token)
                if (index >= 0) {
                    overlap++
                    remaining.removeAt(index)
                }
            }
            if (overlap == 0) return 0.0
            val precision = overlap.toDouble() / actual.size
            val recall = overlap.toDouble() / expected.size
            return 2.0 * precision * recall / (precision + recall)
        }

        fun validationProbe(): List<KellvynInstructionTrainingExample> {
            if (validationExamples.isEmpty()) return emptyList()
            val direct = validationExamples.filterNot { it.id.startsWith("kn004v4_protocol_") }
                .sortedBy { it.id.hashCode() }
            val protocol = validationExamples.filter { it.id.startsWith("kn004v4_protocol_") }
                .sortedBy { it.id.hashCode() }
            val selected = if (direct.size >= 20 && protocol.size >= 20) {
                direct.take(40) + protocol.sortedBy { it.id.hashCode() }
            } else {
                validationExamples.sortedBy { it.id.hashCode() }.take(80)
            }
            require(selected.size >= KellvynNeuralBehaviorBenchmark.MINIMUM_EXAMPLES) {
                "VALIDATION não tem amostras suficientes para escolher o decodificador."
            }
            return selected
        }

        fun generate(
            example: KellvynInstructionTrainingExample,
            decoder: KellvynDecoderStrategy
        ): String {
            cancellationCheck()
            val targetLength = active.tokenizer.encode(example.completion).size
            val boundedTokens = (targetLength + 32).coerceAtLeast(32).coerceAtMost(maxNewTokens)
            return try {
                generateContinuation(
                    prompt = example.prompt.trim(),
                    maxNewTokens = boundedTokens,
                    sampling = KellvynSamplingConfig(
                        temperature = 0.1f,
                        topK = 1,
                        topP = 1.0f
                    ),
                    randomSeed = example.id.hashCode().toLong(),
                    cancellationCheck = cancellationCheck,
                    decoderOverride = decoder
                )
            } catch (error: IllegalStateException) {
                if (
                    error.message?.contains("não gerou texto") == true ||
                    error.message?.contains("sequência UTF-8 inválida") == true
                ) {
                    ""
                } else {
                    throw error
                }
            }
        }

        val fingerprint = active.fingerprint
        benchmarkThread.set(true)
        try {
            var selectedDecoder = KellvynDecoderStrategy.GREEDY
            val validation = validationProbe()
            if (validation.isNotEmpty()) {
                fun scoreValidation(decoder: KellvynDecoderStrategy): Pair<Double, Double> {
                    var exact = 0
                    var f1 = 0.0
                    validation.forEach { example ->
                        cancellationCheck()
                        val actual = normalizeScoreText(generate(example, decoder))
                        val expected = normalizeScoreText(example.completion)
                        if (actual == expected) exact++
                        f1 += tokenF1(actual, expected)
                    }
                    return exact.toDouble() / validation.size to f1 / validation.size
                }
                val greedy = scoreValidation(KellvynDecoderStrategy.GREEDY)
                val beam = scoreValidation(KellvynDecoderStrategy.BEAM_SEARCH)
                if (beam.first > greedy.first && beam.second >= greedy.second) {
                    selectedDecoder = KellvynDecoderStrategy.BEAM_SEARCH
                }
                println(
                    "KN004_DECODER_VALIDATION " +
                        "samples=${validation.size}; selected=$selectedDecoder; " +
                        "greedyExact=${greedy.first}; greedyF1=${greedy.second}; " +
                        "beamExact=${beam.first}; beamF1=${beam.second}"
                )
            }

            val report = KellvynNeuralBehaviorBenchmark.evaluate(
                modelFingerprint = fingerprint,
                examples = examples
            ) { example ->
                val generated = generate(example, selectedDecoder)
                onGenerated?.invoke(example, generated)
                generated
            }
            if (report.eligibleForIntegrationReview) {
                behaviorApprovedFingerprint = fingerprint
                loadedModel = active.copy(decoderStrategy = selectedDecoder)
            }
            return report
        } finally {
            benchmarkThread.remove()
        }
    }

    private companion object {
        const val DEFAULT_MAX_NEW_TOKENS = 96
        const val MAX_GENERATION_TOKENS = 1_024
        const val MAX_PROMPT_CHARS = 16_000
        const val DEFAULT_BEAM_WIDTH = 4
        const val DEFAULT_BEAM_CANDIDATES = 8
        const val DEFAULT_BEAM_LENGTH_PENALTY = 0.6
        const val MAX_TOKENIZER_WORK_BYTES = 40_000_000L
    }
}
