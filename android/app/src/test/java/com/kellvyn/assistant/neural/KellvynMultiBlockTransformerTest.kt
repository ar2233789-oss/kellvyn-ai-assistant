package com.kellvyn.assistant.neural

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class KellvynMultiBlockTransformerTest {
    @Test
    fun jointProtocolContext1280FitsExplicit256MiBTrainingBudget() {
        val config = KellvynMultiBlockTransformer.Config(
            vocabularySize = 305,
            contextLength = 1_280,
            embeddingSize = 96,
            headCount = 4,
            feedForwardSize = 192,
            depth = 4
        )

        assertEquals(243_199_700L, config.estimatedTrainingWorkingSetBytes())
        assertTrue(
            config.estimatedTrainingWorkingSetBytes() <= 256L * 1024L * 1024L
        )
    }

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

    private fun smallConfig(
        tokenizer: KellvynBpeTokenizer,
        depth: Int = 2,
        contextLength: Int = 32
    ) = KellvynMultiBlockTransformer.Config(
            vocabularySize = tokenizer.vocabularySize,
            contextLength = contextLength,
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
    fun generationSessionForkPreservesKvProbabilitiesAndBranchIsolation() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val prefix = tokenizer.encode("Kellvyn Oi")
        val original = model.newGenerationSession(prefix)
        val fork = original.fork()

        assertArrayEquals(
            original.nextTokenProbabilities(),
            fork.nextTokenProbabilities(),
            0.0f
        )
        val originalToken = original.predictNext()
        val forkToken = (originalToken + 1) % tokenizer.vocabularySize
        original.appendToken(originalToken)
        fork.appendToken(forkToken)

        val originalReference = model.newGenerationSession(prefix + originalToken)
        val forkReference = model.newGenerationSession(prefix + forkToken)
        assertArrayEquals(
            originalReference.nextTokenProbabilities(),
            original.nextTokenProbabilities(),
            0.00001f
        )
        assertArrayEquals(
            forkReference.nextTokenProbabilities(),
            fork.nextTokenProbabilities(),
            0.00001f
        )
        assertFalse(original.contextTokenIds().contentEquals(fork.contextTokenIds()))
    }

    @Test
    fun beamSearchIsDeterministicAndRespectsTheGenerationBound() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val prefix = tokenizer.encode("Kellvyn Oi")
        val eos = requireNotNull(tokenizer.endOfSequenceTokenId)
        val first = model.generateBeamSearch(
            prefixTokenIds = prefix,
            maxNewTokens = 12,
            endTokenId = eos,
            beamWidth = 3,
            candidatesPerBeam = 5,
            lengthPenalty = 0.6
        )
        val second = model.generateBeamSearch(
            prefixTokenIds = prefix,
            maxNewTokens = 12,
            endTokenId = eos,
            beamWidth = 3,
            candidatesPerBeam = 5,
            lengthPenalty = 0.6
        )

        assertArrayEquals(first, second)
        assertTrue(first.size <= 12)
    }

    @Test
    fun longCompletionMiniBatchUsesRollingWindowsAndOneAdamUpdate() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(
            smallConfig(tokenizer, depth = 2, contextLength = 8)
        )
        val before = model.parameterFingerprint()
        val prompt = IntArray(8) { (it + 1) % tokenizer.vocabularySize }
        val longCompletion = IntArray(12) { (it + 17) % tokenizer.vocabularySize }
        val shortPrompt = intArrayOf(3, 5, 7)
        val shortCompletion = intArrayOf(9, 11, 13)

        assertTrue(prompt.size + longCompletion.size - 1 > model.config.contextLength)
        model.trainCompletionSequenceBatch(
            examples = listOf(
                prompt to longCompletion,
                shortPrompt to shortCompletion
            ),
            learningRate = 0.003f,
            weightDecay = 0.0f,
            scheduledSamplingProbability = 0.25f,
            samplingSeed = 8_521L,
            endOfSequenceTokenId = tokenizer.endOfSequenceTokenId
        )

        assertEquals(1L, model.trainingSteps)
        assertNotEquals(before, model.parameterFingerprint())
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
    fun oneCompletionEpochMatchesTheSinglePassOfTheReportedTrainingApi() {
        val tokenizer = smallTokenizer()
        val config = smallConfig(tokenizer, depth = 2)
        val epochModel = KellvynMultiBlockTransformer.create(config)
        val reportModel = KellvynMultiBlockTransformer.create(config)
        val prompt = tokenizer.encode("Pergunta: responda B. Resposta:")
        val completion = tokenizer.encode("B")

        epochModel.trainCompletionEpoch(
            promptTokenIds = prompt,
            completionTokenIds = completion,
            learningRate = 0.004f,
            weightDecay = 0.0f
        )
        val report = reportModel.trainCompletion(
            promptTokenIds = prompt,
            completionTokenIds = completion,
            epochs = 1,
            learningRate = 0.004f,
            weightDecay = 0.0f
        )

        assertEquals(completion.size.toLong(), epochModel.trainingSteps)
        assertEquals(report.totalSteps, epochModel.trainingSteps)
        assertEquals(reportModel.parameterFingerprint(), epochModel.parameterFingerprint())
    }

    @Test
    fun teacherForcingBatchOfOneMatchesTheSingleSequenceAdamUpdate() {
        val tokenizer = smallTokenizer()
        val config = smallConfig(tokenizer, depth = 2)
        val sequenceModel = KellvynMultiBlockTransformer.create(config)
        val batchModel = KellvynMultiBlockTransformer.create(config)
        val prompt = tokenizer.encode("Pergunta: responda B. Resposta:")
        val completion = tokenizer.encode("B azul")

        sequenceModel.trainCompletionSequenceEpoch(
            promptTokenIds = prompt,
            completionTokenIds = completion,
            learningRate = 0.003f,
            weightDecay = 0.01f
        )
        batchModel.trainCompletionSequenceBatch(
            examples = listOf(prompt to completion),
            learningRate = 0.003f,
            weightDecay = 0.01f
        )

        assertEquals(1L, sequenceModel.trainingSteps)
        assertEquals(sequenceModel.trainingSteps, batchModel.trainingSteps)
        assertEquals(sequenceModel.parameterFingerprint(), batchModel.parameterFingerprint())
    }

    @Test
    fun teacherForcingMiniBatchAveragesExamplesIntoOneOptimizerUpdate() {
        val tokenizer = smallTokenizer()
        val firstPrompt = tokenizer.encode("Pergunta: capital do Pará. Resposta:")
        val firstAnswer = tokenizer.encode("Belém")
        val secondPrompt = tokenizer.encode("Pergunta: capital do Brasil. Resposta:")
        val secondAnswer = tokenizer.encode("Brasília")
        val requiredContextLength = maxOf(
            firstPrompt.size + firstAnswer.size - 1,
            secondPrompt.size + secondAnswer.size - 1
        )
        val config = smallConfig(tokenizer, depth = 2).copy(
            contextLength = maxOf(64, requiredContextLength)
        )
        val model = KellvynMultiBlockTransformer.create(config)
        val initial = model.parameterFingerprint()

        model.trainCompletionSequenceBatch(
            examples = listOf(
                firstPrompt to firstAnswer,
                secondPrompt to secondAnswer
            ),
            learningRate = 0.003f,
            weightDecay = 0.01f
        )

        assertEquals(1L, model.trainingSteps)
        assertTrue(initial != model.parameterFingerprint())
    }

    @Test
    fun causalMultiTokenLossMatchesTokenLossAndItsGradientsMatchFiniteDifferences() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val prompt = tokenizer.encode("Pergunta: diga B. Resposta:")
        val completion = tokenizer.encode("B azul")
        val context = prompt + completion.copyOfRange(0, completion.lastIndex)
        val positions = IntArray(completion.size) { prompt.lastIndex + it }

        val sequenceLoss = model.evaluateSequenceLoss(context, positions, completion)
        val tokenLoss = model.evaluateCompletionLoss(prompt, completion)
        assertEquals(tokenLoss, sequenceLoss, 1.0e-6)

        val check = model.checkSequenceGradients(
            contextTokenIds = context,
            targetPositions = positions,
            targetTokenIds = completion,
            epsilon = 0.01,
            maxCoordinatesPerGroup = 2
        )
        assertTrue(check.checkedParameters > 0)
        assertTrue("sequence gradient error=${check.maxRelativeError}", check.maxRelativeError < 0.06)
    }

    @Test
    fun causalSequenceEpochUsesOneAdamStepAndImprovesItsCompletionLoss() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer, depth = 2))
        val prompt = tokenizer.encode("Pergunta: diga B. Resposta:")
        val completion = tokenizer.encode("B")
        val before = model.evaluateCompletionLoss(prompt, completion)

        model.trainCompletionSequenceEpoch(
            promptTokenIds = prompt,
            completionTokenIds = completion,
            learningRate = 0.004f,
            weightDecay = 0.0f
        )

        val after = model.evaluateCompletionLoss(prompt, completion)
        assertEquals(1L, model.trainingSteps)
        assertTrue("sequence loss did not decrease: $before -> $after", after.isFinite() && after < before)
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

    @Test
    fun scheduledSamplingIsDeterministicAndChangesTheTrainingPrefix() {
        val tokenizer = smallTokenizer()
        val config = smallConfig(tokenizer, depth = 2).copy(contextLength = 64)
        val promptA = tokenizer.encode("Pergunta: responda B. Resposta:")
        val promptB = tokenizer.encode("Pergunta: diga a resposta. Resposta:")
        val completion = tokenizer.encode("A resposta é B!") +
            intArrayOf(requireNotNull(tokenizer.endOfSequenceTokenId))
        val examples = listOf(promptA to completion, promptB to completion)

        fun trained(probability: Float, seed: Long): KellvynMultiBlockTransformer {
            val model = KellvynMultiBlockTransformer.create(config)
            model.trainCompletionSequenceBatch(
                examples = examples,
                learningRate = 0.001f,
                weightDecay = 0.0f,
                scheduledSamplingProbability = probability,
                samplingSeed = seed
            )
            return model
        }

        val teacherA = trained(0.0f, 991L)
        val teacherB = trained(0.0f, 991L)
        assertEquals(teacherA.parameterFingerprint(), teacherB.parameterFingerprint())

        val sampledA = trained(0.5f, 991L)
        val sampledB = trained(0.5f, 991L)
        assertEquals(sampledA.parameterFingerprint(), sampledB.parameterFingerprint())
        assertNotEquals(teacherA.parameterFingerprint(), sampledA.parameterFingerprint())
        assertEquals(1L, sampledA.trainingSteps)
    }

    @Test(expected = IllegalArgumentException::class)
    fun scheduledSamplingRejectsProbabilitiesAboveItsSafetyBound() {
        val tokenizer = smallTokenizer()
        val model = KellvynMultiBlockTransformer.create(smallConfig(tokenizer))
        val prompt = tokenizer.encode("Pergunta: responda B. Resposta:")
        val completion = tokenizer.encode("B!") +
            intArrayOf(requireNotNull(tokenizer.endOfSequenceTokenId))
        model.trainCompletionSequenceBatch(
            examples = listOf(prompt to completion),
            scheduledSamplingProbability = 0.75f
        )
    }


    @Test
    fun scheduledSamplingIsDeterministicInTheRollingContextPath() {
        val tokenizer = smallTokenizer()
        val config = smallConfig(tokenizer, depth = 2)
        val prompt = tokenizer.encode("Oi")
        val completion = tokenizer.encode("Kellvyn aprende com atenção causal. ".repeat(20))
        assertTrue(prompt.size + completion.size - 1 > config.contextLength)

        fun trained(probability: Float, seed: Long): KellvynMultiBlockTransformer {
            val model = KellvynMultiBlockTransformer.create(config)
            model.trainCompletionSequenceEpoch(
                promptTokenIds = prompt,
                completionTokenIds = completion,
                learningRate = 0.001f,
                weightDecay = 0.0f,
                scheduledSamplingProbability = probability,
                samplingSeed = seed
            )
            return model
        }

        val teacherForced = trained(0.0f, 314L)
        val sampledA = trained(0.35f, 314L)
        val sampledB = trained(0.35f, 314L)
        assertEquals(completion.size.toLong(), sampledA.trainingSteps)
        assertEquals(sampledA.parameterFingerprint(), sampledB.parameterFingerprint())
        assertNotEquals(teacherForced.parameterFingerprint(), sampledA.parameterFingerprint())
    }


}
