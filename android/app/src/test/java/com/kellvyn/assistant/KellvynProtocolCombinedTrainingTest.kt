package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynJsonlCorpusReader
import com.kellvyn.assistant.neural.KellvynMultiBlockTrainingConfig
import com.kellvyn.assistant.neural.KellvynMultiBlockTrainingPipeline
import com.kellvyn.assistant.neural.KellvynMultiBlockTrainingQualityGate
import com.kellvyn.assistant.neural.KellvynNeuralBehaviorBenchmark
import com.kellvyn.assistant.neural.KellvynTrainingSplit
import java.io.File
import java.io.FileInputStream
import kotlin.math.max
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Diagnostic-only joint training experiment. It never installs or replaces the active model.
 * Direct Q/A and KELLVYN/1 decisions share one tokenizer, one Transformer and one held-out split.
 */
class KellvynProtocolCombinedTrainingTest {
    @Test
    fun oneLocalTransformerLearnsDirectAnswersAndStructuredProtocolFromJointCorpus() {
        val path = System.getenv("KN004_JOINT_CORPUS_PATH")
        assumeTrue("O workflow precisa gerar o corpus conjunto.", !path.isNullOrBlank())
        val corpusFile = File(requireNotNull(path))
        assumeTrue("Corpus conjunto ausente: $corpusFile", corpusFile.isFile)

        // Full-capacity diagnostic: the former six-epoch profile exposed only 10,800
        // example presentations (1,800 TRAIN x 6). Match the proven seed-run update budget
        // while using the wider profile that led VALIDATION in the capacity sweep.
        val config = KellvynMultiBlockTrainingConfig(
            contextLength = 1_280,
            embeddingSize = 96,
            headCount = 4,
            feedForwardSize = 192,
            depth = 4,
            maxMerges = 48,
            epochsPerExample = 24,
            batchSize = 8,
            learningRate = 0.003f,
            weightDecay = 0.01f,
            maxTotalTrainingSteps = 3_000_000L,
            maxTrainingWorkingSetBytes = 256L * 1024L * 1024L,
            scheduledSamplingStartEpochFraction = 0.10f,
            scheduledSamplingMaxProbability = 0.30f
        )
        val selection = FileInputStream(corpusFile).use { input ->
            KellvynJsonlCorpusReader.read(
                input = input,
                config = config,
                maxExamples = 3_000,
                maxRetainedUtf8Bytes = 6_000_000L,
                minimumTrainExamples = 1_800,
                minimumValidationExamples = 320,
                minimumTestExamples = 640
            )
        }
        assertEquals(3_200L, selection.report.validRecords)
        assertEquals(0L, selection.report.malformedRecords)
        assertEquals(0L, selection.report.sensitiveRecords)
        assertTrue("A seleção conjunta não cabe nos limites: ${selection.report.reasons}",
            selection.report.readyForTraining)
        assertEquals(1_800, selection.report.selectedTrain)
        assertEquals(320, selection.report.selectedValidation)
        assertEquals(640, selection.report.selectedTest)

        val train = selection.examples.filter { it.split == KellvynTrainingSplit.TRAIN }
        val validation = selection.examples.filter { it.split == KellvynTrainingSplit.VALIDATION }
        val test = selection.examples.filter { it.split == KellvynTrainingSplit.TEST }
        assertEquals(1_800, train.size)
        assertEquals(320, validation.size)
        assertEquals(640, test.size)

        val protocolTrain = train.count { it.id.startsWith("kn004v4_protocol_") }
        val protocolValidation = validation.count { it.id.startsWith("kn004v4_protocol_") }
        val protocolTest = test.filter { it.id.startsWith("kn004v4_protocol_") }
        assertTrue("Exemplos de protocolo insuficientes no TRAIN: $protocolTrain", protocolTrain >= 300)
        assertEquals(80, protocolValidation)
        assertEquals(160, protocolTest.size)

        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = selection.examples,
            config = config,
            createdAtMillis = 1_800_000_930_001L
        )
        val numeric = KellvynMultiBlockTrainingQualityGate.evaluate(trained.manifest)
        assertEquals(
            0,
            selection.examples.count {
                trained.tokenizer.encode(it.prompt).size > trained.model.config.contextLength
            }
        )

