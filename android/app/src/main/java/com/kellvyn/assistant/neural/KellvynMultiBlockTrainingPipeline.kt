package com.kellvyn.assistant.neural

import java.security.MessageDigest
import java.util.Collections
import java.util.Random
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max

internal data class KellvynMultiBlockTrainingConfig(
    val contextLength: Int = 256,
    val embeddingSize: Int = 64,
    val headCount: Int = 4,
    val feedForwardSize: Int = 128,
    val depth: Int = 4,
    val seed: Long = 7L,
    val maxMerges: Int = 192,
    val epochsPerExample: Int = 40,
    val learningRate: Float = 0.003f,
    val weightDecay: Float = 0.01f,
    val maxTotalTrainingSteps: Long = 3_000_000L,
    /** Hard upper bound for estimated training working set before any model weights are allocated. */
    val maxTrainingWorkingSetBytes: Long = 128L * 1024L * 1024L,
    val batchSize: Int = 8,
    val shuffleSeed: Long = 11L,
    val learningRateSchedule: String = "WARMUP_COSINE",
    val scheduledSamplingStartEpochFraction: Float = 0.25f,
    val scheduledSamplingMaxProbability: Float = 0.15f
) {
    init {
        require(contextLength in 1..2048)
        require(embeddingSize in 8..256)
        require(headCount in 1..16)
        require(embeddingSize % headCount == 0)
        require((embeddingSize / headCount) % 2 == 0)
        require(feedForwardSize in 4..1024)
        require(depth in 1..8)
        require(maxMerges in 0..4096)
        require(epochsPerExample in 1..10_000)
        require(learningRate.isFinite() && learningRate in 0.000001f..0.05f)
        require(weightDecay.isFinite() && weightDecay in 0.0f..0.1f)
        require(maxTotalTrainingSteps in 1..3_000_000L)
        require(maxTrainingWorkingSetBytes in 16L * 1024L * 1024L..1024L * 1024L * 1024L)
        require(batchSize in 1..64)
        require(learningRateSchedule in setOf("CONSTANT", "WARMUP_COSINE"))
        require(scheduledSamplingStartEpochFraction.isFinite() &&
            scheduledSamplingStartEpochFraction in 0.0f..0.9f)
        require(scheduledSamplingMaxProbability.isFinite() &&
            scheduledSamplingMaxProbability in 0.0f..0.5f)
    }

    companion object {
        /**
         * Capacity ceiling for RAM/latency experiments, not the recommended training profile.
         * At 769 vocabulary entries it has about 1.77M parameters and a ~101 MiB training
         * working-set estimate. The current 100k-step/500 KB experiment budget severely
         * undertrains this size; do not use it as a production training configuration.
         */
        fun capacityCeilingForMobileBenchmark(): KellvynMultiBlockTrainingConfig =
            KellvynMultiBlockTrainingConfig(
                contextLength = 256,
                embeddingSize = 128,
                headCount = 8,
                feedForwardSize = 512,
                depth = 6,
                maxMerges = 512,
                epochsPerExample = 1,
                learningRate = 0.003f,
                weightDecay = 0.01f,
                maxTotalTrainingSteps = 100_000L,
                maxTrainingWorkingSetBytes = 128L * 1024L * 1024L,
                scheduledSamplingMaxProbability = 0.0f
            )
    }
}

