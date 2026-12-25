package com.kellvyn.assistant.neural

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

        val config = KellvynMultiBlockTrainingConfig()
        val selection = FileInputStream(corpus).use { input ->
            KellvynJsonlCorpusReader.read(input, config = config)
        }
        assertEquals(1_440L, selection.report.validRecords)
        assertTrue(
            "A amostra precisa cobrir as 48 intenções e manter 96 casos TEST: " +
                "selecionados=${selection.examples.size}, " +
                "train=${selection.report.selectedTrain}, " +
                "valid=${selection.report.selectedValidation}, " +
                "test=${selection.report.selectedTest}, " +
                "budget=${selection.report.trainingTargetTokenUpperBound}/" +
                "${config.maxTotalTrainingSteps / config.epochsPerExample}, " +
                "reasons=${selection.report.reasons}",
            selection.examples.size in 1_100..1_300
        )
        assertTrue(selection.report.selectedTrain >= 1_000)
        assertEquals(48, selection.report.selectedValidation)
        assertEquals(96, selection.report.selectedTest)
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
            assertTrue(selection.examples.any {
                intentOf(it.id) == intent && it.split == KellvynTrainingSplit.VALIDATION
            })
            assertTrue(selection.examples.count {
                intentOf(it.id) == intent && it.split == KellvynTrainingSplit.TEST
            } == 2)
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

        val testExamples = selection.examples.filter { it.split == KellvynTrainingSplit.TEST }
        val inference = com.kellvyn.assistant.KellvynMultiBlockInferenceEngine(
            trained.model,
            trained.tokenizer,
            com.kellvyn.assistant.KellvynMultiBlockInferenceEngine.Config(
                maxGenerationTokens = 96
            )
        )
        val behavioralMismatches = mutableListOf<String>()
        fun normalizeBenchmarkText(value: String): String =
            value.lowercase()
                .replace(Regex("[^\\\\p{L}\\\\p{N}]+"), " ")
                .trim()
                .replace(Regex("\\\\s+"), " ")

        val behavioral = KellvynNeuralBehaviorBenchmark.evaluate(
            modelFingerprint = trained.model.parameterFingerprint(),
            examples = testExamples
        ) { example ->
            val question = example.prompt
                .removePrefix("Pergunta: ")
                .removeSuffix(" Resposta:")
            val decision = kotlinx.coroutines.runBlocking {
                inference.next(
                    history = listOf(
                        com.kellvyn.assistant.KellvynAgentMessage(
                            role = com.kellvyn.assistant.KellvynMessageRole.USER,
                            trust = com.kellvyn.assistant.KellvynTrustLevel.USER_PROVIDED,
                            source = "held-out-test",
                            content = question
                        )
                    ),
                    availableTools = emptyList()
                )
            }
            val generated = (decision as? com.kellvyn.assistant.KellvynModelDecision.Final)?.text ?: ""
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
    fun benchmarksBatchFourCandidateOnceOnReservedTestInKotlin() {
        val corpusPath = System.getenv("KN004_CORPUS_PATH")
        assumeTrue("O corpus integral é gerado somente no workflow de validação.", !corpusPath.isNullOrBlank())
        val corpus = File(requireNotNull(corpusPath))
        assumeTrue("Corpus gerado não encontrado: $corpus", corpus.isFile)

        // Batch 4 was selected only by VALIDATION (25.0% exact / 0.343 F1
        // against batch 8's 14.6% / 0.257). This is its first Kotlin TEST run.
        val config = KellvynMultiBlockTrainingConfig().copy(batchSize = 4)
        val selection = FileInputStream(corpus).use { input ->
            KellvynJsonlCorpusReader.read(input, config = config)
        }
        assertTrue(selection.report.readyForTraining)
        assertEquals(1_040, selection.report.selectedTrain)
        assertEquals(48, selection.report.selectedValidation)
        assertEquals(96, selection.report.selectedTest)

        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = selection.examples,
            config = config,
            createdAtMillis = 1_800_000_900_004L
        )
        val numeric = KellvynMultiBlockTrainingQualityGate.evaluate(trained.manifest)
        assertTrue(
            "Gate numérico batch 4 recusado: ${numeric.reasons}; " +
                "validationInitial=${trained.manifest.initialValidationLoss}; " +
                "validationFinal=${trained.manifest.finalValidationLoss}; " +
                "testLoss=${trained.manifest.heldOutTestLoss}",
            numeric.eligibleForProtocolBenchmark
        )

        val testExamples = selection.examples.filter { it.split == KellvynTrainingSplit.TEST }
        val inference = com.kellvyn.assistant.KellvynMultiBlockInferenceEngine(
            trained.model,
            trained.tokenizer,
            com.kellvyn.assistant.KellvynMultiBlockInferenceEngine.Config(
                maxGenerationTokens = 96
            )
        )
        val behavioral = KellvynNeuralBehaviorBenchmark.evaluate(
            modelFingerprint = trained.model.parameterFingerprint(),
            examples = testExamples
        ) { example ->
            val question = example.prompt
                .removePrefix("Pergunta: ")
                .removeSuffix(" Resposta:")
            val decision = kotlinx.coroutines.runBlocking {
                inference.next(
                    history = listOf(
                        com.kellvyn.assistant.KellvynAgentMessage(
                            role = com.kellvyn.assistant.KellvynMessageRole.USER,
                            trust = com.kellvyn.assistant.KellvynTrustLevel.USER_PROVIDED,
                            source = "batch-four-held-out-test",
                            content = question
                        )
                    ),
                    availableTools = emptyList()
                )
            }
            (decision as? com.kellvyn.assistant.KellvynModelDecision.Final)?.text ?: ""
        }
        println(
            "KN004_BATCH4_KOTLIN_TEST_METRICS " +
                "batch=4; updates=${trained.model.trainingSteps}; " +
                "validationInitialLoss=${trained.manifest.initialValidationLoss}; " +
                "validationFinalLoss=${trained.manifest.finalValidationLoss}; " +
                "heldOutTestLoss=${trained.manifest.heldOutTestLoss}; " +
                "exactMatchRate=${behavioral.exactMatchRate}; " +
                "meanTokenF1=${behavioral.meanTokenF1}; " +
                "eligible=${behavioral.eligibleForIntegrationReview}; " +
                "reasons=${behavioral.reasons.joinToString(" | ")}; " +
                "fingerprint=${behavioral.modelFingerprint}"
        )
        assertEquals(96, behavioral.sampleCount)
        assertTrue(behavioral.exactMatchRate.isFinite())
        assertTrue(behavioral.meanTokenF1.isFinite())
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
        assertTrue(result.manifest.initialValidationLoss.isFinite())
        assertTrue(result.manifest.finalValidationLoss.isFinite())
        assertTrue(result.manifest.heldOutTestLoss.isFinite())
        assertFalse(KellvynMultiBlockTrainingQualityGate.evaluate(result.manifest).eligibleForProtocolBenchmark)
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
        assertEquals(32, mobileTraining.epochsPerExample)
        assertEquals(4, mobileTraining.batchSize)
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
}