        fun greedyCompletion(example: com.kellvyn.assistant.neural.KellvynInstructionTrainingExample): String {
            val prompt = trained.tokenizer.encode(example.prompt)
            require(prompt.size <= trained.model.config.contextLength) {
                "Prompt do benchmark foi truncado pelo contexto: ${example.id}"
            }
            val targetLength = trained.tokenizer.encode(example.completion).size
            val maximumTokens = max(32, targetLength + 32).coerceAtMost(1_024)
            val eos = requireNotNull(trained.tokenizer.endOfSequenceTokenId)
            val session = trained.model.newGenerationSession(prompt)
            val generated = ArrayList<Int>(maximumTokens)
            for (step in 0 until maximumTokens) {
                val probabilities = session.nextTokenProbabilities()
                var best = 0
                for (index in 1 until probabilities.size) {
                    if (probabilities[index] > probabilities[best]) best = index
                }
                if (best == eos) break
                generated += best
                session.appendToken(best)
            }
            return trained.tokenizer.decode(generated.toIntArray()).trim()
        }
        fun beamCompletion(
            example: com.kellvyn.assistant.neural.KellvynInstructionTrainingExample
        ): String {
            val prompt = trained.tokenizer.encode(example.prompt)
            require(prompt.size <= trained.model.config.contextLength) {
                "Prompt do benchmark de beam excedeu o contexto: ${example.id}"
            }
            val targetLength = trained.tokenizer.encode(example.completion).size
            val maximumTokens = max(32, targetLength + 32).coerceAtMost(1_024)
            val generated = trained.model.generateBeamSearch(
                prefixTokenIds = prompt,
                maxNewTokens = maximumTokens,
                endTokenId = requireNotNull(trained.tokenizer.endOfSequenceTokenId),
                beamWidth = 4,
                candidatesPerBeam = 8,
                lengthPenalty = 0.6
            )
            return trained.tokenizer.decode(generated).trim()
        }

        val modelFingerprint = trained.model.parameterFingerprint()
        val validationProbe =
            validation.filterNot { it.id.startsWith("kn004v4_protocol_") }
                .sortedBy { it.id }
                .take(40) +
            validation.filter { it.id.startsWith("kn004v4_protocol_") }
                .sortedBy { it.id }
                .take(40)

        fun normalizeValidationText(value: String): String =
            value.lowercase()
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
                .replace(Regex("\\s+"), " ")

        fun validationTokenF1(actual: String, expected: String): Double {
            val actualTokens = normalizeValidationText(actual).split(' ').filter { it.isNotBlank() }
            val expectedTokens = normalizeValidationText(expected).split(' ').filter { it.isNotBlank() }
            if (actualTokens.isEmpty() || expectedTokens.isEmpty()) return 0.0
            val remaining = expectedTokens.toMutableList()
            var overlap = 0
            for (token in actualTokens) {
                val index = remaining.indexOf(token)
                if (index >= 0) {
                    overlap++
                    remaining.removeAt(index)
                }
            }
            if (overlap == 0) return 0.0
            val precision = overlap.toDouble() / actualTokens.size
            val recall = overlap.toDouble() / expectedTokens.size
            return 2.0 * precision * recall / (precision + recall)
        }

        fun scoreOnValidation(
            generate: (com.kellvyn.assistant.neural.KellvynInstructionTrainingExample) -> String
        ): Pair<Double, Double> {
            require(validationProbe.size >= 20)
            var exactMatches = 0
            var f1Total = 0.0
            validationProbe.forEach { example ->
                val expected = normalizeValidationText(example.completion)
                val actual = normalizeValidationText(generate(example))
                if (actual == expected) exactMatches++
                f1Total += validationTokenF1(actual, expected)
            }
            return exactMatches.toDouble() / validationProbe.size to
                f1Total / validationProbe.size
        }

        // Hyperparameters/decoder are selected with VALIDATION only. TEST is untouched until
        // exactly one decoder has been selected, preventing test-set tuning.
        val (greedyValidationExact, greedyValidationF1) =
            scoreOnValidation(::greedyCompletion)
        val (beamValidationExact, beamValidationF1) =
            scoreOnValidation(::beamCompletion)
        val useBeamDecoder =
            beamValidationExact > greedyValidationExact &&
                beamValidationF1 >= greedyValidationF1
        println(
            "KN004_DECODER_VALIDATION " +
                "samples=${validationProbe.size}; selected=${if (useBeamDecoder) "beam4-top8" else "greedy"}; " +
                "greedyExact=$greedyValidationExact; greedyF1=$greedyValidationF1; " +
                "beamExact=$beamValidationExact; beamF1=$beamValidationF1"
        )

        val generatedById = linkedMapOf<String, String>()
        val behavior = KellvynNeuralBehaviorBenchmark.evaluate(
            modelFingerprint = modelFingerprint,
            examples = test
        ) { example ->
            (if (useBeamDecoder) beamCompletion(example) else greedyCompletion(example))
                .also { generatedById[example.id] = it }
        }
        // Keep one generation pass and break down TEST metrics by task family. This shows
        // whether the common Transformer learns natural-language FINALs and protocol decisions
        // equally well, without changing or weakening the aggregate gate.
        val directTest = test.filterNot { it.id.startsWith("kn004v4_protocol_") }
        val directBehavior = KellvynNeuralBehaviorBenchmark.evaluate(
            modelFingerprint = modelFingerprint,
            examples = directTest
        ) { generatedById.getValue(it.id) }
        val protocolBehavior = KellvynNeuralBehaviorBenchmark.evaluate(
            modelFingerprint = modelFingerprint,
            examples = protocolTest
        ) { generatedById.getValue(it.id) }