internal data class KellvynMultiBlockTrainingManifest(
    val createdAtMillis: Long,
    val entries: List<KellvynTrainingManifestEntry>,
    val maxMerges: Int,
    val contextLength: Int,
    val embeddingSize: Int,
    val headCount: Int,
    val feedForwardSize: Int,
    val depth: Int,
    val seed: Long,
    val epochsPerExample: Int,
    val learningRate: Float,
    val weightDecay: Float,
    val initialValidationLoss: Double,
    val finalValidationLoss: Double,
    val heldOutTestLoss: Double,
    val totalTrainingSteps: Long,
    val vocabularySize: Int,
    val batchSize: Int = 1,
    val shuffleSeed: Long = 0L,
    val learningRateSchedule: String = "CONSTANT",
    val scheduledSamplingStartEpochFraction: Float = 1.0f,
    val scheduledSamplingMaxProbability: Float = 0.0f,
    val completedEpochs: Int = epochsPerExample,
    val testEvaluationComplete: Boolean = true
) {
    init {
        require(createdAtMillis > 0L)
        require(entries.isNotEmpty())
        require(depth in 1..8)
        require(initialValidationLoss.isFinite() && initialValidationLoss > 0.0)
        require(finalValidationLoss.isFinite() && finalValidationLoss > 0.0)
        require(heldOutTestLoss.isFinite() && heldOutTestLoss > 0.0)
        require(totalTrainingSteps > 0L)
        require(vocabularySize >= 256)
        require(batchSize in 1..64)
        require(learningRateSchedule in setOf("CONSTANT", "WARMUP_COSINE"))
        require(scheduledSamplingStartEpochFraction.isFinite() &&
            scheduledSamplingStartEpochFraction in 0.0f..1.0f)
        require(scheduledSamplingMaxProbability.isFinite() &&
            scheduledSamplingMaxProbability in 0.0f..0.5f)
        require(completedEpochs in 0..epochsPerExample)
    }
}

internal data class KellvynMultiBlockTrainingResult(
    val tokenizer: KellvynBpeTokenizer,
    val model: KellvynMultiBlockTransformer,
    val manifest: KellvynMultiBlockTrainingManifest
)

internal data class KellvynRestoredMultiBlockBundle(
    val tokenizer: KellvynBpeTokenizer,
    val model: KellvynMultiBlockTransformer,
    val manifest: KellvynMultiBlockTrainingManifest
)

/**
 * Local-only, provenance-aware supervised training for KN-004.
 * BPE is trained only on TRAIN. Validation/test never update parameters.
 */
internal object KellvynMultiBlockTrainingPipeline {
    private const val MAX_EXAMPLES = 3_000
    private const val MAX_EXAMPLE_BYTES = 65_536
    private const val MAX_TOTAL_BYTES = 6_000_000L
    private const val MAX_STEPS_PER_EXAMPLE = 50_000L
    private const val MAX_TOKENIZED_EXAMPLE = 100_000L

    /**
     * A saved KN-004 training checkpoint can be resumed only with the exact same corpus,
     * tokenizer merge count and model architecture. Otherwise the caller must start fresh.
     */
    internal fun canResume(
        existing: KellvynRestoredMultiBlockBundle,
        examples: List<KellvynInstructionTrainingExample>,
        config: KellvynMultiBlockTrainingConfig
    ): Boolean {
        if (!existing.model.hasTrainingState()) return false
        if (examples.size !in 3..MAX_EXAMPLES ||
            existing.tokenizer.mergeCount > config.maxMerges
        ) {
            return false
        }
        if (existing.manifest.maxMerges != existing.tokenizer.mergeCount) return false
        val previousConfig = existing.manifest
        if (previousConfig.epochsPerExample != config.epochsPerExample ||
            previousConfig.learningRate != config.learningRate ||
            previousConfig.weightDecay != config.weightDecay ||
            previousConfig.batchSize != config.batchSize ||
            previousConfig.shuffleSeed != config.shuffleSeed ||
            previousConfig.learningRateSchedule != config.learningRateSchedule ||
            previousConfig.scheduledSamplingStartEpochFraction != config.scheduledSamplingStartEpochFraction ||
            previousConfig.scheduledSamplingMaxProbability != config.scheduledSamplingMaxProbability
        ) {
            return false
        }
        val expectedModelConfig = KellvynMultiBlockTransformer.Config(
            vocabularySize = existing.tokenizer.vocabularySize,
            contextLength = config.contextLength,
            embeddingSize = config.embeddingSize,
            headCount = config.headCount,
            feedForwardSize = config.feedForwardSize,
            depth = config.depth,
            seed = config.seed
        )
        if (existing.model.config != expectedModelConfig) return false
        val incoming = manifestEntries(examples).associateBy { it.id }
        val previous = existing.manifest.entries.associateBy { it.id }
        return incoming.size == examples.size &&
            previous.size == existing.manifest.entries.size &&
            incoming == previous
    }

