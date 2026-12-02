package com.kellvyn.assistant.neural

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class KellvynMultiBlockTransformerTest {
    private fun smallTokenizer(): KellvynBpeTokenizer = KellvynBpeTokenizer.train(
        listOf(
            "Kellvyn aprende com atenção causal.",
            "Pergunta: responda B. Resposta:",
            "B",
            "Oi",
            "!"
        ),
        maxMerges = 8
    )

    private fun smallConfig(tokenizer: KellvynBpeTokenizer, depth: Int = 2) =
        KellvynMultiBlockTransformer.Config(
            vocabularySize = tokenizer.vocabularySize,
            contextLength = 32,
            embeddingSize = 8,
            headCount = 2,
            feedForwardSize = 12,
            depth = depth,
            seed = 7401L
        )

    @Test
    fun initializationIsDeterministicAndDepthChangesTheParameterFingerprint() {
        val tokenizer = smallTokenizer()
        val config = smallConfig(tokenizer, depth = 2)
        val first = KellvynMultiBlockTransformer.create(config)
        val repeated = KellvynMultiBlockTransformer.create(config)
        val shallow = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 1))

        assertEquals(first.parameterFingerprint(), repeated.parameterFingerprint())
        assertNotEquals(first.parameterFingerprint(), shallow.parameterFingerprint())
    }

    @Test
    fun rotaryAttentionIsInvariantToUniformAbsolutePositionShift() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val context = tokenizer.encode("Kellvyn Oi!")

        val relativePositions = model.evaluateNextTokenProbabilities(context)
        val shiftedPositions = model.evaluateNextTokenProbabilities(
            contextTokenIds = context,
            firstAbsolutePosition = 37
        )

        assertArrayEquals(relativePositions, shiftedPositions, 0.00002f)
    }

    @Test
    fun teacherForcedLossAndGradientsMatchIndependentCausalPredictions() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val prompt = tokenizer.encode("Pergunta: responda B. Resposta:")
        val completion = tokenizer.encode("B!")
        val input = prompt + completion.copyOfRange(0, completion.size - 1)
        val firstTargetPosition = prompt.lastIndex

        assertTrue(completion.size >= 2)
        assertTrue(input.size <= model.config.contextLength)

        var referenceLoss = 0.0
        for (index in completion.indices) {
            val context = (prompt + completion.copyOfRange(0, index))
                .takeLast(model.config.contextLength)
                .toIntArray()
            val probability = model.evaluateNextTokenProbabilities(context)[completion[index]]
            referenceLoss += -kotlin.math.ln(probability.toDouble())
        }
        referenceLoss /= completion.size.toDouble()

        assertEquals(
            referenceLoss,
            model.evaluateCompletionLoss(prompt, completion),
            1.0e-6
        )

        val gradientReport = model.checkSequenceGradients(
            contextTokenIds = input,
            targetTokenIds = completion,
            firstTargetPosition = firstTargetPosition,
            epsilon = 0.005,
            maxCoordinatesPerGroup = 1
        )
        assertEquals(25, gradientReport.checkedParametersByGroup.size)
        assertTrue(
            "Teacher-forced absolute gradient error was ${gradientReport.maxAbsoluteError}",
            gradientReport.maxAbsoluteError < 0.006
        )
        assertTrue(
            "Teacher-forced relative gradient error was ${gradientReport.maxRelativeError}",
            gradientReport.maxRelativeError < 0.08
        )

        model.trainCompletion(
            promptTokenIds = prompt,
            completionTokenIds = completion,
            epochs = 1,
            learningRate = 0.004f,
            weightDecay = 0.0f
        )
        assertEquals(completion.size.toLong(), model.trainingSteps)
        assertEquals(1L, model.optimizerStepCount())
    }

    @Test
    fun batchTrainingAccumulatesSeveralExamplesIntoOneAdamWUpdate() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val examples = listOf(
            KellvynMultiBlockTransformer.CompletionTrainingExample(
                promptTokenIds = tokenizer.encode("Pergunta: responda B. Resposta:"),
                completionTokenIds = tokenizer.encode("B")
            ),
            KellvynMultiBlockTransformer.CompletionTrainingExample(
                promptTokenIds = tokenizer.encode("Explique a frase. Resposta:"),
                completionTokenIds = tokenizer.encode(
                    "Kellvyn aprende com atenção causal. ".repeat(3)
                )
            )
        )
        val expectedTokens = examples.sumOf { it.completionTokenIds.size }
        val before = model.parameterFingerprint()

        val trainedTokens = model.trainCompletionBatch(
            examples = examples,
            learningRate = 0.004f,
            weightDecay = 0.0f
        )

        assertEquals(expectedTokens, trainedTokens)
        assertEquals(expectedTokens.toLong(), model.trainingSteps)
        assertEquals(1L, model.optimizerStepCount())
        assertNotEquals(before, model.parameterFingerprint())
    }

    @Test
    fun invalidLaterExampleDoesNotPartiallyUpdateAccumulatedBatch() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val before = model.parameterFingerprint()
        val examples = listOf(
            KellvynMultiBlockTransformer.CompletionTrainingExample(
                promptTokenIds = tokenizer.encode("Pergunta: responda B. Resposta:"),
                completionTokenIds = tokenizer.encode("B")
            ),
            KellvynMultiBlockTransformer.CompletionTrainingExample(
                promptTokenIds = tokenizer.encode("Prompt inválido:"),
                completionTokenIds = intArrayOf()
            )
        )

        val error = runCatching {
            model.trainCompletionBatch(examples, weightDecay = 0.0f)
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertEquals(0L, model.trainingSteps)
        assertEquals(0L, model.optimizerStepCount())
        assertEquals(before, model.parameterFingerprint())
    }

    @Test
    fun rotaryAnglesAreReusedAndCacheRemainsBounded() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val context = tokenizer.encode("Kellvyn Oi!")

        model.evaluateNextTokenProbabilities(context)
        val first = model.ropeAngleCacheStats()
        assertEquals(context.size, first.first)
        assertEquals(context.size.toLong(), first.second)

        model.evaluateNextTokenProbabilities(context)
        val repeated = model.ropeAngleCacheStats()
        assertEquals(first.second, repeated.second)

        model.evaluateNextTokenProbabilities(context, firstAbsolutePosition = 37)
        val shifted = model.ropeAngleCacheStats()
        assertEquals(repeated.second + context.size.toLong(), shifted.second)
        assertTrue(shifted.first <= model.config.contextLength)
    }

    @Test
    fun twoBlockBackpropagationMatchesFiniteDifferencesForEveryLayerAndGroup() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val context = tokenizer.encode("Oi")
        val target = tokenizer.encode("!").single()

        val report = model.checkGradients(
            contextTokenIds = context,
            targetTokenId = target,
            epsilon = 0.005,
            maxCoordinatesPerGroup = 2
        )

        assertEquals(25, report.checkedParametersByGroup.size)
        assertTrue(report.checkedParametersByGroup.values.all { it in 1..2 })
        assertEquals(report.checkedParametersByGroup.values.sum(), report.checkedParameters)
        assertTrue(
            "KN-004 absolute gradient error was ${report.maxAbsoluteError}",
            report.maxAbsoluteError < 0.006
        )
        assertTrue(
            "KN-004 relative gradient error was ${report.maxRelativeError}",
            report.maxRelativeError < 0.08
        )
        assertTrue(report.checkedParametersByGroup.keys.any { it.startsWith("block.0.") })
        assertTrue(report.checkedParametersByGroup.keys.any { it.startsWith("block.1.") })
    }

    @Test
    fun twoBlockTrainingReducesCompletionLossAndUpdatesBothBlocks() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val prompt = tokenizer.encode("Pergunta: responda B. Resposta:")
        val completion = tokenizer.encode("B")
        val before = model.parameterFingerprint()
        val initialLoss = model.evaluateCompletionLoss(prompt, completion)

        val report = model.trainCompletion(
            promptTokenIds = prompt,
            completionTokenIds = completion,
            epochs = 160,
            learningRate = 0.01f,
            weightDecay = 0.0f
        )

        assertEquals(completion.size, report.examples)
        assertEquals(completion.size.toLong() * 160L, report.totalSteps)
        assertTrue(
            "Loss did not decrease: ${report.initialLoss} -> ${report.finalLoss}",
            report.finalLoss < initialLoss
        )
        assertNotEquals(before, model.parameterFingerprint())
    }

    @Test
    fun provenanceAwarePipelineCreatesIndependentKn004Bundle() {
        val provenance = KellvynTrainingProvenance(
            permission = KellvynTrainingPermission.OWNER_CREATED,
            licenseId = "owner-created",
            sourceReference = "owner://kn004-test-fixture",
            rightsEvidence = "Texto sintético escrito pelo proprietário exclusivamente para teste."
        )
        val examples = listOf(
            KellvynInstructionTrainingExample(
                id = "train-1",
                prompt = "Pergunta de treino: responda A.",
                completion = "A",
                split = KellvynTrainingSplit.TRAIN,
                provenance = provenance
            ),
            KellvynInstructionTrainingExample(
                id = "validation-1",
                prompt = "Pergunta de validação: responda B.",
                completion = "B",
                split = KellvynTrainingSplit.VALIDATION,
                provenance = provenance
            ),
            KellvynInstructionTrainingExample(
                id = "test-1",
                prompt = "Pergunta de teste: responda C.",
                completion = "C",
                split = KellvynTrainingSplit.TEST,
                provenance = provenance
            )
        )
        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = KellvynMultiBlockTrainingConfig(
                contextLength = 128,
                embeddingSize = 8,
                headCount = 2,
                feedForwardSize = 12,
                depth = 2,
                maxMerges = 8,
                epochsPerExample = 2,
                learningRate = 0.003f,
                weightDecay = 0.0f
            ),
            createdAtMillis = 1_800_000_000_000L
        )

        assertEquals(2, trained.model.config.depth)
        assertEquals(3, trained.manifest.entries.size)
        assertTrue(trained.manifest.entries.any { it.split == KellvynTrainingSplit.TRAIN })
        assertTrue(trained.manifest.entries.any { it.split == KellvynTrainingSplit.VALIDATION })
        assertTrue(trained.manifest.entries.any { it.split == KellvynTrainingSplit.TEST })
        assertEquals(trained.model.trainingSteps, trained.manifest.totalTrainingSteps)

        val bytes = ByteArrayOutputStream().also {
            KellvynMultiBlockCheckpointBundle.writeCheckpoint(trained, it)
        }.toByteArray()
        val restored = KellvynMultiBlockCheckpointBundle.readCheckpoint(
            ByteArrayInputStream(bytes)
        )
        assertEquals(trained.model.config, restored.model.config)
        assertEquals(
            trained.model.parameterFingerprint(),
            restored.model.parameterFingerprint()
        )
        assertEquals(trained.manifest.entries, restored.manifest.entries)
    }

    @Test(expected = IllegalArgumentException::class)
    fun pipelineRejectsPromptLeakageAcrossDataSplits() {
        val provenance = KellvynTrainingProvenance(
            permission = KellvynTrainingPermission.OWNER_CREATED,
            licenseId = "owner-created",
            sourceReference = "owner://kn004-test-fixture",
            rightsEvidence = "Texto sintético criado para teste."
        )
        val examples = listOf(
            KellvynInstructionTrainingExample(
                "train", "Prompt repetido", "A",
                KellvynTrainingSplit.TRAIN, provenance
            ),
            KellvynInstructionTrainingExample(
                "validation", "Prompt repetido", "B",
                KellvynTrainingSplit.VALIDATION, provenance
            ),
            KellvynInstructionTrainingExample(
                "test", "Prompt de teste", "C",
                KellvynTrainingSplit.TEST, provenance
            )
        )
        KellvynMultiBlockTrainingPipeline.train(
            examples,
            config = KellvynMultiBlockTrainingConfig(
                contextLength = 128,
                embeddingSize = 8,
                headCount = 2,
                feedForwardSize = 12,
                depth = 2,
                maxMerges = 4,
                epochsPerExample = 1
            )
        )
    }

    @Test
    fun capacityEstimatorUsesActualMultiBlockDepthAndKvCaches() {
        val tokenizer = smallTokenizer()
        val config = smallConfig(tokenizer, depth = 2)
        val report = KellvynTransformerCapacityEstimator.estimate(config)

        val shared = 2L * config.vocabularySize * config.embeddingSize +
            config.vocabularySize
        val perBlock = 4L * config.embeddingSize * config.embeddingSize +
            4L * config.embeddingSize +
            3L * config.embeddingSize * config.feedForwardSize

        assertEquals(config.depth, report.depth)
        assertEquals(shared + perBlock * config.depth, report.parameterCount)
        assertEquals(report.parameterCount * 4L, report.weightsBytes)
        assertEquals(report.parameterCount * 8L, report.optimizerStateBytes)
        assertEquals(
            2L * config.depth * config.contextLength * config.embeddingSize * 4L,
            report.generationKvCacheBytes
        )
        assertTrue(report.inferenceResidentLowerBoundBytes < report.residentLowerBoundBytes)
        assertEquals(
            report.optimizerStateBytes,
            report.residentLowerBoundBytes - report.inferenceResidentLowerBoundBytes
        )
    }

    @Test
    fun checkpointRoundTripPreservesDepthWeightsOptimizerAndPredictions() {
        val tokenizer = smallTokenizer()
        val config = smallConfig(tokenizer, depth = 2)
        val model = KellvynMultiBlockTransformer.create(config)
        val prompt = tokenizer.encode("Pergunta: responda B. Resposta:")
        val completion = tokenizer.encode("B")
        model.trainCompletion(prompt, completion, epochs = 3, weightDecay = 0.0f)

        val checkpoint = ByteArrayOutputStream().also(model::writeCheckpoint).toByteArray()
        assertEquals(model.checkpointEncodedSizeBytes(), checkpoint.size.toLong())
        val restored = KellvynMultiBlockTransformer.readCheckpoint(ByteArrayInputStream(checkpoint))

        assertEquals(config, restored.config)
        assertEquals(model.trainingSteps, restored.trainingSteps)
        assertEquals(model.parameterFingerprint(), restored.parameterFingerprint())
        assertArrayEquals(
            model.evaluateNextTokenProbabilities(prompt),
            restored.evaluateNextTokenProbabilities(prompt),
            0.0f
        )
    }

    @Test
    fun inferenceCheckpointCanBeReadFromAnOffsetWithoutCopyingTheModelSlice() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val checkpoint = ByteArrayOutputStream().also(model::writeCheckpoint).toByteArray()
        val prefix = ByteArray(17) { 0x5A.toByte() }
        val suffix = ByteArray(13) { 0x6B.toByte() }
        val wrapped = ByteArrayOutputStream().apply {
            write(prefix)
            write(checkpoint)
            write(suffix)
        }.toByteArray()

        val restored = KellvynMultiBlockTransformer.readInferenceCheckpointBytes(
            bytes = wrapped,
            offset = prefix.size,
            length = checkpoint.size
        )

        assertFalse(restored.hasTrainingState())
        assertEquals(model.parameterFingerprint(), restored.parameterFingerprint())
        assertEquals(model.config, restored.config)
    }

    @Test(expected = IllegalArgumentException::class)
    fun inferenceSliceRejectsCorruptedModelBytesWithoutReadingNeighboringBytes() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer))
        val checkpoint = ByteArrayOutputStream().also(model::writeCheckpoint).toByteArray()
        val prefixSize = 9
        val wrapped = ByteArray(prefixSize + checkpoint.size + 7)
        checkpoint.copyInto(wrapped, destinationOffset = prefixSize)
        wrapped[prefixSize + checkpoint.size / 2] =
            (wrapped[prefixSize + checkpoint.size / 2].toInt() xor 0x01).toByte()

        KellvynMultiBlockTransformer.readInferenceCheckpointBytes(
            bytes = wrapped,
            offset = prefixSize,
            length = checkpoint.size
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun checkpointRejectsCorruptedPayload() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer))
        val bytes = ByteArrayOutputStream().also(model::writeCheckpoint).toByteArray()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x20).toByte()
        KellvynMultiBlockTransformer.readCheckpoint(ByteArrayInputStream(bytes))
    }

    @Test(expected = IllegalArgumentException::class)
    fun configurationRejectsZeroDepth() {
        KellvynMultiBlockTransformer.Config(depth = 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun configurationRejectsAttentionAllocationAboveMemoryBudget() {
        KellvynMultiBlockTransformer.Config(
            contextLength = 2_048,
            embeddingSize = 32,
            headCount = 4,
            feedForwardSize = 64,
            depth = 8
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun configurationRejectsParameterAndOptimizerStateAboveMemoryBudget() {
        KellvynMultiBlockTransformer.Config(
            vocabularySize = 8_192,
            contextLength = 128,
            embeddingSize = 256,
            headCount = 8,
            feedForwardSize = 1_024,
            depth = 8
        )
    }
    @Test
    fun perLayerKvCacheMatchesFullForwardAcrossContextWindowEviction() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val prefix = tokenizer.encode("Oi")
        val session = model.newGenerationSession(prefix)

        repeat(48) { step ->
            val cached = session.nextTokenProbabilities()
            val context = session.contextTokenIds()
            val firstAbsolutePosition = session.processedTokenCount() - context.size
            val reference = model.evaluateNextTokenProbabilities(context, firstAbsolutePosition)
            assertEquals(reference.size, cached.size)
            for (token in reference.indices) {
                assertTrue(
                    "KV mismatch at step $step token $token: " +
                        "full=${reference[token]} cached=${cached[token]}",
                    kotlin.math.abs(reference[token] - cached[token]) < 0.00002f
                )
            }

            val next = cached.indices.maxBy { cached[it] }
            session.appendToken(next)
            for (layer in 0 until model.config.depth) {
                assertEquals(
                    session.contextTokenIds().size,
                    session.cachedTokenCount(layer)
                )
                assertTrue(session.cachedTokenCount(layer) <= model.config.contextLength)
            }
        }

        assertEquals(prefix.size + 48, session.processedTokenCount())
        assertEquals(model.config.contextLength, session.contextTokenIds().size)
        assertEquals(model.config.contextLength, session.cachedTokenCount(0))
        assertEquals(model.config.contextLength, session.cachedTokenCount(1))
    }

    @Test
    fun trainingWorkingSetEstimateGrowsWithDepthAndIncludesTrainingBuffers() {
        val tokenizer = smallTokenizer()
        val oneBlock = smallConfig(tokenizer, depth = 1)
        val twoBlocks = smallConfig(tokenizer, depth = 2)

        val oneBlockBytes = oneBlock.estimatedTrainingWorkingSetBytes()
        val twoBlockBytes = twoBlocks.estimatedTrainingWorkingSetBytes()

        assertTrue(oneBlockBytes > 0L)
        assertTrue(twoBlockBytes > oneBlockBytes)
        assertTrue(
            twoBlockBytes >
                KellvynTransformerCapacityEstimator.estimate(twoBlocks).residentLowerBoundBytes
        )
    }

    @Test
    fun cachedGreedyGenerationMatchesFullPrefixReference() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val prefix = tokenizer.encode("Oi")
        val expected = prefix.toMutableList()

        repeat(24) {
            val context = expected.takeLast(model.config.contextLength).toIntArray()
            expected += model.predictNext(context)
        }

        val actual = model.generate(prefix, maxNewTokens = 24)
        assertArrayEquals(expected.toIntArray(), actual)
    }


}
