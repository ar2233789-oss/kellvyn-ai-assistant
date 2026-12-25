package com.kellvyn.assistant.neural

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream

/**
 * Installs only a KN-004 checkpoint that clears the numeric quality gate.
 *
 * The CPU-heavy training pipeline always runs on Dispatchers.IO. The previous installed
 * bundle is untouched when training is cancelled or the quality gate rejects the result.
 * This controller does not fetch data, use a cloud model, create agents, or change the UI.
 */
internal class KellvynNeuralTrainingController(
    private val modelStore: KellvynNeuralModelStore
) {
    data class Outcome(
        val installed: Boolean,
        val qualityGate: KellvynMultiBlockTrainingQualityGate.Report,
        val trainingSteps: Long,
        val parameterFingerprint: String?,
        val detail: String,
        /** Original TEST examples are returned in memory for the next benchmark stage; never persisted here. */
        val heldOutTestExamples: List<KellvynInstructionTrainingExample> = emptyList()
    )

    data class CorpusOutcome(
        val audit: KellvynJsonlCorpusReader.Report,
        val training: Outcome?
    )

    data class IntentHeadOutcome(
        val installed: Boolean,
        val trainingExampleCount: Int,
        val validationExampleCount: Int,
        val reservedTestExampleCount: Int,
        val headFingerprint: String?,
        val trainingFingerprint: String?,
        val calibration: KellvynCharacterIntentCalibration?,
        val testExactMatchRate: Double = 0.0,
        val testAcceptedAccuracy: Double = 0.0,
        val testCoverage: Double = 0.0,
        val detail: String
    )

    /**
     * Performs a read-only local corpus audit. This method never allocates a model,
     * trains weights, changes the installed checkpoint, stores the source or closes input.
     * The caller may review the report and reopen the same file for an explicit training call.
     */
    suspend fun auditJsonl(
        input: InputStream,
        config: KellvynMultiBlockTrainingConfig = KellvynMultiBlockTrainingConfig(),
        samplingSeed: Long = config.seed,
        maxExamples: Int = 1_440,
        maxRetainedUtf8Bytes: Long = 480_000L,
        maxSourceUtf8Bytes: Long = 512L * 1024L * 1024L,
        maxLines: Long = 10_000_000L,
        minimumTrainExamples: Int = 100,
        minimumValidationExamples: Int = 20,
        minimumTestExamples: Int = KellvynNeuralBehaviorBenchmark.MINIMUM_EXAMPLES
    ): KellvynJsonlCorpusReader.Report = withContext(Dispatchers.IO) {
        val auditContext = currentCoroutineContext()
        KellvynJsonlCorpusReader.read(
            input = input,
            config = config,
            samplingSeed = samplingSeed,
            maxExamples = maxExamples,
            maxRetainedUtf8Bytes = maxRetainedUtf8Bytes,
            maxSourceUtf8Bytes = maxSourceUtf8Bytes,
            maxLines = maxLines,
            minimumTrainExamples = minimumTrainExamples,
            minimumValidationExamples = minimumValidationExamples,
            minimumTestExamples = minimumTestExamples,
            cancellationCheck = { auditContext.ensureActive() }
        ).report
    }

    /**
     * Audits a caller-owned local JSONL stream, then trains only its bounded safe sample.
     * The input stream is consumed but never closed here. No network access or corpus persistence
     * is performed; a rejected preflight returns without allocating the neural model.
     */
    suspend fun trainAndInstallFromJsonl(
        input: InputStream,
        expectedAudit: KellvynJsonlCorpusReader.Report,
        config: KellvynMultiBlockTrainingConfig = KellvynMultiBlockTrainingConfig(),
        createdAtMillis: Long = System.currentTimeMillis(),
        samplingSeed: Long = config.seed,
        maxExamples: Int = 1_440,
        maxRetainedUtf8Bytes: Long = 480_000L,
        maxSourceUtf8Bytes: Long = 512L * 1024L * 1024L,
        maxLines: Long = 10_000_000L,
        minimumTrainExamples: Int = 100,
        minimumValidationExamples: Int = 20,
        minimumTestExamples: Int = KellvynNeuralBehaviorBenchmark.MINIMUM_EXAMPLES
    ): CorpusOutcome = withContext(Dispatchers.IO) {
        val trainingContext = currentCoroutineContext()
        require(expectedAudit.sourceSha256.matches(Regex("[a-f0-9]{64}"))) {
            "O SHA-256 da auditoria anterior está inválido."
        }
        val selection = KellvynJsonlCorpusReader.read(
            input = input,
            config = config,
            samplingSeed = samplingSeed,
            maxExamples = maxExamples,
            maxRetainedUtf8Bytes = maxRetainedUtf8Bytes,
            maxSourceUtf8Bytes = maxSourceUtf8Bytes,
            maxLines = maxLines,
            minimumTrainExamples = minimumTrainExamples,
            minimumValidationExamples = minimumValidationExamples,
            minimumTestExamples = minimumTestExamples,
            cancellationCheck = { trainingContext.ensureActive() }
        )
        trainingContext.ensureActive()
        require(selection.report == expectedAudit) {
            "O arquivo ou parâmetros JSONL mudaram desde a auditoria; faça uma nova auditoria antes de treinar."
        }
        if (!selection.report.readyForTraining) {
            return@withContext CorpusOutcome(
                audit = selection.report,
                training = null
            )
        }
        val outcome = trainAndInstall(
            examples = selection.examples,
            config = config,
            createdAtMillis = createdAtMillis
        )
        CorpusOutcome(audit = selection.report, training = outcome)
    }

    /**
     * Trains only on TRAIN and calibrates abstention only on VALIDATION.
     * TEST is counted for split completeness but is never passed to the head or calibrator.
     * The Transformer bundle and its optimizer state are not modified by this operation.
     */
    suspend fun trainAndInstallCharacterIntentHead(
        examples: List<KellvynInstructionTrainingExample>,
        minimumAcceptedAccuracy: Double = 0.90,
        minimumCoverage: Double = 0.20
    ): IntentHeadOutcome = withContext(Dispatchers.IO) {
        val trainingContext = currentCoroutineContext()
        require(examples.size in 43..1_500)
        require(examples.map { it.id }.distinct().size == examples.size)
        val training = examples.filter { it.split == KellvynTrainingSplit.TRAIN }
        val validation = examples.filter { it.split == KellvynTrainingSplit.VALIDATION }
        val reservedTest = examples.filter { it.split == KellvynTrainingSplit.TEST }
        require(training.size >= 3) { "O cabeçalho precisa de pelo menos três exemplos TRAIN." }
        require(validation.size >= KellvynCharacterIntentCalibration.MINIMUM_VALIDATION_EXAMPLES) {
            "A calibração precisa de pelo menos vinte exemplos VALIDATION."
        }
        require(reservedTest.size >= KellvynNeuralBehaviorBenchmark.MINIMUM_EXAMPLES) {
            "A partição TEST precisa permanecer reservada e conter pelo menos vinte exemplos."
        }

        val head = KellvynCharacterIntentHead.train(
            examples = training,
            cancellationCheck = { trainingContext.ensureActive() }
        )
        trainingContext.ensureActive()
        val calibration = KellvynCharacterIntentCalibration.calibrate(
            head = head,
            validationExamples = validation,
            minimumAcceptedAccuracy = minimumAcceptedAccuracy,
            minimumCoverage = minimumCoverage
        )
        if (calibration == null) {
            return@withContext IntentHeadOutcome(
                installed = false,
                trainingExampleCount = training.size,
                validationExampleCount = validation.size,
                reservedTestExampleCount = reservedTest.size,
                headFingerprint = head.fingerprint,
                trainingFingerprint = head.trainingFingerprint,
                calibration = null,
                detail = "Cabeçalho treinado, mas VALIDATION não sustentou a precisão e cobertura mínimas; nada foi instalado."
            )
        }

        // TEST is read only: it cannot adjust the classifier or calibration threshold.
        // It is the final independent promotion gate for the restricted intent-only mode.
        val testResults = reservedTest.map { example ->
            trainingContext.ensureActive()
            val question = example.prompt
                .removePrefix("Pergunta: ")
                .removeSuffix(" Resposta:")
            val prediction = head.predict(question)
            prediction to (normalizeIntentText(prediction.answer) == normalizeIntentText(example.completion))
        }
        val testExactMatchRate = testResults.count { it.second }.toDouble() /
            testResults.size.toDouble()
        val acceptedTest = testResults.filter { calibration.accepts(it.first) }
        val testAcceptedAccuracy = if (acceptedTest.isEmpty()) 0.0 else
            acceptedTest.count { it.second }.toDouble() / acceptedTest.size.toDouble()
        val testCoverage = acceptedTest.size.toDouble() / testResults.size.toDouble()

        if (
            testExactMatchRate < MINIMUM_INTENT_TEST_EXACT_MATCH ||
            acceptedTest.isEmpty() ||
            testAcceptedAccuracy < MINIMUM_INTENT_TEST_ACCEPTED_ACCURACY ||
            testCoverage < MINIMUM_INTENT_TEST_COVERAGE
        ) {
            return@withContext IntentHeadOutcome(
                installed = false,
                trainingExampleCount = training.size,
                validationExampleCount = validation.size,
                reservedTestExampleCount = reservedTest.size,
                headFingerprint = head.fingerprint,
                trainingFingerprint = head.trainingFingerprint,
                calibration = calibration,
                testExactMatchRate = testExactMatchRate,
                testAcceptedAccuracy = testAcceptedAccuracy,
                testCoverage = testCoverage,
                detail = "TEST recusou o cabeçalho: exact=" +
                    "%.4f".format(java.util.Locale.US, testExactMatchRate) +
                    "; precisão aceita=" +
                    "%.4f".format(java.util.Locale.US, testAcceptedAccuracy) +
                    "; cobertura=" +
                    "%.4f".format(java.util.Locale.US, testCoverage) +
                    ". O bundle anterior foi preservado."
            )
        }

        trainingContext.ensureActive()
        val bundle = KellvynCharacterIntentBundle(head, calibration)
        modelStore.saveCharacterIntentBundle(bundle)
        IntentHeadOutcome(
            installed = true,
            trainingExampleCount = training.size,
            validationExampleCount = validation.size,
            reservedTestExampleCount = reservedTest.size,
            headFingerprint = head.fingerprint,
            trainingFingerprint = head.trainingFingerprint,
            calibration = calibration,
            testExactMatchRate = testExactMatchRate,
            testAcceptedAccuracy = testAcceptedAccuracy,
            testCoverage = testCoverage,
            detail = "Cabeçalho instalado após TRAIN, calibração VALIDATION e gate TEST independente."
        )
    }

    private fun normalizeIntentText(value: String): String =
        value.lowercase(java.util.Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    private companion object {
        const val MINIMUM_INTENT_TEST_EXACT_MATCH = 0.68
        const val MINIMUM_INTENT_TEST_ACCEPTED_ACCURACY = 0.80
        const val MINIMUM_INTENT_TEST_COVERAGE = 0.10
    }

    suspend fun trainAndInstall(
        examples: List<KellvynInstructionTrainingExample>,
        config: KellvynMultiBlockTrainingConfig = KellvynMultiBlockTrainingConfig(),
        createdAtMillis: Long = System.currentTimeMillis()
    ): Outcome = withContext(Dispatchers.IO) {
        val trainingContext = currentCoroutineContext()
        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = examples,
            config = config,
            createdAtMillis = createdAtMillis,
            cancellationCheck = { trainingContext.ensureActive() }
        )
        trainingContext.ensureActive()

        val quality = KellvynMultiBlockTrainingQualityGate.evaluate(trained.manifest)
        if (!quality.eligibleForProtocolBenchmark) {
            return@withContext Outcome(
                installed = false,
                qualityGate = quality,
                trainingSteps = trained.model.trainingSteps,
                parameterFingerprint = trained.model.parameterFingerprint(),
                detail = "Treino concluído, mas o checkpoint não foi instalado: " +
                    quality.reasons.joinToString(" ")
            )
        }

        // Cancellation is checked immediately before the atomic store commit.
        trainingContext.ensureActive()
        modelStore.saveMultiBlock(trained)
        Outcome(
            installed = true,
            qualityGate = quality,
            trainingSteps = trained.model.trainingSteps,
            parameterFingerprint = trained.model.parameterFingerprint(),
            detail = "Checkpoint KN-004 instalado. Próxima etapa: benchmark comportamental.",
            heldOutTestExamples = examples.filter { it.split == KellvynTrainingSplit.TEST }
        )
    }
}