    private fun manifestEntries(
        examples: List<KellvynInstructionTrainingExample>
    ): List<KellvynTrainingManifestEntry> = examples.map { example ->
        KellvynTrainingManifestEntry(
            id = example.id,
            split = example.split,
            permission = example.provenance.permission,
            licenseId = example.provenance.licenseId,
            sourceReference = example.provenance.sourceReference,
            rightsEvidence = example.provenance.rightsEvidence,
            contentSha256 = sha256(example.prompt + "\u0000" + example.completion)
        )
    }

    fun train(
        examples: List<KellvynInstructionTrainingExample>,
        config: KellvynMultiBlockTrainingConfig = KellvynMultiBlockTrainingConfig(),
        createdAtMillis: Long = System.currentTimeMillis(),
        cancellationCheck: () -> Unit = {},
        resumeFrom: KellvynRestoredMultiBlockBundle? = null,
        checkpointCallback: ((KellvynMultiBlockTrainingResult) -> Unit)? = null,
        epochProgressCallback: ((completedEpochs: Int, totalEpochs: Int, trainingSteps: Long, samplingProbability: Float) -> Unit)? = null
    ): KellvynMultiBlockTrainingResult {
        cancellationCheck()
        require(createdAtMillis > 0L)
        require(examples.size in 3..MAX_EXAMPLES)
        require(examples.map { it.id }.distinct().size == examples.size)

        var totalBytes = 0L
        val contentHashes = mutableSetOf<String>()
        val promptPartitions = mutableMapOf<String, KellvynTrainingSplit>()
        for (example in examples) {
            cancellationCheck()
            val sampleBytes = example.prompt.toByteArray(Charsets.UTF_8).size.toLong() +
                example.completion.toByteArray(Charsets.UTF_8).size.toLong()
            require(sampleBytes in 2..MAX_EXAMPLE_BYTES.toLong()) {
                "O exemplo KN-004 excede o limite individual de bytes."
            }
            require(
                !KellvynTrainingInputGuard.containsSensitiveMaterial(example.id) &&
                    !KellvynTrainingInputGuard.containsSensitiveMaterial(example.prompt) &&
                    !KellvynTrainingInputGuard.containsSensitiveMaterial(example.completion) &&
                    !KellvynTrainingInputGuard.containsSensitiveMaterial(example.provenance.licenseId) &&
                    !KellvynTrainingInputGuard.containsSensitiveMaterial(example.provenance.sourceReference) &&
                    !KellvynTrainingInputGuard.containsSensitiveMaterial(example.provenance.rightsEvidence)
            ) {
                "O exemplo KN-004 contém credenciais ou dados pessoais identificáveis; foi recusado."
            }
            totalBytes += sampleBytes
            require(totalBytes <= MAX_TOTAL_BYTES) {
                "O corpus experimental KN-004 excede o limite de bytes."
            }
            val promptHash = sha256(example.prompt)
            val previousSplit = promptPartitions.putIfAbsent(promptHash, example.split)
            require(previousSplit == null || previousSplit == example.split) {
                "O mesmo prompt KN-004 apareceu em partições diferentes: ${example.id}."
            }
            require(contentHashes.add(sha256(example.prompt + "\u0000" + example.completion))) {
                "Exemplo KN-004 duplicado: ${example.id}."
            }
        }

        val train = examples.filter { it.split == KellvynTrainingSplit.TRAIN }
        val validation = examples.filter { it.split == KellvynTrainingSplit.VALIDATION }
        val test = examples.filter { it.split == KellvynTrainingSplit.TEST }
        require(train.isNotEmpty() && validation.isNotEmpty() && test.isNotEmpty()) {
            "As três partições TRAIN, VALIDATION e TEST são obrigatórias."
        }
        val entries = manifestEntries(examples)
        if (resumeFrom != null) {
            require(canResume(resumeFrom, examples, config)) {
                "O checkpoint KN-004 não pode ser retomado: corpus, tokenizer ou arquitetura divergente."
            }
        }
        val tokenizer = resumeFrom?.tokenizer ?: KellvynBpeTokenizer.train(
            corpus = train.flatMap { listOf(it.prompt, it.completion) },
            maxMerges = config.maxMerges,
            cancellationCheck = cancellationCheck
        )

        data class EncodedExample(val prompt: IntArray, val completion: IntArray)

        fun encode(partition: List<KellvynInstructionTrainingExample>): List<EncodedExample> =
            partition.map { example ->
                cancellationCheck()
                val prompt = tokenizer.encode(example.prompt)
                val completionText = tokenizer.encode(example.completion)
                val eos = requireNotNull(tokenizer.endOfSequenceTokenId)
                val completion = completionText + intArrayOf(eos)
                require(prompt.isNotEmpty() && completionText.isNotEmpty())
                require(prompt.size.toLong() + completion.size.toLong() <= MAX_TOKENIZED_EXAMPLE)
                EncodedExample(prompt, completion)
            }

        val trainEncoded = encode(train)
        val validationEncoded = encode(validation)
        val testEncoded = encode(test)
        val modelConfig = KellvynMultiBlockTransformer.Config(
            vocabularySize = tokenizer.vocabularySize,
            contextLength = config.contextLength,
            embeddingSize = config.embeddingSize,
            headCount = config.headCount,
            feedForwardSize = config.feedForwardSize,
            depth = config.depth,
            seed = config.seed
        )
        val estimatedWorkingSetBytes = modelConfig.estimatedTrainingWorkingSetBytes()
        require(estimatedWorkingSetBytes <= config.maxTrainingWorkingSetBytes) {
            "Treinamento KN-004 recusado antes da alocação: estimativa de " +
                estimatedWorkingSetBytes + " bytes excede o orçamento de " +
                config.maxTrainingWorkingSetBytes + " bytes."
        }
        if (resumeFrom != null) {
            require(resumeFrom.model.config == modelConfig && resumeFrom.model.hasTrainingState())
        }
        val model = resumeFrom?.model ?: KellvynMultiBlockTransformer.create(modelConfig)

        fun meanCompletionLoss(partition: List<EncodedExample>): Double {
            var weightedLoss = 0.0
            var tokenCount = 0L
            for (example in partition) {
                cancellationCheck()
                weightedLoss += model.evaluateCompletionLoss(
                    example.prompt, example.completion
                ) * example.completion.size.toDouble()
                tokenCount += example.completion.size.toLong()
            }
            require(tokenCount > 0L)
            return weightedLoss / tokenCount.toDouble()
        }

        fun fitsOneSequence(example: EncodedExample): Boolean =
            example.prompt.size.toLong() + example.completion.size.toLong() - 1L <=
                config.contextLength.toLong()

        val startingTrainingSteps = model.trainingSteps
        // An incomplete candidate resumes within its original curriculum. A completed
        // checkpoint starts a new fine-tuning cycle only on an explicit new training run.
        val startEpoch = if (resumeFrom != null && !resumeFrom.manifest.testEvaluationComplete) {
            resumeFrom.manifest.completedEpochs
        } else {
            0
        }
        require(startEpoch in 0..config.epochsPerExample)
        val initialValidationLoss = if (resumeFrom != null && startEpoch > 0) {
            resumeFrom.manifest.initialValidationLoss
        } else {
            meanCompletionLoss(validationEncoded)
        }
        val initialHeldOutTestLoss = if (resumeFrom != null && startEpoch > 0) {
            resumeFrom.manifest.heldOutTestLoss
        } else {
            meanCompletionLoss(testEncoded)
        }

        val shuffleRandom = Random(config.shuffleSeed)
        val epochOrders = List(config.epochsPerExample) {
            trainEncoded.indices.toMutableList().also { Collections.shuffle(it, shuffleRandom) }
        }
        fun updatesInEpoch(order: List<Int>): Long =
            order.chunked(config.batchSize).sumOf { indices ->
                val batch = indices.map(trainEncoded::get)
                if (batch.all(::fitsOneSequence)) {
                    1L
                } else {
                    batch.sumOf { example ->
                        if (fitsOneSequence(example)) 1L else example.completion.size.toLong()
                    }
                }
            }
        val updatesPerEpoch = updatesInEpoch(epochOrders.first())
        require(updatesPerEpoch > 0L)
        val optimizerUpdates = updatesPerEpoch * config.epochsPerExample.toLong()
        val remainingUpdates = updatesPerEpoch * (config.epochsPerExample - startEpoch).toLong()
        require(startingTrainingSteps + remainingUpdates <= config.maxTotalTrainingSteps) {
            "O treinamento KN-004 excederia o orçamento total de passos, incluindo a retomada."
        }
        require(trainEncoded.all {
            it.completion.size.toLong() * config.epochsPerExample.toLong() <= MAX_STEPS_PER_EXAMPLE
        }) {
            "Uma completion excederia o limite de passos por exemplo KN-004."
        }
        var optimizerStep = updatesPerEpoch * startEpoch.toLong()

        fun buildProgressManifest(
            validationLoss: Double,
            testLoss: Double,
            completedEpochs: Int,
            testEvaluationComplete: Boolean
        ) = KellvynMultiBlockTrainingManifest(
            createdAtMillis = createdAtMillis,
            entries = entries,
            maxMerges = tokenizer.mergeCount,
            contextLength = config.contextLength,
            embeddingSize = config.embeddingSize,
            headCount = config.headCount,
            feedForwardSize = config.feedForwardSize,
            depth = config.depth,
            seed = config.seed,
            epochsPerExample = config.epochsPerExample,
            learningRate = config.learningRate,
            weightDecay = config.weightDecay,
            initialValidationLoss = initialValidationLoss,
            finalValidationLoss = validationLoss,
            heldOutTestLoss = testLoss,
            totalTrainingSteps = model.trainingSteps,
            vocabularySize = tokenizer.vocabularySize,
            batchSize = config.batchSize,
            shuffleSeed = config.shuffleSeed,
            learningRateSchedule = config.learningRateSchedule,
            scheduledSamplingStartEpochFraction = config.scheduledSamplingStartEpochFraction,
            scheduledSamplingMaxProbability = config.scheduledSamplingMaxProbability,
            completedEpochs = completedEpochs,
            testEvaluationComplete = testEvaluationComplete
        )

        val checkpointInterval = maxOf(1, (config.epochsPerExample + 3) / 4)
        for (epochIndex in startEpoch until config.epochsPerExample) {
            val order = epochOrders[epochIndex]
            cancellationCheck()
            val scheduledSamplingProbability = scheduledSamplingProbability(config, epochIndex)
            for ((batchIndex, indices) in order.chunked(config.batchSize).withIndex()) {
                cancellationCheck()
                val batch = indices.map(trainEncoded::get)
                val samplingSeed = config.seed xor config.shuffleSeed xor
                    (epochIndex.toLong() * 1_000_003L) xor
                    (batchIndex.toLong() * 97_409L) xor optimizerStep
                if (batch.all(::fitsOneSequence)) {
                    val learningRate = scheduledLearningRate(
                        config, optimizerStep, optimizerUpdates
                    )
                    model.trainCompletionSequenceBatch(
                        examples = batch.map { it.prompt to it.completion },
                        learningRate = learningRate,
                        weightDecay = config.weightDecay,
                        scheduledSamplingProbability = scheduledSamplingProbability,
                        samplingSeed = samplingSeed,
                        endOfSequenceTokenId = requireNotNull(tokenizer.endOfSequenceTokenId),
                        cancellationCheck = cancellationCheck
                    )
                    optimizerStep += 1L
                } else {
                    // Preserve every long completion via the bounded rolling-context path.
                    // Samples that fit remain single-update teacher-forced examples.
                    for ((exampleIndex, example) in batch.withIndex()) {
                        cancellationCheck()
                        val learningRate = scheduledLearningRate(
                            config, optimizerStep, optimizerUpdates
                        )
                        val stepsBefore = model.trainingSteps
                        model.trainCompletionSequenceEpoch(
                            promptTokenIds = example.prompt,
                            completionTokenIds = example.completion,
                            learningRate = learningRate,
                            weightDecay = config.weightDecay,
                            scheduledSamplingProbability = scheduledSamplingProbability,
                            samplingSeed = samplingSeed + exampleIndex.toLong(),
                            endOfSequenceTokenId = requireNotNull(tokenizer.endOfSequenceTokenId),
                            cancellationCheck = cancellationCheck
                        )
                        optimizerStep += model.trainingSteps - stepsBefore
                    }
                }
            }
            if (checkpointCallback != null &&
                (epochIndex + 1) % checkpointInterval == 0
            ) {
                cancellationCheck()
                val checkpointValidationLoss = meanCompletionLoss(validationEncoded)
                checkpointCallback(
                    KellvynMultiBlockTrainingResult(
                        tokenizer = tokenizer,
                        model = model.deepCopyForTrainingCheckpoint(),
                        manifest = buildProgressManifest(
                            validationLoss = checkpointValidationLoss,
                            testLoss = initialHeldOutTestLoss,
                            completedEpochs = epochIndex + 1,
                            testEvaluationComplete = false
                        )
                    )
                )
            }

            cancellationCheck()
            epochProgressCallback?.invoke(
                epochIndex + 1,
                config.epochsPerExample,
                model.trainingSteps,
                scheduledSamplingProbability
            )
        }
        check(optimizerStep == optimizerUpdates) {
            "Contagem de updates KN-004 divergiu: esperado=$optimizerUpdates, real=$optimizerStep."
        }
        check(model.trainingSteps == startingTrainingSteps + remainingUpdates) {
            "Estado AdamW KN-004 divergente após treino/retomada: início=$startingTrainingSteps, updates=$remainingUpdates, final=${model.trainingSteps}."
        }
        cancellationCheck()
        val finalValidationLoss = meanCompletionLoss(validationEncoded)
        val heldOutTestLoss = meanCompletionLoss(testEncoded)
        cancellationCheck()

        val manifest = buildProgressManifest(
            validationLoss = finalValidationLoss,
            testLoss = heldOutTestLoss,
            completedEpochs = config.epochsPerExample,
            testEvaluationComplete = true
        )
        return KellvynMultiBlockTrainingResult(tokenizer, model, manifest)
    }