        val protocolGeneratedById = protocolTest.associate { example ->
            example.id to generatedById.getValue(example.id)
        }
        val protocolGate = KellvynProtocolBehaviorGate.evaluate(
            examples = protocolTest,
            generatedById = protocolGeneratedById,
            tools = protocolRegistry(),
            nowMillis = 1_800_000_930_001L
        )
        val parsedProtocol = protocolGate.parsedCount
        val rejectedProtocol = protocolTest.size - parsedProtocol
        val correctProtocolType = protocolGate.validDecisionCount
        val protocolParseRate = protocolGate.parseRate
        val protocolTypeAccuracy = protocolGate.validDecisionRate

        println(
            "KN004_JOINT_TRAINING_METRICS " +
                "records=${selection.report.validRecords}; train=${train.size}; " +
                "validation=${validation.size}; test=${test.size}; " +
                "protocolTrain=$protocolTrain; protocolValidation=$protocolValidation; " +
                "protocolTest=${protocolTest.size}; epochs=${config.epochsPerExample}; " +
                "embedding=${config.embeddingSize}; feedForward=${config.feedForwardSize}; " +
                "scheduledSamplingMax=${config.scheduledSamplingMaxProbability}; " +
                "decoder=${if (useBeamDecoder) "beam4-top8" else "greedy"}; " +
                "steps=${trained.model.trainingSteps}; " +
                "numericGate=${numeric.eligibleForProtocolBenchmark}; " +
                "exact=${behavior.exactMatchRate}; tokenF1=${behavior.meanTokenF1}; " +
                "directExact=${directBehavior.exactMatchRate}; directF1=${directBehavior.meanTokenF1}; " +
                "protocolExact=${protocolBehavior.exactMatchRate}; protocolF1=${protocolBehavior.meanTokenF1}; " +
                "protocolParsed=$parsedProtocol; protocolRejected=$rejectedProtocol; " +
                "protocolParseRate=$protocolParseRate; protocolTypeAccuracy=$protocolTypeAccuracy; " +
                "fingerprint=${behavior.modelFingerprint}"
        )

        assertTrue("Gate numérico: ${numeric.reasons}", numeric.eligibleForProtocolBenchmark)
        assertTrue(
            "Gate comportamental conjunto: ${behavior.reasons}; " +
                "exact=${behavior.exactMatchRate}; F1=${behavior.meanTokenF1}",
            behavior.eligibleForIntegrationReview
        )
        assertTrue(
            "Gate de protocolo idêntico ao runtime: ${protocolGate.reasons}; " +
                "parse=${protocolGate.parseRate}; valid=${protocolGate.validDecisionRate}",
            protocolGate.eligible
        )
    }

    /** All tools are inert stubs: the diagnostic tests decisions, never executes tools. */
    private fun protocolRegistry() = KellvynToolRegistry(
        listOf(
            protocolTool("code_find_symbols", setOf("project_id", "query")),
            protocolTool("code_find_references", setOf("identifier", "project_id")),
            protocolTool("code_file_outline", setOf("path", "project_id")),
            protocolTool("workspace_list_files", setOf("project_id")),
            protocolTool("workspace_list_projects", emptySet()),
            protocolTool("workspace_read_file", setOf("path", "project_id")),
            protocolTool("automation_queue_status", emptySet()),
            protocolTool("automation_task_status", setOf("task_id")),
            protocolTool("device_resource_snapshot", emptySet()),
            protocolTool("memory_search", setOf("query", "limit")),
            protocolTool("artifact_store_status", emptySet()),
            protocolTool("artifact_list_task", setOf("task_id")),
            protocolTool("artifact_verify", setOf("artifact_id")),
            protocolTool("studio_capability_inventory", emptySet()),
            protocolTool(
                name = "vector_render_artwork",
                requiredArguments = setOf("task_id", "design_json"),
                risk = KellvynToolRisk.ARTIFACT_CREATE,
                capabilities = setOf(
                    KellvynStudioCapability.VECTOR_GRAPHICS,
                    KellvynStudioCapability.ARTIFACT_STORAGE,
                    KellvynStudioCapability.DOWNLOAD_EXPORT
                ),
                argumentSchemas = listOf(
                    KellvynToolArgumentSchema(
                        "task_id", KellvynToolArgumentType.TEXT, maxLength = 96,
                        pattern = "^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$"
                    ),
                    KellvynToolArgumentSchema(
                        "design_json", KellvynToolArgumentType.TEXT, maxLength = 4_000
                    )
                )
            )
        )
    )

    private fun protocolTool(
        name: String,
        requiredArguments: Set<String>,
        risk: KellvynToolRisk = KellvynToolRisk.READ_ONLY,
        capabilities: Set<KellvynStudioCapability> = emptySet(),
        argumentSchemas: List<KellvynToolArgumentSchema> = emptyList()
    ) = object : KellvynAgentTool {
        override val spec = KellvynToolSpec(
            name = name,
            description = "Ferramenta protocolada inerte do diagnóstico: $name",
            requiredArguments = requiredArguments,
            risk = risk,
            capabilities = capabilities,
            argumentSchemas = argumentSchemas
        )

        override suspend fun execute(arguments: Map<String, String>) =
            KellvynToolResult(
                success = false,
                content = "Stub inerte; nenhuma ferramenta é executada durante o diagnóstico."
            )
    }
}
