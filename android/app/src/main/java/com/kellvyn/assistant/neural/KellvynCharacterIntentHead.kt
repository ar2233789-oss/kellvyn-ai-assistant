package com.kellvyn.assistant.neural

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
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
    val trainingFingerprint: String,
    val fingerprint: String
) {
    private val vocabularyIndices: Map<String, Int> =
        vocabulary.withIndex().associate { it.value to it.index }
    internal data class Prediction(
        val answer: String,
        val margin: Double,
        val classIndex: Int,
        val matchedFeatureCount: Int,
        val queryFeatureCount: Int
    ) {
        val featureCoverage: Double
            get() = if (queryFeatureCount == 0) 0.0 else
                matchedFeatureCount.toDouble() / queryFeatureCount.toDouble()
    }

    internal data class Config(
        val minNgram: Int = 2,
        val maxNgram: Int = 4,
        val regularizationC: Double = 0.1,
        val maximumSweeps: Int = 120,
        val stoppingTolerance: Double = 0.001,
        val seed: Long = 7L
    ) {
        init {
            require(minNgram in 2..4)
            require(maxNgram in minNgram..5)
            require(regularizationC.isFinite() && regularizationC in 0.001..10.0)
            require(maximumSweeps in 1..500)
            require(stoppingTolerance.isFinite() && stoppingTolerance in 0.00001..0.1)
        }
    }

    private data class AnswerClass(
        val normalized: String,
        val answer: String
    )

    private data class SparseVector(
        val indices: IntArray,
        val values: DoubleArray,
        val squaredNorm: Double,
        val queryFeatureCount: Int
    )

    init {
        require(vocabulary.isNotEmpty())
        require(vocabulary.size == idf.size)
        require(classes.size >= 2)
        require(weights.size == classes.size)
        require(weights.all { it.size == vocabulary.size + 1 })
        require(trainingFingerprint.matches(Regex("[a-f0-9]{64}")))
        require(fingerprint.matches(Regex("[a-f0-9]{64}")))
    }

    /** Margin is the top score minus the runner-up; low margins can be routed to the Transformer. */
    fun predict(question: String): Prediction {
        require(question.isNotBlank())
        require(question.toByteArray(StandardCharsets.UTF_8).size in 1..MAX_QUESTION_BYTES)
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
            classIndex = bestIndex,
            matchedFeatureCount = vector.indices.size,
            queryFeatureCount = vector.queryFeatureCount
        )
    }

    internal fun checkpointBytes(): ByteArray {
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use { output ->
            output.writeInt(CHECKPOINT_MAGIC)
            output.writeInt(CHECKPOINT_VERSION)
            output.writeInt(minNgram)
            output.writeInt(maxNgram)
            writeString(output, trainingFingerprint, 64)
            writeString(output, fingerprint, 64)
            output.writeInt(vocabulary.size)
            vocabulary.forEach { feature -> writeString(output, feature, MAX_NGRAM_BYTES) }
            idf.forEach(output::writeFloat)
            output.writeInt(classes.size)
            classes.forEach { answer ->
                writeString(output, answer.normalized, MAX_LABEL_BYTES)
                writeString(output, answer.answer, MAX_LABEL_BYTES)
            }
            weights.forEach { row -> row.forEach(output::writeFloat) }
        }
        val body = payload.toByteArray()
        require(body.size <= MAX_CHECKPOINT_BYTES - CHECKSUM_BYTES)
        return body + MessageDigest.getInstance("SHA-256").digest(body)
    }

    internal fun writeCheckpoint(output: OutputStream) {
        output.write(checkpointBytes())
        output.flush()
    }

    private fun encodeFeatures(text: String): SparseVector {
        val counts = characterNgramCounts(text, minNgram, maxNgram)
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
            return SparseVector(IntArray(0), DoubleArray(0), 0.0, counts.size)
        }
        val inverseNorm = 1.0 / sqrt(squaredNorm)
        return SparseVector(
            activeIndices.toIntArray(),
            DoubleArray(featureValues.size) { featureValues[it] * inverseNorm },
            1.0,
            counts.size
        )
    }

    companion object {
        private const val MAX_TRAINING_EXAMPLES = 1_000
        private const val MAX_FEATURES = 20_000
        private const val MAX_QUESTION_BYTES = 8_000
        private const val MAX_LABEL_BYTES = 4_000
        private const val MAX_NGRAM_BYTES = 16
        private const val MAX_CHECKPOINT_BYTES = 16 * 1024 * 1024
        private const val CHECKSUM_BYTES = 32
        private const val CHECKPOINT_MAGIC = 0x4B564948 // KVIH
        private const val CHECKPOINT_VERSION = 1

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
                val counts = characterNgramCounts(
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
                "O vocabulário de caracteres excedeu o limite do cabeçalho KN-004."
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
            val trainingFingerprint = trainingFingerprint(examples)
            val fingerprint = fingerprint(
                vocabulary, idf, answersByNormalized, storedWeights, trainingFingerprint
            )
            return KellvynCharacterIntentHead(
                vocabulary = vocabulary,
                idf = idf,
                classes = answersByNormalized,
                weights = storedWeights,
                minNgram = config.minNgram,
                maxNgram = config.maxNgram,
                trainingFingerprint = trainingFingerprint,
                fingerprint = fingerprint
            )
        }

        fun readCheckpoint(input: InputStream): KellvynCharacterIntentHead {
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8_192)
            var total = 0
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                if (count == 0) continue
                total += count
                require(total <= MAX_CHECKPOINT_BYTES) {
                    "O checkpoint do cabeçalho KN-004 excedeu o limite."
                }
                buffer.write(chunk, 0, count)
            }
            val bytes = buffer.toByteArray()
            require(bytes.size in (CHECKSUM_BYTES + 40)..MAX_CHECKPOINT_BYTES) {
                "O checkpoint do cabeçalho KN-004 está vazio, truncado ou excessivo."
            }
            val payloadSize = bytes.size - CHECKSUM_BYTES
            val payload = bytes.copyOfRange(0, payloadSize)
            val checksum = bytes.copyOfRange(payloadSize, bytes.size)
            require(MessageDigest.isEqual(
                checksum,
                MessageDigest.getInstance("SHA-256").digest(payload)
            )) {
                "A integridade do checkpoint de intenção KN-004 não confere."
            }

            val data = DataInputStream(ByteArrayInputStream(payload))
            require(data.readInt() == CHECKPOINT_MAGIC) {
                "O checkpoint não pertence ao cabeçalho de intenção KN-004."
            }
            require(data.readInt() == CHECKPOINT_VERSION) {
                "Versão do cabeçalho de intenção KN-004 não suportada."
            }
            val minNgram = data.readInt()
            val maxNgram = data.readInt()
            require(minNgram in 2..4 && maxNgram in minNgram..5)
            val trainingFingerprint = readString(data, 64)
            val storedFingerprint = readString(data, 64)
            require(trainingFingerprint.matches(Regex("[a-f0-9]{64}")))
            require(storedFingerprint.matches(Regex("[a-f0-9]{64}")))

            val vocabularySize = data.readInt()
            require(vocabularySize in 1..MAX_FEATURES)
            val vocabulary = List(vocabularySize) {
                readString(data, MAX_NGRAM_BYTES).also { feature ->
                    require(feature.length in minNgram..maxNgram)
                }
            }
            require(vocabulary == vocabulary.distinct().sorted()) {
                "O vocabulário do cabeçalho de intenção não está ordenado e único."
            }
            val idf = FloatArray(vocabularySize) {
                data.readFloat().also { value ->
                    require(value.isFinite() && value in 1.0f..100.0f)
                }
            }

            val classCount = data.readInt()
            require(classCount in 2..256)
            val classes = List(classCount) {
                val normalized = readString(data, MAX_LABEL_BYTES)
                val answer = readString(data, MAX_LABEL_BYTES)
                require(normalized == normalizeAnswer(answer))
                require(!KellvynTrainingInputGuard.containsSensitiveMaterial(answer))
                AnswerClass(normalized, answer)
            }
            require(classes.map { it.normalized }.distinct().size == classes.size)
            require(classes.map { it.normalized } == classes.map { it.normalized }.sorted())

            val weights = Array(classCount) {
                FloatArray(vocabularySize + 1) {
                    data.readFloat().also { value ->
                        require(value.isFinite() && value in -1_000_000.0f..1_000_000.0f)
                    }
                }
            }
            require(data.available() == 0) {
                "O checkpoint do cabeçalho de intenção contém bytes extras."
            }
            val computedFingerprint = fingerprint(
                vocabulary = vocabulary,
                idf = idf,
                classes = classes,
                weights = weights,
                trainingFingerprint = trainingFingerprint
            )
            require(computedFingerprint == storedFingerprint) {
                "A impressão digital do cabeçalho de intenção não confere."
            }
            return KellvynCharacterIntentHead(
                vocabulary = vocabulary,
                idf = idf,
                classes = classes,
                weights = weights,
                minNgram = minNgram,
                maxNgram = maxNgram,
                trainingFingerprint = trainingFingerprint,
                fingerprint = storedFingerprint
            )
        }

        private fun readString(data: DataInputStream, maximumBytes: Int): String {
            val size = data.readInt()
            require(size in 1..maximumBytes)
            val bytes = ByteArray(size)
            data.readFully(bytes)
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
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
                squaredNorm = 1.0,
                queryFeatureCount = counts.size
            )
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


        private fun trainingFingerprint(
            examples: List<KellvynInstructionTrainingExample>
        ): String {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { output ->
                examples.sortedBy { it.id }.forEach { example ->
                    writeString(output, example.id, 80)
                    writeString(output, example.prompt, MAX_QUESTION_BYTES)
                    writeString(output, example.completion, MAX_QUESTION_BYTES)
                    writeString(output, example.provenance.permission.name, 64)
                    writeString(output, example.provenance.licenseId, 120)
                    writeString(output, example.provenance.sourceReference, 500)
                    writeString(output, example.provenance.rightsEvidence, 500)
                }
            }
            return sha256(bytes.toByteArray())
        }

        private fun writeString(output: DataOutputStream, value: String, maximumBytes: Int) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            require(bytes.size in 1..maximumBytes)
            output.writeInt(bytes.size)
            output.write(bytes)
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun fingerprint(
            vocabulary: List<String>,
            idf: FloatArray,
            classes: List<AnswerClass>,
            weights: Array<FloatArray>,
            trainingFingerprint: String
        ): String {
            val buffer = ByteArrayOutputStream()
            DataOutputStream(buffer).use { output ->
                writeString(output, trainingFingerprint, 64)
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