    internal fun scheduledSamplingProbability(
        config: KellvynMultiBlockTrainingConfig,
        epochIndex: Int
    ): Float {
        require(epochIndex in 0 until config.epochsPerExample)
        if (config.scheduledSamplingMaxProbability <= 0.0f) return 0.0f
        val epochProgress = if (config.epochsPerExample == 1) {
            1.0
        } else {
            epochIndex.toDouble() / (config.epochsPerExample - 1).toDouble()
        }
        val start = config.scheduledSamplingStartEpochFraction.toDouble()
        if (epochProgress <= start) return 0.0f
        val ramp = ((epochProgress - start) / (1.0 - start)).coerceIn(0.0, 1.0)
        return (config.scheduledSamplingMaxProbability.toDouble() * ramp).toFloat()
    }

    internal fun scheduledLearningRate(
        config: KellvynMultiBlockTrainingConfig,
        step: Long,
        totalSteps: Long
    ): Float {
        require(totalSteps > 0L && step in 0 until totalSteps)
        if (config.learningRateSchedule == "CONSTANT") return config.learningRate
        val warmupSteps = max(1L, ceil(totalSteps.toDouble() * 0.05).toLong())
        if (step < warmupSteps) {
            return config.learningRate * ((step + 1L).toFloat() / warmupSteps.toFloat())
        }
        // There are (totalSteps - warmupSteps) decay updates, hence one fewer
        // interval between the first full-rate point and the final floor point.
        val decayIntervals = max(1L, totalSteps - warmupSteps - 1L)
        val progress = ((step - warmupSteps).toDouble() / decayIntervals.toDouble())
            .coerceIn(0.0, 1.0)
        val cosineFactor = 0.1 + 0.9 * 0.5 * (1.0 + cos(PI * progress))
        return (config.learningRate.toDouble() * cosineFactor).toFloat()
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
