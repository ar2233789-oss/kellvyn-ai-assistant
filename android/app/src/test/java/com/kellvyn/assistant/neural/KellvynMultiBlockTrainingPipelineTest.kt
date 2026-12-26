package com.kellvyn.assistant.neural

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.File
import java.io.FileInputStream

class KellvynMultiBlockTrainingPipelineTest {
    @Test
    fun scheduledSamplingRampsOnlyAfterTeacherForcingWarmup() {
        val config = KellvynMultiBlockTrainingConfig(
            epochsPerExample = 40,
            scheduledSamplingStartEpochFraction = 0.25f,
            scheduledSamplingMaxProbability = 0.15f
        )
        val start = KellvynMultiBlockTrainingPipeline.scheduledSamplingProbability(config, 0)
        val beforeRamp = KellvynMultiBlockTrainingPipeline.scheduledSamplingProbability(config, 9)
        val rampStart = KellvynMultiBlockTrainingPipeline.scheduledSamplingProbability(config, 10)
        val midpoint = KellvynMultiBlockTrainingPipeline.scheduledSamplingProbability(config, 20)
        val final = KellvynMultiBlockTrainingPipeline.scheduledSamplingProbability(config, 39)

        assertEquals(0.0f, start, 0.0f)
        assertEquals(0.0f, beforeRamp, 0.0f)
        assertTrue(rampStart > 0.0f)
        assertTrue(midpoint > rampStart)
        assertEquals(0.15f, final, 0.000001f)
    }

    @Test
    fun longCompletionStillUsesOneMiniBatchUpdatePerEpoch() {
        val examples = listOf(
            instruction(
                "train-long",
                "Oi?",
                "Esta completion é deliberadamente maior que a janela de contexto.",
                KellvynTrainingSplit.TRAIN
            ),
            instruction(
                "validation-long",
                "Bom?",
                "Sim.",
                KellvynTrainingSplit.VALIDATION
            ),
            instruction(
                "test-long",
                "Fim?",
                "Pronto.",
                KellvynTrainingSplit.TEST
            )
        )
        val config = KellvynMultiBlockTrainingConfig(
            contextLength = 8,
            embeddingSize = 8,
            headCount = 2,
            feedForwardSize = 12,
            depth = 2,
            maxMerges = 0,
            epochsPerExample = 3,
            batchSize = 1,
            learningRate = 0.003f,
            weightDecay = 0.0f,
            maxTotalTrainingSteps = 10_000L,
            scheduledSamplingStartEpochFraction = 0.0f,
            scheduledSamplingMaxProbability = 0.15f
        )

        val result = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = 1_800_000_950_009L
        )

