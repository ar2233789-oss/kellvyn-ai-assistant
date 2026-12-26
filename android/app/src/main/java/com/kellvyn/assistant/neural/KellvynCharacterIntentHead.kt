package com.kellvyn.assistant.neural

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.Random
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Small, fully local character n-gram intent head for the KN-004 core.
 *
 * This is a learned routing head, not an agent, provider, network service, or substitute
 * checkpoint for the decoder-only Transformer. It is trained only from TRAIN examples.
 * The caller can abstain on a low score margin and leave open-ended requests to the
 * Transformer. Its output classes are the original TRAIN completions, not TEST labels.
 */
internal class KellvynCharacterIntentHead private constructor(
    private val vocabulary: List<String>,
    private val idf: FloatArray,
    private val classes: List<AnswerClass>,
    private val weights: Array<FloatArray>,
    private val minNgram: Int,
    private val maxNgram: Int,
    val fingerprint: String,
    val trainingFingerprint: String,
    internal val minimumAcceptedMargin: Double?,
    val validationAcceptedExamples: Int,
    val validationCoverage: Double,
    val validationAcceptedAccuracy: Double,
    val heldOutTestExactAccuracy: Double
) {
    val approvedForRouting: Boolean
        get() = minimumAcceptedMargin?.isFinite() == true &&
            validationAcceptedExamples >= MIN_CALIBRATION_EXAMPLES &&
            validationCoverage > 0.0 && validationCoverage <= 1.0 &&
            validationAcceptedAccuracy >= TARGET_VALIDATION_ACCURACY &&
            heldOutTestExactAccuracy >= MINIMUM_TEST_EXACT_ACCURACY

    private val vocabularyIndices: Map<String, Int> =
        vocabulary.withIndex().associate { it.value to it.index }

    /** Number of persisted lexical features, exposed for deterministic diagnostics. */
    internal val wordFeatureCount: Int
        get() = vocabulary.count { it.startsWith(WORD_FEATURE_PREFIX) }
    internal data class Prediction(
        val answer: String,
        val margin: Double,
        val classIndex: Int
    )

    internal data class Calibration(
        val minimumMargin: Double,
        val acceptedExamples: Int,
        val validationCoverage: Double,
        val validationAcceptedAccuracy: Double
    ) {
        val isUsable: Boolean
            get() = minimumMargin.isFinite() && acceptedExamples >= MIN_CALIBRATION_EXAMPLES &&
                validationAcceptedAccuracy >= TARGET_VALIDATION_ACCURACY
    }

    internal data class Config(
        val minNgram: Int = 2,
        val maxNgram: Int = 4,
        val regularizationC: Double = 0.1,
        val maximumSweeps: Int = 120,
        val stoppingTolerance: Double = 0.001,
        val seed: Long = 7L,
        val wordFeatureWeight: Double = 1.0
    ) {
        init {
            require(minNgram in 2..4)
            require(maxNgram in minNgram..5)
            require(regularizationC.isFinite() && regularizationC in 0.001..10.0)
            require(maximumSweeps in 1..500)
            require(stoppingTolerance.isFinite() && stoppingTolerance in 0.00001..0.1)
            require(wordFeatureWeight.isFinite() && wordFeatureWeight in 0.25..4.0)
        }
    }

    private data class AnswerClass(
        val normalized: String,
        val answer: String
    )

    private data class SparseVector(
        val indices: IntArray,
        val values: DoubleArray,
        val squaredNorm: Double
    )

    init {
        require(vocabulary.isNotEmpty())
        require(vocabulary.size == idf.size)
        require(classes.size >= 2)
        require(weights.size == classes.size)
        require(weights.all { it.size == vocabulary.size + 1 })
        require(fingerprint.matches(Regex("[a-f0-9]{64}")))
    }

    /** Margin is the top score minus the runner-up; low margins can be routed to the Transformer. */
    fun predict(question: String): Prediction {
        require(question.isNotBlank())
        val vector = encodeFeatures(question)
        val scores = DoubleArray(classes.size)
        for (classIndex in classes.indices) {
            val row = weights[classIndex]
            var score = row.last().toDouble()
            for (index in vector.indices.indices) {
                score += row[vector.indices[index]].toDouble() * vector.values[index]
            }
            scores[classIndex] = score
        }
        var bestIndex = 0
        var secondIndex = if (classes.size > 1) 1 else 0
        if (scores[secondIndex] > scores[bestIndex]) {
            val swap = bestIndex
            bestIndex = secondIndex
            secondIndex = swap
        }
        for (index in 2 until scores.size) {
            if (scores[index] > scores[bestIndex]) {
                secondIndex = bestIndex
                bestIndex = index
            } else if (scores[index] > scores[secondIndex]) {
                secondIndex = index
            }
        }
        return Prediction(
            answer = classes[bestIndex].answer,
            margin = scores[bestIndex] - scores[secondIndex],
            classIndex = bestIndex
        )
    }

    /**
     * Select an abstention threshold using VALIDATION only. The lowest threshold meeting
     * the target accepted accuracy maximizes coverage without looking at TEST.
     */
    fun calibrate(
        validationExamples: List<KellvynInstructionTrainingExample>,
        targetAcceptedAccuracy: Double = TARGET_VALIDATION_ACCURACY,
        minimumAcceptedExamples: Int = MIN_CALIBRATION_EXAMPLES
    ): Calibration {
        require(validationExamples.isNotEmpty())
        require(validationExamples.all { it.split == KellvynTrainingSplit.VALIDATION }) {
            "A calibração do cabeçalho aceita somente exemplos VALIDATION."
        }
        require(targetAcceptedAccuracy.isFinite() && targetAcceptedAccuracy in 0.5..1.0)
        require(minimumAcceptedExamples in 1..validationExamples.size)

        val results = validationExamples.map { example ->
            val prediction = predict(example.prompt)
            prediction to (
                normalizeAnswer(prediction.answer) == normalizeAnswer(example.completion)
            )
        }
        val threshold = results.map { it.first.margin }
            .distinct()
            .sorted()
            .firstOrNull { candidate ->
                val accepted = results.filter { it.first.margin >= candidate }
                accepted.size >= minimumAcceptedExamples &&
                    accepted.count { it.second }.toDouble() / accepted.size.toDouble() >=
                    targetAcceptedAccuracy
            }
        val accepted = threshold?.let { value ->
            results.filter { it.first.margin >= value }
        }.orEmpty()
        return Calibration(
            minimumMargin = threshold ?: Double.POSITIVE_INFINITY,
            acceptedExamples = accepted.size,
            validationCoverage = accepted.size.toDouble() / results.size.toDouble(),
            validationAcceptedAccuracy = if (accepted.isEmpty()) 0.0 else
                accepted.count { it.second }.toDouble() / accepted.size.toDouble()
        )
    }

    fun predictIfConfident(question: String, minimumMargin: Double): Prediction? {
        require(!minimumMargin.isNaN() && minimumMargin >= 0.0)
        val prediction = predict(question)
        return prediction.takeIf { it.margin >= minimumMargin }
    }

    fun predictApproved(question: String): Prediction? {
        if (!approvedForRouting) return null
        return predictIfConfident(question, requireNotNull(minimumAcceptedMargin))
    }

    fun withBehaviorApproval(
        calibration: Calibration,
        testExactAccuracy: Double
    ): KellvynCharacterIntentHead {
        require(calibration.isUsable) {
            "A calibração VALIDATION não atingiu 90% de acurácia com pelo menos cinco amostras."
        }
        require(testExactAccuracy.isFinite() && testExactAccuracy >= MINIMUM_TEST_EXACT_ACCURACY && testExactAccuracy <= 1.0) {
            "O cabeçalho não atingiu 68% de correspondência exata no TEST."
        }
        return KellvynCharacterIntentHead(
            vocabulary = vocabulary,
            idf = idf.copyOf(),
            classes = classes.toList(),
            weights = Array(weights.size) { weights[it].copyOf() },
            minNgram = minNgram,
            maxNgram = maxNgram,
            fingerprint = fingerprint,
            trainingFingerprint = trainingFingerprint,
            minimumAcceptedMargin = calibration.minimumMargin,
            validationAcceptedExamples = calibration.acceptedExamples,
            validationCoverage = calibration.validationCoverage,
            validationAcceptedAccuracy = calibration.validationAcceptedAccuracy,
            heldOutTestExactAccuracy = testExactAccuracy
        )
    }

    internal fun matchesTrainingManifest(entries: List<KellvynTrainingManifestEntry>): Boolean =
        trainingFingerprint == trainingFingerprintFromManifest(entries)

    /** Writes a bounded, checksummed local-only head checkpoint. */
    fun writeCheckpoint(output: OutputStream) {
        require(fingerprint.matches(Regex("[a-f0-9]{64}")))
        require(trainingFingerprint.matches(Regex("[a-f0-9]{64}")))
        require(validationAcceptedExamples in 0..MAX_CALIBRATION_EXAMPLES)
        require(validationCoverage in 0.0..1.0)
        require(validationAcceptedAccuracy in 0.0..1.0)
        require(heldOutTestExactAccuracy in 0.0..1.0)
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use { data ->
            data.writeInt(HEAD_MAGIC)
            data.writeInt(HEAD_VERSION)
            data.writeInt(minNgram)
            data.writeInt(maxNgram)
            writeHeadString(data, fingerprint, 64)
            writeHeadString(data, trainingFingerprint, 64)
            data.writeBoolean(minimumAcceptedMargin != null)
            minimumAcceptedMargin?.let(data::writeDouble)
            data.writeInt(validationAcceptedExamples)
            data.writeDouble(validationCoverage)
            data.writeDouble(validationAcceptedAccuracy)
            data.writeDouble(heldOutTestExactAccuracy)
            data.writeInt(vocabulary.size)
            vocabulary.forEach { writeHeadString(data, it, 32) }
            idf.forEach(data::writeFloat)
            data.writeInt(classes.size)
            classes.forEach { answer ->
                writeHeadString(data, answer.normalized, 8_000)
                writeHeadString(data, answer.answer, 8_000)
            }
            data.writeInt(weights.size)
            weights.forEach { row ->
                data.writeInt(row.size)
                row.forEach(data::writeFloat)
            }
        }
        val bytes = payload.toByteArray()
        require(bytes.size in 1..(MAX_HEAD_BYTES - HEAD_CHECKSUM_BYTES))
        output.write(bytes)
        output.write(MessageDigest.getInstance("SHA-256").digest(bytes))
        output.flush()
    }

    private fun encodeFeatures(text: String): SparseVector {
        val counts = hybridFeatureCounts(text, minNgram, maxNgram)
        val activeIndices = ArrayList<Int>(counts.size)
        val featureValues = ArrayList<Double>(counts.size)
        var squaredNorm = 0.0
        for ((ngram, count) in counts) {
            val featureIndex = vocabularyIndices[ngram] ?: continue
            val termFrequency = 1.0 + ln(count.toDouble())
            val value = termFrequency * idf[featureIndex].toDouble()
            if (value == 0.0) continue
            activeIndices += featureIndex
            featureValues += value
            squaredNorm += value * value
        }
        if (squaredNorm <= 0.0) {
            return SparseVector(IntArray(0), DoubleArray(0), 0.0)
        }
        val inverseNorm = 1.0 / sqrt(squaredNorm)
        return SparseVector(
            activeIndices.toIntArray(),
            DoubleArray(featureValues.size) { featureValues[it] * inverseNorm },
            1.0
        )
    }

    companion object {
        private const val MAX_TRAINING_EXAMPLES = 2_000
        private const val MAX_FEATURES = 40_000
        private const val MAX_FEATURE_NAME_BYTES = 32
        private const val WORD_FEATURE_PREFIX = "\u0001w"
        private const val MAX_QUESTION_BYTES = 8_000
        private const val MIN_CALIBRATION_EXAMPLES = 12
        private const val TARGET_VALIDATION_ACCURACY = 0.90
        private const val MINIMUM_TEST_EXACT_ACCURACY = 0.68
        private const val HEAD_MAGIC = 0x4B4E4844 // "KNHD"
        private const val HEAD_VERSION = 2
        private const val HEAD_CHECKSUM_BYTES = 32
        private const val MAX_CALIBRATION_EXAMPLES = 10_000
        private const val MAX_HEAD_BYTES = 32 * 1024 * 1024

        /**
         * Train a one-vs-rest L2-regularized linear hinge head using deterministic dual
         * coordinate descent. The reader's TEST and VALIDATION examples are never accepted.
         */
        fun train(
            examples: List<KellvynInstructionTrainingExample>,
            config: Config = Config(),
            cancellationCheck: () -> Unit = {}
        ): KellvynCharacterIntentHead {
            require(examples.size in 3..MAX_TRAINING_EXAMPLES)
            require(examples.all { it.split == KellvynTrainingSplit.TRAIN }) {
                "O cabeçalho de intenção aceita somente exemplos TRAIN."
            }
            require(examples.map { normalizeQuestion(it.prompt) }.distinct().size == examples.size) {
                "O treino do cabeçalho contém prompts duplicados."
            }

            val preparedCounts = ArrayList<Map<String, Int>>(examples.size)
            val documentFrequency = HashMap<String, Int>()
            var totalQuestionBytes = 0L
            for ((index, example) in examples.withIndex()) {
                cancellationCheck()
                require(
                    !KellvynTrainingInputGuard.containsSensitiveMaterial(example.id) &&
                        !KellvynTrainingInputGuard.containsSensitiveMaterial(example.prompt) &&
                        !KellvynTrainingInputGuard.containsSensitiveMaterial(example.completion)
                ) {
                    "O cabeçalho de intenção recusou material sensível no corpus."
                }
                val byteCount = example.prompt.toByteArray(StandardCharsets.UTF_8).size
                require(byteCount in 1..MAX_QUESTION_BYTES)
                totalQuestionBytes += byteCount.toLong()
                require(totalQuestionBytes <= 1_000_000L)
                val counts = hybridFeatureCounts(
                    example.prompt,
                    config.minNgram,
                    config.maxNgram
                )
                require(counts.isNotEmpty()) { "O exemplo não contém n-gramas válidos." }
                preparedCounts += counts
                for (feature in counts.keys) {
                    documentFrequency[feature] = (documentFrequency[feature] ?: 0) + 1
                }
                if (index and 31 == 0) cancellationCheck()
            }

            val vocabulary = documentFrequency.keys.sorted()
            require(vocabulary.isNotEmpty() && vocabulary.size <= MAX_FEATURES) {
                "O vocabulário híbrido excedeu o limite do cabeçalho KN-004."
            }
            val featureIndices = HashMap<String, Int>(vocabulary.size)
            vocabulary.forEachIndexed { index, feature -> featureIndices[feature] = index }
            val idf = FloatArray(vocabulary.size) { featureIndex ->
                val documentCount = documentFrequency.getValue(vocabulary[featureIndex])
                (ln(
                    (1.0 + examples.size.toDouble()) /
                        (1.0 + documentCount.toDouble())
                ) + 1.0).toFloat()
            }
            // Apply lexical weighting during TRAIN, before vectorization and fitting.
            // Character n-gram IDF remains unchanged; adjusted IDF is persisted and fingerprinted.
            if (config.wordFeatureWeight != 1.0) {
                vocabulary.forEachIndexed { index, feature ->
                    if (feature.startsWith(WORD_FEATURE_PREFIX)) {
                        idf[index] = (idf[index].toDouble() * config.wordFeatureWeight).toFloat()
                    }
                }
            }

            val vectors = preparedCounts.map { counts ->
                vectorize(counts, featureIndices, idf)
            }
            val answersByNormalized = examples
                .map { it.completion.trim() }
                .distinctBy(::normalizeAnswer)
                .map { AnswerClass(normalizeAnswer(it), it) }
                .sortedBy { it.normalized }
            require(answersByNormalized.size in 2..256)
            val answerIndex = answersByNormalized.withIndex()
                .associate { it.value.normalized to it.index }
            val labels = IntArray(examples.size) { index ->
                answerIndex.getValue(normalizeAnswer(examples[index].completion))
            }

            val trainedWeights = Array(answersByNormalized.size) { classIndex ->
                cancellationCheck()
                trainOneVsRest(
                    vectors = vectors,
                    labels = labels,
                    classIndex = classIndex,
                    featureCount = vocabulary.size,
                    config = config,
                    cancellationCheck = cancellationCheck
                )
            }
            cancellationCheck()
            val storedWeights = Array(trainedWeights.size) { classIndex ->
                FloatArray(vocabulary.size + 1) { featureIndex ->
                    trainedWeights[classIndex][featureIndex].toFloat()
                }
            }
            require(storedWeights.all { row -> row.all(Float::isFinite) })
            val fingerprint = fingerprint(vocabulary, idf, answersByNormalized, storedWeights)
            return KellvynCharacterIntentHead(
                vocabulary = vocabulary,
                idf = idf,
                classes = answersByNormalized,
                weights = storedWeights,
                minNgram = config.minNgram,
                maxNgram = config.maxNgram,
                fingerprint = fingerprint,
                trainingFingerprint = trainingFingerprintFromExamples(examples),
                minimumAcceptedMargin = null,
                validationAcceptedExamples = 0,
                validationCoverage = 0.0,
                validationAcceptedAccuracy = 0.0,
                heldOutTestExactAccuracy = 0.0
            )
        }

        fun readCheckpoint(input: InputStream): KellvynCharacterIntentHead {
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8_192)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                if (count == 0) continue
                require(buffer.size() <= MAX_HEAD_BYTES - count) {
                    "O cabeçalho KN-004 excedeu o limite de bytes."
                }
                buffer.write(chunk, 0, count)
            }
            val bytes = buffer.toByteArray()
            require(bytes.size in (HEAD_CHECKSUM_BYTES + 32)..MAX_HEAD_BYTES) {
                "O pacote do cabeçalho KN-004 está vazio, truncado ou acima do limite."
            }
            val payloadSize = bytes.size - HEAD_CHECKSUM_BYTES
            val expectedDigest = MessageDigest.getInstance("SHA-256")
                .digest(bytes.copyOfRange(0, payloadSize))
            val storedDigest = bytes.copyOfRange(payloadSize, bytes.size)
            require(MessageDigest.isEqual(expectedDigest, storedDigest)) {
                "A integridade do cabeçalho KN-004 não confere."
            }

            val data = DataInputStream(ByteArrayInputStream(bytes, 0, payloadSize))
            require(data.readInt() == HEAD_MAGIC) { "O pacote não pertence ao cabeçalho KN-004." }
            require(data.readInt() == HEAD_VERSION) { "Versão do cabeçalho KN-004 não suportada." }
            val minNgram = data.readInt()
            val maxNgram = data.readInt()
            require(minNgram in 2..4 && maxNgram in minNgram..5)
            val storedFingerprint = readHeadString(data, 64)
            val trainingFingerprint = readHeadString(data, 64)
            require(storedFingerprint.matches(Regex("[a-f0-9]{64}")))
            require(trainingFingerprint.matches(Regex("[a-f0-9]{64}")))
            val hasCalibration = data.readBoolean()
            val minimumMargin = if (hasCalibration) data.readDouble() else null
            require(minimumMargin == null || minimumMargin.isFinite() && minimumMargin >= 0.0)
            val validationAcceptedExamples = data.readInt()
            require(validationAcceptedExamples in 0..MAX_CALIBRATION_EXAMPLES)
            val validationCoverage = data.readDouble()
            val validationAccuracy = data.readDouble()
            val testAccuracy = data.readDouble()
            require(validationCoverage.isFinite() && validationCoverage in 0.0..1.0)
            require(validationAccuracy.isFinite() && validationAccuracy in 0.0..1.0)
            require(testAccuracy.isFinite() && testAccuracy in 0.0..1.0)

            val vocabularySize = data.readInt()
            require(vocabularySize in 1..MAX_FEATURES)
            val vocabulary = List(vocabularySize) { readHeadString(data, 32) }
            require(vocabulary.distinct().size == vocabulary.size)
            val idf = FloatArray(vocabularySize) { data.readFloat() }
            require(idf.all { it.isFinite() && it > 0.0f })
            val classCount = data.readInt()
            require(classCount in 2..256)
        val classes = List(classCount) {
                AnswerClass(
                    normalized = readHeadString(data, 8_000),
                    answer = readHeadString(data, 8_000)
                )
            }
            require(classes.map { it.normalized }.distinct().size == classes.size)
            val rowCount = data.readInt()
            require(rowCount == classCount)
            val weights = Array(rowCount) {
                val rowSize = data.readInt()
                require(rowSize == vocabularySize + 1)
                FloatArray(rowSize) { data.readFloat() }
            }
            require(weights.all { row -> row.all(Float::isFinite) })
            require(data.available() == 0) { "O pacote do cabeçalho KN-004 contém campos extras." }

            val calculatedFingerprint = fingerprint(vocabulary, idf, classes, weights)
            require(calculatedFingerprint == storedFingerprint) {
                "A impressão digital interna do cabeçalho KN-004 não confere."
            }
            return KellvynCharacterIntentHead(
                vocabulary = vocabulary,
                idf = idf,
                classes = classes,
                weights = weights,
                minNgram = minNgram,
                maxNgram = maxNgram,
                fingerprint = storedFingerprint,
                trainingFingerprint = trainingFingerprint,
                minimumAcceptedMargin = minimumMargin,
                validationAcceptedExamples = validationAcceptedExamples,
                validationCoverage = validationCoverage,
                validationAcceptedAccuracy = validationAccuracy,
                heldOutTestExactAccuracy = testAccuracy
            )
        }

        private fun writeHeadString(data: DataOutputStream, value: String, maximum: Int) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            require(bytes.isNotEmpty() && bytes.size <= maximum)
            data.writeInt(bytes.size)
            data.write(bytes)
        }

        private fun readHeadString(data: DataInputStream, maximum: Int): String {
            val size = data.readInt()
            require(size in 1..maximum)
            val bytes = ByteArray(size)
            data.readFully(bytes)
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString()
        }

        internal fun trainingFingerprintFromManifest(
            entries: List<KellvynTrainingManifestEntry>
        ): String {
            val training = entries.filter { it.split == KellvynTrainingSplit.TRAIN }
            require(training.isNotEmpty())
            return fingerprintTrainingRows(training.map { it.id to it.contentSha256 })
        }

        private fun trainingFingerprintFromExamples(
            examples: List<KellvynInstructionTrainingExample>
        ): String {
            require(examples.isNotEmpty() && examples.all { it.split == KellvynTrainingSplit.TRAIN })
            val rows = examples.map { example ->
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest((example.prompt + "\u0000" + example.completion).toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                example.id to digest
            }
            return fingerprintTrainingRows(rows)
        }

        private fun fingerprintTrainingRows(rows: List<Pair<String, String>>): String {
            val buffer = ByteArrayOutputStream()
            DataOutputStream(buffer).use { output ->
                val sorted = rows.sortedBy { it.first }
                output.writeInt(sorted.size)
                sorted.forEach { (id, digest) ->
                    output.writeUTF(id)
                    output.writeUTF(digest)
                }
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(buffer.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        private fun trainOneVsRest(
            vectors: List<SparseVector>,
            labels: IntArray,
            classIndex: Int,
            featureCount: Int,
            config: Config,
            cancellationCheck: () -> Unit
        ): DoubleArray {
            require(featureCount > 0 && vectors.all { it.indices.isNotEmpty() })
            val documentCount = vectors.size
            val regularizer = 1.0 / (2.0 * config.regularizationC)
            val weights = DoubleArray(featureCount + 1)
            val dual = DoubleArray(documentCount)
            val squaredNorms = DoubleArray(documentCount) { index ->
                vectors[index].squaredNorm + 1.0 + regularizer
            }
            val order = IntArray(documentCount) { it }
            val random = Random(config.seed + classIndex.toLong() * 7919L)

            repeat(config.maximumSweeps) { sweep ->
                cancellationCheck()
                shuffle(order, random)
                var maximumProjectedGradient = Double.NEGATIVE_INFINITY
                var minimumProjectedGradient = Double.POSITIVE_INFINITY
                for (rowIndex in order) {
                    val vector = vectors[rowIndex]
                    val label = if (labels[rowIndex] == classIndex) 1.0 else -1.0
                    var dot = weights.last()
                    for (feature in vector.indices.indices) {
                        dot += weights[vector.indices[feature]] * vector.values[feature]
                    }
                    val gradient =
                        label * dot - 1.0 + dual[rowIndex] * regularizer
                    val projectedGradient = if (dual[rowIndex] == 0.0) {
                        minOf(gradient, 0.0)
                    } else {
                        gradient
                    }
                    maximumProjectedGradient =
                        maxOf(maximumProjectedGradient, projectedGradient)
                    minimumProjectedGradient =
                        minOf(minimumProjectedGradient, projectedGradient)

                    val updatedDual = maxOf(
                        0.0,
                        dual[rowIndex] - gradient / squaredNorms[rowIndex]
                    )
                    val delta = updatedDual - dual[rowIndex]
                    if (delta != 0.0) {
                        val scale = delta * label
                        for (feature in vector.indices.indices) {
                            val featureIndex = vector.indices[feature]
                            weights[featureIndex] += scale * vector.values[feature]
                        }
                        weights[weights.lastIndex] += scale
                        dual[rowIndex] = updatedDual
                    }
                }
                if (
                    maximumProjectedGradient - minimumProjectedGradient <=
                    config.stoppingTolerance
                ) {
                    return weights
                }
                if (sweep and 15 == 0) cancellationCheck()
            }
            return weights
        }

        private fun vectorize(
            counts: Map<String, Int>,
            featureIndices: Map<String, Int>,
            idf: FloatArray
        ): SparseVector {
            val indices = IntArray(counts.size)
            val values = DoubleArray(counts.size)
            var retained = 0
            var squaredNorm = 0.0
            for ((ngram, count) in counts) {
                val index = featureIndices[ngram] ?: continue
                val value = (1.0 + ln(count.toDouble())) * idf[index].toDouble()
                indices[retained] = index
                values[retained] = value
                squaredNorm += value * value
                retained++
            }
            require(retained > 0 && squaredNorm.isFinite() && squaredNorm > 0.0)
            val inverseNorm = 1.0 / sqrt(squaredNorm)
            return SparseVector(
                indices = indices.copyOf(retained),
                values = DoubleArray(retained) { values[it] * inverseNorm },
                squaredNorm = 1.0
            )
        }

        /**
         * Mixes the original character n-grams with word unigrams and adjacent-word bigrams.
         * Character keys remain unchanged so v2 checkpoints continue to match their features;
         * word keys use an out-of-band prefix and are simply ignored by old checkpoints.
         */
        private fun hybridFeatureCounts(
            value: String,
            minNgram: Int,
            maxNgram: Int
        ): Map<String, Int> {
            val normalized = normalizeQuestion(value)
            if (normalized.isBlank()) return emptyMap()
            val counts = LinkedHashMap(characterNgramCounts(normalized, minNgram, maxNgram))
            val words = normalized.split(' ').filter { it.isNotBlank() }
            fun addWordFeature(feature: String) {
                if (feature.toByteArray(StandardCharsets.UTF_8).size > MAX_FEATURE_NAME_BYTES) {
                    return
                }
                counts[feature] = (counts[feature] ?: 0) + 1
            }
            words.forEach { word ->
                addWordFeature(WORD_FEATURE_PREFIX + "1:" + word)
            }
            for (index in 0 until words.lastIndex) {
                addWordFeature(WORD_FEATURE_PREFIX + "2:" + words[index] + " " + words[index + 1])
            }
            return counts
        }

        private fun characterNgramCounts(
            value: String,
            minNgram: Int,
            maxNgram: Int
        ): Map<String, Int> {
            val normalized = normalizeQuestion(value)
            if (normalized.isBlank()) return emptyMap()
            val counts = linkedMapOf<String, Int>()
            for (word in normalized.split(' ').filter { it.isNotBlank() }) {
                val padded = " $word "
                for (size in minNgram..maxNgram) {
                    if (padded.length < size) continue
                    for (start in 0..(padded.length - size)) {
                        val ngram = padded.substring(start, start + size)
                        counts[ngram] = (counts[ngram] ?: 0) + 1
                    }
                }
            }
            return counts
        }

        private fun normalizeQuestion(value: String): String {
            val decomposed = Normalizer.normalize(
                value.lowercase(Locale.ROOT),
                Normalizer.Form.NFKD
            )
            val withoutMarks = buildString(decomposed.length) {
                decomposed.forEach { character ->
                    val type = Character.getType(character)
                    if (
                        type != Character.NON_SPACING_MARK.toInt() &&
                        type != Character.COMBINING_SPACING_MARK.toInt() &&
                        type != Character.ENCLOSING_MARK.toInt()
                    ) {
                        append(character)
                    }
                }
            }
            val withoutTemplate = withoutMarks
                .removePrefix("pergunta: ")
                .removeSuffix(" resposta:")
            return withoutTemplate.trim().split(Regex("\\s+"))
                .filter { it.isNotBlank() }
                .joinToString(" ")
        }

        internal fun answersMatch(actual: String, expected: String): Boolean =
            normalizeAnswer(actual) == normalizeAnswer(expected)

        private fun normalizeAnswer(value: String): String =
            value.lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
                .replace(Regex("\\s+"), " ")

        private fun shuffle(values: IntArray, random: Random) {
            for (index in values.lastIndex downTo 1) {
                val other = random.nextInt(index + 1)
                val previous = values[index]
                values[index] = values[other]
                values[other] = previous
            }
        }

        private fun fingerprint(
            vocabulary: List<String>,
            idf: FloatArray,
            classes: List<AnswerClass>,
            weights: Array<FloatArray>
        ): String {
            val buffer = ByteArrayOutputStream()
            DataOutputStream(buffer).use { output ->
                output.writeInt(vocabulary.size)
                vocabulary.forEach { feature ->
                    val bytes = feature.toByteArray(StandardCharsets.UTF_8)
                    output.writeInt(bytes.size)
                    output.write(bytes)
                }
                idf.forEach(output::writeFloat)
                output.writeInt(classes.size)
                classes.forEach { answer ->
                    val bytes = answer.answer.toByteArray(StandardCharsets.UTF_8)
                    output.writeInt(bytes.size)
                    output.write(bytes)
                }
                weights.forEach { row ->
                    row.forEach(output::writeFloat)
                }
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(buffer.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}
