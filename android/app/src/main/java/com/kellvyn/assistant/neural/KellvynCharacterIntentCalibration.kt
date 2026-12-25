package com.kellvyn.assistant.neural

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.ceil

/**
 * A validation-only abstention threshold for the local KN-004 intent head.
 *
 * The threshold is selected from VALIDATION examples only. Low-margin predictions must
 * abstain so the open-ended Transformer path can handle them. TEST is never accepted here.
 */
internal data class KellvynCharacterIntentCalibration(
    val minimumMargin: Double,
    val validationSampleCount: Int,
    val validationAcceptedCount: Int,
    val validationCorrectCount: Int,
    val minimumAcceptedAccuracy: Double,
    val minimumCoverage: Double,
    val validationFingerprint: String
) {
    init {
        require(minimumMargin.isFinite() && minimumMargin >= 0.0)
        require(validationSampleCount in MINIMUM_VALIDATION_EXAMPLES..1_000)
        require(validationAcceptedCount in 1..validationSampleCount)
        require(validationCorrectCount in 0..validationAcceptedCount)
        require(minimumAcceptedAccuracy.isFinite() && minimumAcceptedAccuracy in 0.5..1.0)
        require(minimumCoverage.isFinite() && minimumCoverage in 0.05..1.0)
        require(validationFingerprint.matches(Regex("[a-f0-9]{64}")))
        require(validationAcceptedCount.toDouble() / validationSampleCount >= minimumCoverage)
        require(validationCorrectCount.toDouble() / validationAcceptedCount >= minimumAcceptedAccuracy)
    }

    val validationCoverage: Double
        get() = validationAcceptedCount.toDouble() / validationSampleCount.toDouble()

    val validationAcceptedAccuracy: Double
        get() = validationCorrectCount.toDouble() / validationAcceptedCount.toDouble()

    fun accepts(prediction: KellvynCharacterIntentHead.Prediction): Boolean =
        prediction.matchedFeatureCount >= MINIMUM_MATCHED_FEATURES &&
            prediction.featureCoverage >= MINIMUM_FEATURE_COVERAGE &&
            prediction.margin >= minimumMargin

    companion object {
        const val MINIMUM_VALIDATION_EXAMPLES = 20
        const val MINIMUM_MATCHED_FEATURES = 3
        const val MINIMUM_FEATURE_COVERAGE = 0.15

        /**
         * Selects the lowest margin threshold that satisfies both validation constraints,
         * which maximizes coverage among the observed candidate thresholds.
         * Returns null when validation cannot support the requested precision and coverage.
         */
        fun calibrate(
            head: KellvynCharacterIntentHead,
            validationExamples: List<KellvynInstructionTrainingExample>,
            minimumAcceptedAccuracy: Double = 0.90,
            minimumCoverage: Double = 0.20
        ): KellvynCharacterIntentCalibration? {
            require(validationExamples.size in MINIMUM_VALIDATION_EXAMPLES..1_000)
            require(validationExamples.all { it.split == KellvynTrainingSplit.VALIDATION }) {
                "A calibração do cabeçalho aceita somente exemplos VALIDATION."
            }
            require(validationExamples.map { it.id }.distinct().size == validationExamples.size)
            require(
                validationExamples.map { normalizeQuestion(it.prompt) }.distinct().size ==
                    validationExamples.size
            )
            require(minimumAcceptedAccuracy.isFinite() && minimumAcceptedAccuracy in 0.5..1.0)
            require(minimumCoverage.isFinite() && minimumCoverage in 0.05..1.0)

            val evaluated = validationExamples.map { example ->
                require(
                    example.prompt.isNotBlank() && example.completion.isNotBlank() &&
                        example.provenance.licenseId.isNotBlank() &&
                        example.provenance.sourceReference.isNotBlank() &&
                        example.provenance.rightsEvidence.isNotBlank()
                )
                require(
                    !KellvynTrainingInputGuard.containsSensitiveMaterial(example.id) &&
                        !KellvynTrainingInputGuard.containsSensitiveMaterial(example.prompt) &&
                        !KellvynTrainingInputGuard.containsSensitiveMaterial(example.completion)
                ) {
                    "A calibração recusou material sensível na partição VALIDATION."
                }
                val question = example.prompt
                    .removePrefix("Pergunta: ")
                    .removeSuffix(" Resposta:")
                val prediction = head.predict(question)
                Evaluated(
                    prediction = prediction,
                    correct = normalizeAnswer(prediction.answer) == normalizeAnswer(example.completion)
                )
            }

            val minimumAccepted = ceil(validationExamples.size * minimumCoverage).toInt()
            val eligible = evaluated.filter {
                it.prediction.matchedFeatureCount >= MINIMUM_MATCHED_FEATURES &&
                    it.prediction.featureCoverage >= MINIMUM_FEATURE_COVERAGE
            }
            val threshold = eligible
                .map { it.prediction.margin }
                .distinct()
                .sorted()
                .firstOrNull { candidate ->
                    val accepted = eligible.filter { it.prediction.margin >= candidate }
                    accepted.size >= minimumAccepted &&
                        accepted.count { it.correct }.toDouble() / accepted.size.toDouble() >=
                        minimumAcceptedAccuracy
                } ?: return null

            val accepted = eligible.filter { it.prediction.margin >= threshold }
            val fingerprint = fingerprintValidation(validationExamples)
            return KellvynCharacterIntentCalibration(
                minimumMargin = threshold,
                validationSampleCount = validationExamples.size,
                validationAcceptedCount = accepted.size,
                validationCorrectCount = accepted.count { it.correct },
                minimumAcceptedAccuracy = minimumAcceptedAccuracy,
                minimumCoverage = minimumCoverage,
                validationFingerprint = fingerprint
            )
        }

        private data class Evaluated(
            val prediction: KellvynCharacterIntentHead.Prediction,
            val correct: Boolean
        )

        private fun normalizeQuestion(value: String): String =
            value.lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
                .replace(Regex("\\s+"), " ")

        private fun normalizeAnswer(value: String): String =
            value.lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
                .replace(Regex("\\s+"), " ")

        private fun fingerprintValidation(
            examples: List<KellvynInstructionTrainingExample>
        ): String {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { output ->
                examples.sortedBy { it.id }.forEach { example ->
                    writeField(output, example.id, 80)
                    writeField(output, example.prompt, 8_000)
                    writeField(output, example.completion, 8_000)
                    writeField(output, example.provenance.permission.name, 64)
                    writeField(output, example.provenance.licenseId, 120)
                    writeField(output, example.provenance.sourceReference, 500)
                    writeField(output, example.provenance.rightsEvidence, 500)
                }
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(bytes.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        private fun writeField(output: DataOutputStream, value: String, maximumBytes: Int) {
            val encoded = value.toByteArray(StandardCharsets.UTF_8)
            require(encoded.size in 1..maximumBytes)
            output.writeInt(encoded.size)
            output.write(encoded)
        }
    }
}