        assertEquals(3L, result.model.trainingSteps)
        assertEquals(3L, result.manifest.totalTrainingSteps)
        assertTrue(result.manifest.testEvaluationComplete)
    }

    @Test
    fun trainingPipelineEmitsOneProgressEventPerCompletedEpoch() {
        val config = KellvynMultiBlockTrainingConfig(
            contextLength = 128,
            embeddingSize = 8,
            headCount = 2,
            feedForwardSize = 12,
            depth = 2,
            maxMerges = 8,
            epochsPerExample = 3,
            batchSize = 1,
            maxTotalTrainingSteps = 10_000L,
            learningRate = 0.003f,
            weightDecay = 0.0f,
            scheduledSamplingStartEpochFraction = 0.0f,
            scheduledSamplingMaxProbability = 0.15f
        )
        val progress = mutableListOf<Triple<Int, Long, Float>>()

        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = sampleExamples(),
            config = config,
            createdAtMillis = 1_800_000_950_001L,
            epochProgressCallback = { completed, total, updates, sampling ->
                assertEquals(3, total)
                progress += Triple(completed, updates, sampling)
            }
        )

        assertEquals(listOf(1, 2, 3), progress.map { it.first })
        assertTrue(progress.all { it.second > 0L })
        assertTrue(progress.zipWithNext().all { (previous, next) ->
            next.second >= previous.second
        })
        assertEquals(0.0f, progress.first().third, 0.000001f)
        assertEquals(0.15f, progress.last().third, 0.000001f)
        assertEquals(3, trained.manifest.completedEpochs)
    }

    @Test(expected = IllegalArgumentException::class)
    fun scheduledSamplingConfigurationRejectsUnsafeReplacementProbability() {
        KellvynMultiBlockTrainingConfig(scheduledSamplingMaxProbability = 0.75f)
    }

    @Test
    fun warmupCosineScheduleHasLinearWarmupAndTenPercentFloor() {
        val config = KellvynMultiBlockTrainingConfig(
            learningRate = 0.003f,
            learningRateSchedule = "WARMUP_COSINE"
        )

        assertEquals(0.0006f, KellvynMultiBlockTrainingPipeline.scheduledLearningRate(config, 0L, 100L), 1.0e-7f)
        assertEquals(0.003f, KellvynMultiBlockTrainingPipeline.scheduledLearningRate(config, 4L, 100L), 1.0e-7f)
        assertEquals(0.0003f, KellvynMultiBlockTrainingPipeline.scheduledLearningRate(config, 99L, 100L), 1.0e-7f)
    }

    @Test
    fun generatedSeedCorpusTrainsAndPassesBothKn004GatesInKotlin() {
        val corpusPath = System.getenv("KN004_CORPUS_PATH")
        assumeTrue("O corpus integral é gerado somente no workflow de validação.", !corpusPath.isNullOrBlank())
        val corpus = File(requireNotNull(corpusPath))
        assumeTrue("Corpus gerado não encontrado: $corpus", corpus.isFile)

        val profile = System.getenv("KN004_TRAINING_PROFILE")
            ?.trim()
            ?.lowercase()
            .orEmpty()
            .ifBlank { "baseline" }
        val baseConfig = KellvynMultiBlockTrainingConfig()
        val config = when (profile) {
            "longer" -> baseConfig.copy(epochsPerExample = 60)
            "deeper" -> baseConfig.copy(depth = 6)
            "wider" -> baseConfig.copy(embeddingSize = 96, feedForwardSize = 192)
            "baseline" -> baseConfig
            else -> error("Perfil Kotlin KN-004 desconhecido: $profile")
        }
        val selection = FileInputStream(corpus).use { input ->
            KellvynJsonlCorpusReader.read(input, config = config)
        }
        assertEquals(2_400L, selection.report.validRecords)
        assertTrue(
            "A amostra precisa cobrir as 48 intenções e manter ao menos 400 casos TEST: " +
                "selecionados=${selection.examples.size}, " +
                "train=${selection.report.selectedTrain}, " +
                "valid=${selection.report.selectedValidation}, " +
                "test=${selection.report.selectedTest}, " +
                "budget=${selection.report.trainingTargetTokenUpperBound}/" +
                "${(config.maxTotalTrainingSteps / config.epochsPerExample) * config.batchSize}, " +
                "reasons=${selection.report.reasons}",
            selection.examples.size == 2_400
        )
        assertTrue(selection.report.selectedTrain >= 1_000)
        assertTrue(
            "O orçamento de atualizações em mini-lote foi excedido.",
            selection.report.trainingTargetTokenUpperBound <=
                (config.maxTotalTrainingSteps / config.epochsPerExample) * config.batchSize
        )
        assertEquals(240, selection.report.selectedValidation)
        assertTrue(selection.report.selectedTest in 400..480)
        fun intentOf(id: String): String {
            val parts = id.split('_')
            return parts.subList(1, parts.size - 3).joinToString("_")
        }
        val intents = selection.examples.map { intentOf(it.id) }.toSet()
        assertEquals(48, intents.size)
        intents.forEach { intent ->
            assertTrue(selection.examples.any {
                intentOf(it.id) == intent && it.split == KellvynTrainingSplit.TRAIN
            })
            assertEquals(5, selection.examples.count {
                intentOf(it.id) == intent && it.split == KellvynTrainingSplit.VALIDATION
            })
            assertTrue(selection.examples.count {
                intentOf(it.id) == intent && it.split == KellvynTrainingSplit.TEST
            } >= 6)
        }
        assertTrue(
            "A auditoria do corpus integral recusou o treino: ${selection.report.reasons}",
            selection.report.readyForTraining
        )

        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = selection.examples,
            config = config,
            createdAtMillis = 1_800_000_900_001L
        )
        val numeric = KellvynMultiBlockTrainingQualityGate.evaluate(trained.manifest)
        assertTrue(
            "Gate numérico KN-004 falhou: ${numeric.reasons}; " +
                "val inicial=${trained.manifest.initialValidationLoss}; " +
                "val final=${trained.manifest.finalValidationLoss}; " +
                "teste=${trained.manifest.heldOutTestLoss}; passos=${trained.model.trainingSteps}",
            numeric.eligibleForProtocolBenchmark
        )

        val trainExamples = selection.examples.filter { it.split == KellvynTrainingSplit.TRAIN }
        val validationExamples = selection.examples.filter {
            it.split == KellvynTrainingSplit.VALIDATION
        }
        val testExamples = selection.examples.filter { it.split == KellvynTrainingSplit.TEST }

        // Train the closed-set head from TRAIN, fix its abstention threshold from VALIDATION,
        // and only then measure it against the untouched TEST examples.
        val intentHead = KellvynCharacterIntentHead.train(trainExamples)
        val intentCalibration = intentHead.calibrate(validationExamples)
        val intentHeadTest = testExamples.map { example ->
            val question = example.prompt
                .removePrefix("Pergunta: ")
                .removeSuffix(" Resposta:")
            val prediction = intentHead.predict(question)
            prediction to (
                normalizeBenchmarkText(prediction.answer) ==
                    normalizeBenchmarkText(example.completion)
            )
        }
        val intentAccepted = intentHeadTest.filter {
            it.first.margin >= intentCalibration.minimumMargin
        }
        val intentAcceptedAccuracy = if (intentAccepted.isEmpty()) 0.0 else
            intentAccepted.count { it.second }.toDouble() / intentAccepted.size.toDouble()
        val intentHeadExact = intentHeadTest.count { it.second }.toDouble() /
            testExamples.size.toDouble()
        val intentCoverage = intentAccepted.size.toDouble() / testExamples.size.toDouble()

        // Diagnostic pass: distinguish KV-cache drift from exposure-bias / decoder failure.
        // Every comparison uses the same TEST prompt and its own held-out reference completion.
        fun argmax(probabilities: FloatArray): Int {
            var best = 0
            for (index in 1 until probabilities.size) {
                if (probabilities[index] > probabilities[best]) best = index
            }
            return best
        }
        val eosTokenId = requireNotNull(trained.tokenizer.endOfSequenceTokenId)
        var targetTokenCount = 0
        var teacherForcedTop1 = 0
        var teacherForcedFirstTokenTop1 = 0
        var kvReferenceMismatches = 0
        var maximumKvProbabilityDelta = 0.0
        var greedyTop1 = 0
        var greedyObservedTokenCount = 0
        val firstDivergencePositions = mutableListOf<Int>()
        // This legacy seed benchmark must use the exact prefix it was trained on.
        // The KELLVYN/1 runtime prompt is evaluated separately by the joint-corpus gate.
        fun greedyCompletion(
            example: KellvynInstructionTrainingExample
        ): String {
            val prompt = trained.tokenizer.encode(example.prompt)
            require(prompt.size <= trained.model.config.contextLength) {
                "Prompt de diagnóstico excede o contexto: ${example.id}"
            }
            val targetLength = trained.tokenizer.encode(example.completion).size
            val maximumTokens = (targetLength + 32).coerceIn(32, 1_024)
            val session = trained.model.newGenerationSession(prompt)
            val generated = ArrayList<Int>(maximumTokens)
            for (step in 0 until maximumTokens) {
                val predicted = argmax(session.nextTokenProbabilities())
                if (predicted == eosTokenId) break
                generated += predicted
                session.appendToken(predicted)
            }
            return trained.tokenizer.decode(generated.toIntArray()).trim()
        }
        for (example in testExamples) {
            val promptTokens = trained.tokenizer.encode(example.prompt)
            val targetTokens = trained.tokenizer.encode(example.completion) + intArrayOf(eosTokenId)

            // Sample positions across the response to keep the full-window reference cheap.
            // Every sample uses the same gold prefix in both the cached and reference paths.
            val diagnosticPositions = setOf(0, 1, 2, 4, 8, 16, 32)
            val goldPrefixSession = trained.model.newGenerationSession(promptTokens)
            for (targetIndex in targetTokens.indices) {
                if (targetIndex in diagnosticPositions) {
                    val absoluteStart = (
                        promptTokens.size + targetIndex - trained.model.config.contextLength
                    ).coerceAtLeast(0)
                    val contextSize = promptTokens.size + targetIndex - absoluteStart
                    val referenceContext = IntArray(contextSize) { offset ->
                        val absoluteIndex = absoluteStart + offset
                        if (absoluteIndex < promptTokens.size) {
                            promptTokens[absoluteIndex]
                        } else {
                            targetTokens[absoluteIndex - promptTokens.size]
                        }
                    }
                    val referenceProbabilities = trained.model.evaluateNextTokenProbabilities(
                        referenceContext,
                        absoluteStart
                    )
                    val cachedProbabilities = goldPrefixSession.nextTokenProbabilities()
                    val referenceToken = argmax(referenceProbabilities)
                    val cachedToken = argmax(cachedProbabilities)
                    if (referenceToken != cachedToken) kvReferenceMismatches++
                    for (tokenIndex in referenceProbabilities.indices) {
                        maximumKvProbabilityDelta = maxOf(
                            maximumKvProbabilityDelta,
                            kotlin.math.abs(
                                referenceProbabilities[tokenIndex].toDouble() -
                                    cachedProbabilities[tokenIndex].toDouble()
                            )
                        )
                    }
                    if (referenceToken == targetTokens[targetIndex]) {
                        teacherForcedTop1++
                    }
                    if (targetIndex == 0 && referenceToken == targetTokens[targetIndex]) {
                        teacherForcedFirstTokenTop1++
                    }
                    targetTokenCount++
                }
                goldPrefixSession.appendToken(targetTokens[targetIndex])
            }

            // Free-running greedy rollout: once a token is wrong, following context diverges.
            val greedySession = trained.model.newGenerationSession(promptTokens)
            var firstMismatch: Int? = null
            for (targetIndex in targetTokens.indices) {
                val predicted = greedySession.predictNext()
                greedyObservedTokenCount++
                if (predicted == targetTokens[targetIndex]) {
                    greedyTop1++
                } else if (firstMismatch == null) {
                    firstMismatch = targetIndex
                }
                if (predicted == eosTokenId) break
                greedySession.appendToken(predicted)
            }
            firstDivergencePositions += firstMismatch ?: targetTokens.size
        }
        println(
            "KN004_AUTOREGRESSIVE_DIAGNOSTICS " +
                "testExamples=${testExamples.size}; targetTokens=$targetTokenCount; " +
                "teacherForcedFirstTokenAccuracy=${teacherForcedFirstTokenTop1.toDouble() / testExamples.size}; " +
                "teacherForcedSampledTokenTop1Accuracy=${teacherForcedTop1.toDouble() / targetTokenCount}; " +
                "diagnosticTargetPositions=0,1,2,4,8,16,32; " +
                "greedyObservedTokenTop1Accuracy=${greedyTop1.toDouble() / maxOf(1, greedyObservedTokenCount)}; " +
                "kvReferenceMismatches=$kvReferenceMismatches; " +
                "kvMaxProbabilityDelta=$maximumKvProbabilityDelta; " +
                "firstDivergencePositions=${firstDivergencePositions.sorted().joinToString(",")}; " +
                "intentHeadExact=$intentHeadExact; " +
                "intentHeadValidationMargin=${intentCalibration.minimumMargin}; " +
                "intentHeadValidationCoverage=${intentCalibration.validationCoverage}; " +
                "intentHeadValidationAcceptedAccuracy=${intentCalibration.validationAcceptedAccuracy}; " +
                "intentHeadTestCoverage=$intentCoverage; " +
                "intentHeadTestAcceptedAccuracy=$intentAcceptedAccuracy; " +
                "intentHeadFingerprint=${intentHead.fingerprint}"
        )

        val behavioralMismatches = mutableListOf<String>()
        val behavioral = KellvynNeuralBehaviorBenchmark.evaluate(
            modelFingerprint = trained.model.parameterFingerprint(),
            examples = testExamples
        ) { example ->
            val generated = greedyCompletion(example)
            if (normalizeBenchmarkText(generated) != normalizeBenchmarkText(example.completion)) {
                behavioralMismatches +=
                    "${example.id}: expected='${example.completion.trim()}' actual='${generated.take(300)}'"
            }
            generated
        }
        println(
            "KN004_FULL_CORPUS_MISMATCHES " +
                (behavioralMismatches.ifEmpty { listOf("none") }.joinToString(" || "))
        )
        println(
            "KN004_FULL_CORPUS_METRICS " +
                "profile=$profile; " +
                "records=${selection.report.validRecords}; " +
                "train=${selection.report.selectedTrain}; " +
                "validation=${selection.report.selectedValidation}; " +
                "test=${selection.report.selectedTest}; " +
                "steps=${trained.model.trainingSteps}; " +
                "initialValidationLoss=${trained.manifest.initialValidationLoss}; " +
                "finalValidationLoss=${trained.manifest.finalValidationLoss}; " +
                "heldOutTestLoss=${trained.manifest.heldOutTestLoss}; " +
                "relativeValidationImprovement=${numeric.relativeValidationImprovement}; " +
                "generalizationGap=${numeric.generalizationGap}; " +
                "exactMatchRate=${behavioral.exactMatchRate}; " +
                "meanTokenF1=${behavioral.meanTokenF1}; " +
                "fingerprint=${behavioral.modelFingerprint}"
        )
        assertTrue(
            "Gate comportamental KN-004 falhou: ${behavioral.reasons}; " +
                "exact=${behavioral.exactMatchRate}; F1=${behavioral.meanTokenF1}; " +
                "amostras=${behavioral.sampleCount}",
            behavioral.eligibleForIntegrationReview
        )
    }

    @Test
    fun trainsKn004OnlyWithTrainSplitAndRecordsDepthAndHeldOutMetrics() {
        val examples = sampleExamples()
        val config = KellvynMultiBlockTrainingConfig(
            contextLength = 48,
            embeddingSize = 8,
            headCount = 2,
            feedForwardSize = 12,
            depth = 2,
            seed = 8501L,
            maxMerges = 8,
            epochsPerExample = 2,
            learningRate = 0.004f,
            weightDecay = 0.0f,
            maxTotalTrainingSteps = 10_000L
        )

        val result = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = 1_800_000_850_001L
        )

        val trainCount = examples.count { it.split == KellvynTrainingSplit.TRAIN }
        val expectedSteps =
            ((trainCount + config.batchSize - 1) / config.batchSize).toLong() *
                config.epochsPerExample.toLong()

        assertEquals(2, result.model.config.depth)
        assertEquals(config.depth, result.manifest.depth)
        assertEquals(config.contextLength, result.manifest.contextLength)
        assertEquals(config.embeddingSize, result.manifest.embeddingSize)
        assertEquals(config.headCount, result.manifest.headCount)
        assertEquals(config.feedForwardSize, result.manifest.feedForwardSize)
        assertEquals(result.tokenizer.vocabularySize, result.manifest.vocabularySize)
        assertEquals(config.batchSize, result.manifest.batchSize)
        assertEquals(config.shuffleSeed, result.manifest.shuffleSeed)
        assertEquals(config.learningRateSchedule, result.manifest.learningRateSchedule)
        assertEquals(expectedSteps, result.model.trainingSteps)
        assertEquals(expectedSteps, result.manifest.totalTrainingSteps)
        assertNotNull(result.tokenizer.endOfSequenceTokenId)
        assertEquals(3, result.manifest.entries.size)
        assertTrue(result.manifest.entries.any { it.split == KellvynTrainingSplit.TRAIN })
        assertTrue(result.manifest.entries.any { it.split == KellvynTrainingSplit.VALIDATION })
        assertTrue(result.manifest.entries.any { it.split == KellvynTrainingSplit.TEST })
        assertEquals(config.scheduledSamplingStartEpochFraction, result.manifest.scheduledSamplingStartEpochFraction)
        assertEquals(config.scheduledSamplingMaxProbability, result.manifest.scheduledSamplingMaxProbability)
        assertTrue(result.manifest.initialValidationLoss.isFinite())
        assertTrue(result.manifest.finalValidationLoss.isFinite())
        assertTrue(result.manifest.heldOutTestLoss.isFinite())
        assertFalse(KellvynMultiBlockTrainingQualityGate.evaluate(result.manifest).eligibleForProtocolBenchmark)
    }

    @Test
    fun interruptedTrainingResumesAtNextEpochWithIdenticalSchedulesAndWeights() {
        val examples = sampleExamples()
        val config = KellvynMultiBlockTrainingConfig(
            contextLength = 48,
            embeddingSize = 8,
            headCount = 2,
            feedForwardSize = 12,
            depth = 2,
            seed = 8520L,
            maxMerges = 8,
            epochsPerExample = 4,
            batchSize = 1,
            learningRate = 0.004f,
            weightDecay = 0.0f,
            maxTotalTrainingSteps = 10_000L
        )
        val uninterrupted = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = 1_800_000_852_000L
        )
        val snapshots = mutableListOf<KellvynMultiBlockTrainingResult>()
        KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = 1_800_000_852_001L,
            checkpointCallback = { snapshots += it }
        )
        assertEquals(4, snapshots.size)
        val interrupted = snapshots.first()
        assertEquals(1, interrupted.manifest.completedEpochs)
        assertTrue(!interrupted.manifest.testEvaluationComplete)
        val restored = KellvynMultiBlockCheckpointBundle.readCheckpoint(
            ByteArrayInputStream(ByteArrayOutputStream().also { output ->
                KellvynMultiBlockCheckpointBundle.writeCheckpoint(interrupted, output)
            }.toByteArray())
        )
        val resumed = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = 1_800_000_852_002L,
            resumeFrom = restored
        )
        assertEquals(4, resumed.manifest.completedEpochs)
        assertTrue(resumed.manifest.testEvaluationComplete)
        assertEquals(uninterrupted.model.parameterFingerprint(), resumed.model.parameterFingerprint())
        assertEquals(uninterrupted.model.trainingSteps, resumed.model.trainingSteps)
    }

    @Test
    fun exactCorpusTrainingResumesFromCheckpointWithAdamWMoments() {
        val examples = sampleExamples()
        val config = KellvynMultiBlockTrainingConfig(
            contextLength = 48,
            embeddingSize = 8,
            headCount = 2,
            feedForwardSize = 12,
            depth = 2,
            seed = 8509L,
            maxMerges = 8,
            epochsPerExample = 2,
            learningRate = 0.004f,
            weightDecay = 0.0f,
            maxTotalTrainingSteps = 10_000L
        )
        val first = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = 1_800_000_850_009L
        )
        val firstSteps = first.model.trainingSteps
        val firstFingerprint = first.model.parameterFingerprint()
        val checkpointBytes = ByteArrayOutputStream().also { output ->
            KellvynMultiBlockCheckpointBundle.writeCheckpoint(first, output)
        }.toByteArray()
        val restored = KellvynMultiBlockCheckpointBundle.readCheckpoint(
            ByteArrayInputStream(checkpointBytes)
        )

        assertTrue(restored.model.hasTrainingState())
        assertTrue(KellvynMultiBlockTrainingPipeline.canResume(restored, examples, config))

        val resumed = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = 1_800_000_850_010L,
            resumeFrom = restored
        )
        assertEquals(firstSteps * 2L, resumed.model.trainingSteps)
        assertEquals(resumed.model.trainingSteps, resumed.manifest.totalTrainingSteps)
        assertNotEquals(firstFingerprint, resumed.model.parameterFingerprint())
        assertTrue(resumed.model.hasTrainingState())
        assertEquals(first.manifest.entries, resumed.manifest.entries)

        val changed = examples.toMutableList()
        changed[0] = changed[0].copy(completion = "Resposta nova incompatível.")
        assertTrue(!KellvynMultiBlockTrainingPipeline.canResume(restored, changed, config))
    }

    @Test
    fun trainingPipelineEmitsPeriodicFullStateCheckpoints() {
        val checkpoints = mutableListOf<KellvynMultiBlockTrainingResult>()
        val examples = sampleExamples()
        val config = KellvynMultiBlockTrainingConfig(
            contextLength = 48,
            embeddingSize = 8,
            headCount = 2,
            feedForwardSize = 12,
            depth = 2,
            seed = 8510L,
            maxMerges = 8,
            epochsPerExample = 2,
            batchSize = 1,
            learningRate = 0.004f,
            weightDecay = 0.0f,
            maxTotalTrainingSteps = 10_000L
        )

        val result = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = 1_800_000_851_000L,
            checkpointCallback = { checkpoints += it }
        )

        assertEquals(2, checkpoints.size)
        assertTrue(checkpoints.first().model.trainingSteps > 0L)
        assertEquals(1, checkpoints.first().manifest.completedEpochs)
        assertTrue(checkpoints.all { !it.manifest.testEvaluationComplete })
        assertEquals(2, checkpoints.last().manifest.completedEpochs)
        assertTrue(checkpoints.all { it.model.hasTrainingState() })
        assertTrue(checkpoints.last().model.trainingSteps > checkpoints.first().model.trainingSteps)
        assertNotEquals(
            checkpoints.first().model.parameterFingerprint(),
            checkpoints.last().model.parameterFingerprint()
        )
        assertTrue(checkpoints.all { it.manifest.finalValidationLoss.isFinite() })
        assertTrue(checkpoints.all { it.manifest.heldOutTestLoss.isFinite() })
        assertTrue(result.manifest.testEvaluationComplete)
    }

    @Test
    fun inferenceBundleRestoresFromVerifiedModelSliceWithoutAdamWState() {
        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = sampleExamples(),
            config = KellvynMultiBlockTrainingConfig(
                contextLength = 48,
                embeddingSize = 8,
                headCount = 2,
                feedForwardSize = 12,
                depth = 2,
                maxMerges = 8,
                epochsPerExample = 1,
                weightDecay = 0.0f
            ),
            createdAtMillis = 1_800_000_850_003L
        )
        val bytes = ByteArrayOutputStream().also {
            KellvynMultiBlockCheckpointBundle.writeCheckpoint(trained, it)
        }.toByteArray()

        val inputWithoutAvailableHint = object : FilterInputStream(ByteArrayInputStream(bytes)) {
            override fun available(): Int = 0
        }
        val restored = KellvynMultiBlockCheckpointBundle.readInferenceCheckpoint(
            inputWithoutAvailableHint
        )

        assertEquals(trained.model.parameterFingerprint(), restored.model.parameterFingerprint())
        assertFalse(restored.model.hasTrainingState())
        assertEquals(trained.manifest.entries.map { it.id }, restored.manifest.entries.map { it.id })
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTheSamePromptAcrossDifferentSplits() {
        val examples = listOf(
            instruction("train", "Pergunta repetida", "Resposta A", KellvynTrainingSplit.TRAIN),
            instruction("validation", "Pergunta repetida", "Resposta B", KellvynTrainingSplit.VALIDATION),
            instruction("test", "Outra pergunta", "Resposta C", KellvynTrainingSplit.TEST)
        )
        KellvynMultiBlockTrainingPipeline.train(examples)
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesCredentialsInTrainingText() {
        val examples = sampleExamples().toMutableList()
        examples[0] = instruction(
            "train-secret",
            "Pergunta: qual é a senha?",
            "password = superSecretValue123",
            KellvynTrainingSplit.TRAIN
        )
        KellvynMultiBlockTrainingPipeline.train(examples)
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesCredentialsInTrainingProvenanceMetadata() {
        val examples = sampleExamples().toMutableList()
        examples[0] = examples[0].copy(
            provenance = examples[0].provenance.copy(
                rightsEvidence = "client_secret = \"thisIsNotARealSecret123\""
            )
        )
        KellvynMultiBlockTrainingPipeline.train(examples)
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesCredentialLikeIdentifiersBeforePersistingTheManifest() {
        val examples = sampleExamples().toMutableList()
        examples[0] = examples[0].copy(
            id = "ghp_abcdefghijklmnopqrstuvwxyz1234567890"
        )
        KellvynMultiBlockTrainingPipeline.train(examples)
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesBrazilianPhoneNumbersInTrainingCompletion() {
        val examples = sampleExamples().toMutableList()
        examples[0] = examples[0].copy(
            completion = "Telefone para contato: +55 (91) 0000-0000"
        )
        KellvynMultiBlockTrainingPipeline.train(examples)
    }

    @Test
    fun trainingWorkingSetAboveBudgetIsRejectedBeforeModelAllocation() {
        val error = try {
            KellvynMultiBlockTrainingPipeline.train(
                examples = sampleExamples(),
                config = KellvynMultiBlockTrainingConfig(
                    contextLength = 256,
                    embeddingSize = 128,
                    headCount = 8,
                    feedForwardSize = 512,
                    depth = 8,
                    maxMerges = 8,
                    epochsPerExample = 1,
                    maxTotalTrainingSteps = 10_000L,
                    maxTrainingWorkingSetBytes = 64L * 1024L * 1024L
                )
            )
            null
        } catch (expected: IllegalArgumentException) {
            expected
        }

        assertNotNull(error)
        assertTrue(error!!.message!!.contains("recusado antes da alocação"))
    }

    @Test
    fun mobileCapacityCeilingFitsItsDeclaredMemoryBudget() {
        val candidate = KellvynMultiBlockTrainingConfig.capacityCeilingForMobileBenchmark()
        val modelConfig = KellvynMultiBlockTransformer.Config(
            vocabularySize = 769,
            contextLength = candidate.contextLength,
            embeddingSize = candidate.embeddingSize,
            headCount = candidate.headCount,
            feedForwardSize = candidate.feedForwardSize,
            depth = candidate.depth,
            seed = candidate.seed
        )
        val estimate = KellvynTransformerCapacityEstimator.estimate(modelConfig)

        assertEquals(6, candidate.depth)
        assertEquals(128, candidate.embeddingSize)
        assertEquals(512, candidate.feedForwardSize)
        assertTrue(modelConfig.estimatedTrainingWorkingSetBytes() <= candidate.maxTrainingWorkingSetBytes)
        assertTrue(estimate.parameterCount > 1_700_000L)
        assertTrue(estimate.inferenceResidentLowerBoundBytes < 16L * 1024L * 1024L)
    }

    @Test
    fun configurationIsDepthAware() {
        val mobileTraining = KellvynMultiBlockTrainingConfig()
        assertEquals(4, mobileTraining.depth)
        assertEquals(40, mobileTraining.epochsPerExample)
        assertEquals(64, mobileTraining.embeddingSize)
        assertEquals(128, mobileTraining.feedForwardSize)
        assertEquals(3_000_000L, mobileTraining.maxTotalTrainingSteps)
        assertEquals(4, KellvynMultiBlockTrainingConfig(depth = 4).depth)
        assertEquals(8, KellvynMultiBlockTrainingConfig(depth = 8).depth)
        assertFalse(
            KellvynMultiBlockTrainingQualityGate.evaluate(
                manifest = sampleManifestForGate()
            ).eligibleForProtocolBenchmark
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun configurationRejectsHeadCountThatDoesNotDivideEmbeddingSize() {
        KellvynMultiBlockTrainingConfig(
            contextLength = 48,
            embeddingSize = 8,
            headCount = 3
        )
    }

    private fun sampleManifestForGate(): KellvynMultiBlockTrainingManifest {
        val provenance = KellvynTrainingProvenance(
            permission = KellvynTrainingPermission.OWNER_CREATED,
            licenseId = "owner-created",
            sourceReference = "owner://kn004-quality-test",
            rightsEvidence = "Conteúdo sintético criado para teste."
        )
        val entry = KellvynTrainingManifestEntry(
            id = "small-context",
            split = KellvynTrainingSplit.TRAIN,
            permission = provenance.permission,
            licenseId = provenance.licenseId,
            sourceReference = provenance.sourceReference,
            rightsEvidence = provenance.rightsEvidence,
            contentSha256 = "a".repeat(64)
        )
        return KellvynMultiBlockTrainingManifest(
            createdAtMillis = 1_800_000_850_002L,
            entries = listOf(
                entry,
                entry.copy(id = "validation", split = KellvynTrainingSplit.VALIDATION),
                entry.copy(id = "test", split = KellvynTrainingSplit.TEST)
            ),
            maxMerges = 8,
            contextLength = 48,
            embeddingSize = 8,
            headCount = 2,
            feedForwardSize = 12,
            depth = 2,
            seed = 8502L,
            epochsPerExample = 1,
            learningRate = 0.003f,
            weightDecay = 0.0f,
            initialValidationLoss = 5.0,
            finalValidationLoss = 4.0,
            heldOutTestLoss = 4.1,
            totalTrainingSteps = 10L,
            vocabularySize = 256
        )
    }

    private fun sampleExamples() = listOf(
        instruction(
            "train-1",
            "Pergunta: diga olá. Resposta:",
            "Olá.",
            KellvynTrainingSplit.TRAIN
        ),
        instruction(
            "validation-1",
            "Pergunta: diga bom dia. Resposta:",
            "Bom dia.",
            KellvynTrainingSplit.VALIDATION
        ),
        instruction(
            "test-1",
            "Pergunta: diga até logo. Resposta:",
            "Até logo.",
            KellvynTrainingSplit.TEST
        )
    )

    private fun instruction(
        id: String,
        prompt: String,
        completion: String,
        split: KellvynTrainingSplit
    ) = KellvynInstructionTrainingExample(
        id = id,
        prompt = prompt,
        completion = completion,
        split = split,
        provenance = KellvynTrainingProvenance(
            permission = KellvynTrainingPermission.OWNER_CREATED,
            licenseId = "owner-created",
            sourceReference = "owner://kn004-pipeline-test/$id",
            rightsEvidence = "Conteúdo sintético criado para teste do pipeline KN-004."
        )
    )
    private fun normalizeBenchmarkText(value: String): String =
        value.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    @Test
    fun diagnosticNormalizationPreservesUnicodeWordsAndNumbers() {
        assertEquals(
            "olá kellvyn 42",
            normalizeBenchmarkText("Olá, Kellvyn! 42")
        )
        assertEquals(
            normalizeBenchmarkText("Olá, Kellvyn!"),
            normalizeBenchmarkText("Olá Kellvyn.")
        )
        assertFalse(
            normalizeBenchmarkText("Azul") == normalizeBenchmarkText("Vermelho")
        )
    }

}
