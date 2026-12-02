package com.kellvyn.assistant.neural

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.nio.charset.StandardCharsets

class KellvynMultiBlockTrainingPipelineTest {
    @Test
    fun epochShufflingRemainsReproducibleForTheSameSeed() {
        val config = KellvynMultiBlockTrainingConfig(
            contextLength = 48,
            embeddingSize = 8,
            headCount = 2,
            feedForwardSize = 12,
            depth = 2,
            seed = 8507L,
            maxMerges = 8,
            epochsPerExample = 3,
            learningRate = 0.004f,
            weightDecay = 0.0f,
            maxTotalTrainingSteps = 10_000L
        )

        val first = KellvynMultiBlockTrainingPipeline.train(
            examples = sampleExamples(),
            config = config,
            createdAtMillis = 1_800_000_850_007L
        )
        val second = KellvynMultiBlockTrainingPipeline.train(
            examples = sampleExamples(),
            config = config,
            createdAtMillis = 1_800_000_850_007L
        )

        assertEquals(first.model.parameterFingerprint(), second.model.parameterFingerprint())
        assertEquals(first.model.trainingSteps, second.model.trainingSteps)
        assertEquals(first.manifest.finalValidationLoss, second.manifest.finalValidationLoss, 0.0)
        assertEquals(first.manifest.heldOutTestLoss, second.manifest.heldOutTestLoss, 0.0)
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
            gradientAccumulationExamples = 2,
            learningRate = 0.004f,
            weightDecay = 0.0f,
            maxTotalTrainingSteps = 10_000L
        )

        val result = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = 1_800_000_850_001L
        )

        val expectedSteps = examples
            .filter { it.split == KellvynTrainingSplit.TRAIN }
            .sumOf {
                (result.tokenizer.encode(it.completion).size.toLong() + 1L) *
                    config.epochsPerExample.toLong()
            }

        assertEquals(2, result.model.config.depth)
        assertEquals(config.depth, result.manifest.depth)
        assertEquals(config.contextLength, result.manifest.contextLength)
        assertEquals(config.embeddingSize, result.manifest.embeddingSize)
        assertEquals(config.headCount, result.manifest.headCount)
        assertEquals(config.feedForwardSize, result.manifest.feedForwardSize)
        assertEquals(config.gradientAccumulationExamples, result.manifest.gradientAccumulationExamples)
        assertEquals(result.tokenizer.vocabularySize, result.manifest.vocabularySize)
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
    fun pipelineAccumulatesAcrossExamplesAndRecordsTheBatchSize() {
        val provenance = KellvynTrainingProvenance(
            permission = KellvynTrainingPermission.OWNER_CREATED,
            licenseId = "owner-created",
            sourceReference = "owner://kn004-batch-pipeline-test",
            rightsEvidence = "Exemplos sintéticos criados para teste de lote KN-004."
        )
        val examples = listOf(
            instruction("train-a", "Pergunta única A", "Resposta A", KellvynTrainingSplit.TRAIN),
            instruction("train-b", "Pergunta única B", "Resposta B", KellvynTrainingSplit.TRAIN),
            instruction("train-c", "Pergunta única C", "Resposta C", KellvynTrainingSplit.TRAIN),
            instruction("validation", "Pergunta única de validação", "Resposta de validação", KellvynTrainingSplit.VALIDATION),
            instruction("test", "Pergunta única de teste", "Resposta de teste", KellvynTrainingSplit.TEST)
        )
        val config = KellvynMultiBlockTrainingConfig(
            contextLength = 48,
            embeddingSize = 8,
            headCount = 2,
            feedForwardSize = 12,
            depth = 2,
            seed = 8610L,
            maxMerges = 8,
            epochsPerExample = 2,
            gradientAccumulationExamples = 2,
            learningRate = 0.004f,
            weightDecay = 0.0f,
            maxTotalTrainingSteps = 10_000L
        )

        val result = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = 1_800_000_861_000L
        )
        val expectedTokens = examples
            .filter { it.split == KellvynTrainingSplit.TRAIN }
            .sumOf { (result.tokenizer.encode(it.completion).size + 1).toLong() } * 2L

        assertEquals(expectedTokens, result.model.trainingSteps)
        assertEquals(4L, result.model.optimizerStepCount())
        assertEquals(2, result.manifest.gradientAccumulationExamples)
    }

    @Test
    fun legacyVersionOneBundleDefaultsGradientAccumulationToOne() {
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
            createdAtMillis = 1_800_000_850_004L
        )

        val restored = KellvynMultiBlockCheckpointBundle.readCheckpoint(
            ByteArrayInputStream(writeLegacyVersionOneBundle(trained))
        )

        assertEquals(1, restored.manifest.gradientAccumulationExamples)
        assertEquals(trained.model.parameterFingerprint(), restored.model.parameterFingerprint())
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
        assertEquals(
            trained.manifest.gradientAccumulationExamples,
            restored.manifest.gradientAccumulationExamples
        )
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
        assertEquals(2, KellvynMultiBlockTrainingConfig().depth)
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

    private fun writeLegacyVersionOneBundle(
        result: KellvynMultiBlockTrainingResult
    ): ByteArray {
        val tokenizerBytes = ByteArrayOutputStream().also {
            result.tokenizer.writeCheckpoint(it)
        }.toByteArray()
        val modelBytes = ByteArrayOutputStream().also {
            result.model.writeCheckpoint(it)
        }.toByteArray()
        val manifestBytes = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { data ->
                val manifest = result.manifest
                data.writeLong(manifest.createdAtMillis)
                data.writeInt(manifest.maxMerges)
                data.writeInt(manifest.contextLength)
                data.writeInt(manifest.embeddingSize)
                data.writeInt(manifest.headCount)
                data.writeInt(manifest.feedForwardSize)
                data.writeInt(manifest.depth)
                data.writeLong(manifest.seed)
                data.writeInt(manifest.epochsPerExample)
                data.writeFloat(manifest.learningRate)
                data.writeFloat(manifest.weightDecay)
                data.writeDouble(manifest.initialValidationLoss)
                data.writeDouble(manifest.finalValidationLoss)
                data.writeDouble(manifest.heldOutTestLoss)
                data.writeLong(manifest.totalTrainingSteps)
                data.writeInt(manifest.vocabularySize)
                data.writeInt(manifest.entries.size)
                manifest.entries.forEach { entry ->
                    writeLegacyString(data, entry.id)
                    data.writeInt(entry.split.ordinal)
                    data.writeInt(entry.permission.ordinal)
                    writeLegacyString(data, entry.licenseId)
                    writeLegacyString(data, entry.sourceReference)
                    writeLegacyString(data, entry.rightsEvidence)
                    writeLegacyString(data, entry.contentSha256)
                }
            }
        }.toByteArray()

        val payload = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { data ->
                data.writeInt(0x4B564D34)
                data.writeInt(1)
                data.writeInt(tokenizerBytes.size)
                data.write(tokenizerBytes)
                data.writeInt(modelBytes.size)
                data.write(modelBytes)
                data.writeInt(manifestBytes.size)
                data.write(manifestBytes)
            }
        }.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(payload)
        return payload + digest
    }

    private fun writeLegacyString(data: DataOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        data.writeInt(bytes.size)
        data.write(bytes)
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
