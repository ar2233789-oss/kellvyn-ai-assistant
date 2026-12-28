package com.kellvyn.assistant.neural

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * KN-004: original multi-block decoder-only Transformer.
 *
 * Unlike KN-003, every position is propagated through every block. The loss on the
 * final prediction is backpropagated through all query positions, keys and values so
 * earlier token representations receive gradients through causal attention.
 *
 * This implementation intentionally remains separate from KN-003. No external model
 * weights, checkpoints, adapters or hosted inference are accepted.
 */
internal class KellvynMultiBlockTransformer private constructor(
    val config: Config,
    private val parameters: ParameterSet,
    private var firstMoment: ParameterSet?,
    private var secondMoment: ParameterSet?,
    var trainingSteps: Long,
    private var optimizerSteps: Long
) {
    data class Config(
        val vocabularySize: Int = 512,
        val contextLength: Int = 256,
        val embeddingSize: Int = 32,
        val headCount: Int = 4,
        val feedForwardSize: Int = 64,
        val depth: Int = 2,
        val seed: Long = 7L
    ) {
        init {
            require(vocabularySize in 256..8192)
            require(contextLength in 1..2048)
            require(embeddingSize in 8..256)
            require(headCount in 1..16)
            require(embeddingSize % headCount == 0)
            require((embeddingSize / headCount) % 2 == 0) {
                "A dimensão de cada cabeça precisa ser par para RoPE."
            }
            require(feedForwardSize in 4..1024)
            require(depth in 1..8)

            // Reject pathological allocations before any model tensors are created.
            val vocabulary = vocabularySize.toLong()
            val embedding = embeddingSize.toLong()
            val feedForward = feedForwardSize.toLong()
            val sharedParameters = 2L * vocabulary * embedding + vocabulary
            val perBlockParameters =
                4L * embedding * embedding + 4L * embedding + 3L * embedding * feedForward
            val parameterCount = sharedParameters + perBlockParameters * depth.toLong()
            val weightsAndAdamBytes = parameterCount * 12L
            require(weightsAndAdamBytes <= 128L * 1024L * 1024L) {
                "A configuração KN-004 excede o orçamento de pesos e estados AdamW."
            }

            val attentionCacheBytes =
                depth.toLong() * headCount.toLong() *
                    contextLength.toLong() * contextLength.toLong() * 4L
            require(attentionCacheBytes <= 128L * 1024L * 1024L) {
                "A matriz de atenção KN-004 excede o orçamento de memória de sequência."
            }
        }

        /**
         * Conservative admission estimate for a full training step. Includes weights,
         * Adam moments, gradients, full-sequence attention maps, activations and KV buffers.
         * It is intentionally higher than the persisted/resident inference lower bound.
         */
        fun estimatedTrainingWorkingSetBytes(): Long {
            val vocabulary = vocabularySize.toLong()
            val embedding = embeddingSize.toLong()
            val feedForward = feedForwardSize.toLong()
            val layers = depth.toLong()
            val parameterCount =
                2L * vocabulary * embedding + vocabulary +
                    layers * (
                        4L * embedding * embedding + 4L * embedding +
                            3L * embedding * feedForward
                    )
            val weightsMomentsAndGradients = parameterCount * 20L
            val attentionMaps = layers * headCount.toLong() *
                contextLength.toLong() * contextLength.toLong() * 4L
            val activationBuffers = layers * contextLength.toLong() *
                (48L * embedding + 8L * feedForward) * 4L
            val kvBuffers = 2L * layers * contextLength.toLong() * embedding * 4L
            return weightsMomentsAndGradients + attentionMaps + activationBuffers + kvBuffers
        }
    }

    data class TrainingReport(
        val initialLoss: Double,
        val finalLoss: Double,
        val examples: Int,
        val epochs: Int,
        val totalSteps: Long
    )

    data class GradientCheckReport(
        val maxAbsoluteError: Double,
        val maxRelativeError: Double,
        val checkedParameters: Int,
        val checkedParametersByGroup: Map<String, Int>
    )

    private data class BlockParameters(
        val queryWeights: FloatArray,
        val keyWeights: FloatArray,
        val valueWeights: FloatArray,
        val attentionOutputWeights: FloatArray,
        val normAttentionGamma: FloatArray,
        val normAttentionBeta: FloatArray,
        val normFeedForwardGamma: FloatArray,
        val normFeedForwardBeta: FloatArray,
        val gateWeights: FloatArray,
        val upWeights: FloatArray,
        val downWeights: FloatArray
    ) {
        fun arrays(): List<FloatArray> = listOf(
            queryWeights, keyWeights, valueWeights, attentionOutputWeights,
            normAttentionGamma, normAttentionBeta, normFeedForwardGamma,
            normFeedForwardBeta, gateWeights, upWeights, downWeights
        )

        fun namedArrays(prefix: String): List<Pair<String, FloatArray>> = listOf(
            "${prefix}.queryWeights" to queryWeights,
            "${prefix}.keyWeights" to keyWeights,
            "${prefix}.valueWeights" to valueWeights,
            "${prefix}.attentionOutputWeights" to attentionOutputWeights,
            "${prefix}.normAttentionGamma" to normAttentionGamma,
            "${prefix}.normAttentionBeta" to normAttentionBeta,
            "${prefix}.normFeedForwardGamma" to normFeedForwardGamma,
            "${prefix}.normFeedForwardBeta" to normFeedForwardBeta,
            "${prefix}.gateWeights" to gateWeights,
            "${prefix}.upWeights" to upWeights,
            "${prefix}.downWeights" to downWeights
        )
    }

    private data class ParameterSet(
        val tokenEmbeddings: FloatArray,
        val blocks: List<BlockParameters>,
        val outputWeights: FloatArray,
        val outputBias: FloatArray
    ) {
        fun arrays(): List<FloatArray> = buildList {
            add(tokenEmbeddings)
            blocks.forEach { addAll(it.arrays()) }
            add(outputWeights)
            add(outputBias)
        }

        fun namedArrays(): List<Pair<String, FloatArray>> = buildList {
            add("shared.tokenEmbeddings" to tokenEmbeddings)
            blocks.forEachIndexed { index, block ->
                addAll(block.namedArrays("block.$index"))
            }
            add("shared.outputWeights" to outputWeights)
            add("shared.outputBias" to outputBias)
        }
    }

    private data class Normalized(
        val values: FloatArray,
        val xhat: FloatArray,
        val inverseStandardDeviation: Float
    )

    private data class BlockForward(
        val input: Array<FloatArray>,
        val normalizedAttention: Array<FloatArray>,
        val normalizedAttentionXhat: Array<FloatArray>,
        val normalizedAttentionInverseStd: FloatArray,
        val queryRotated: Array<FloatArray>,
        val keysRotated: Array<FloatArray>,
        val values: Array<FloatArray>,
        /** [query position][head][key position] */
        val attentionWeights: Array<Array<FloatArray>>,
        val attentionConcat: Array<FloatArray>,
        val residualAfterAttention: Array<FloatArray>,
        val normalizedMlp: Array<FloatArray>,
        val normalizedMlpXhat: Array<FloatArray>,
        val normalizedMlpInverseStd: FloatArray,
        val gatePreActivation: Array<FloatArray>,
        val upProjection: Array<FloatArray>,
        val siluGate: Array<FloatArray>,
        val gatedIntermediate: Array<FloatArray>,
        val output: Array<FloatArray>
    )

    private data class ForwardPass(
        val embeddings: Array<FloatArray>,
        val blocks: List<BlockForward>,
        val probabilities: FloatArray,
        val probabilitiesByPosition: Array<FloatArray>? = null
    )

    init {
        validateParameterShapes(parameters, config)
        require((firstMoment == null) == (secondMoment == null)) {
            "Os dois estados AdamW precisam estar presentes juntos ou ausentes juntos."
        }
        firstMoment?.let { validateParameterShapes(it, config) }
        secondMoment?.let { validateParameterShapes(it, config) }
        require(trainingSteps >= 0L && optimizerSteps == trainingSteps)
    }

    companion object {
        private const val CHECKPOINT_MAGIC = 0x4B564E34 // "KVN4"
        private const val CHECKPOINT_VERSION = 1
        private const val CHECKSUM_BYTES = 32
        private const val MAX_CHECKPOINT_BYTES = 128 * 1024 * 1024
        private const val MAX_TRAINING_TOKENS = 100_000
        private const val MAX_TRAINING_STEPS_PER_CALL = 50_000L
        private const val GRADIENT_CLIP_NORM = 1.0
        private const val GRADIENT_CHECK_ZERO_THRESHOLD = 1.0e-8f
        private const val GRADIENT_CHECK_RELATIVE_ERROR_FLOOR = 1.0e-4
        private const val BETA1 = 0.9
        private const val BETA2 = 0.999
        private const val ADAM_EPSILON = 1.0e-8
        private const val DEFAULT_WEIGHT_DECAY = 0.01f
        private const val LAYER_NORM_EPSILON = 1.0e-5f
        private const val ROPE_BASE = 10_000.0

        fun create(config: Config = Config()): KellvynMultiBlockTransformer {
            val random = Random(config.seed)
            val d = config.embeddingSize
            val v = config.vocabularySize
            val f = config.feedForwardSize
            val embeddings = randomArray(v * d, random, sqrt(3.0 / d).toFloat())
            val blocks = List(config.depth) {
                BlockParameters(
                    queryWeights = randomArray(d * d, random, xavierLimit(d, d)),
                    keyWeights = randomArray(d * d, random, xavierLimit(d, d)),
                    valueWeights = randomArray(d * d, random, xavierLimit(d, d)),
                    attentionOutputWeights = randomArray(d * d, random, xavierLimit(d, d)),
                    normAttentionGamma = FloatArray(d) { 1.0f },
                    normAttentionBeta = FloatArray(d),
                    normFeedForwardGamma = FloatArray(d) { 1.0f },
                    normFeedForwardBeta = FloatArray(d),
                    gateWeights = randomArray(d * f, random, xavierLimit(d, f)),
                    upWeights = randomArray(d * f, random, xavierLimit(d, f)),
                    downWeights = randomArray(f * d, random, xavierLimit(f, d))
                )
            }
            val outputWeights = randomArray(d * v, random, xavierLimit(d, v))
            val outputBias = FloatArray(v)
            val initial = ParameterSet(embeddings, blocks, outputWeights, outputBias)
            val zeros = zeroParameters(config)
            return KellvynMultiBlockTransformer(
                config, initial, copyParameters(zeros), copyParameters(zeros), 0L, 0L
            )
        }

        fun readCheckpoint(input: InputStream): KellvynMultiBlockTransformer {
            val buffer = readBounded(input)
            return readCheckpointBytes(buffer.bytes, 0, buffer.length, retainOptimizerState = true)
        }

        /**
         * Loads only trained weights for inference. AdamW moments are checksum-verified
         * with the rest of the checkpoint, then skipped without allocating FloatArrays.
         */
        fun readInferenceCheckpoint(input: InputStream): KellvynMultiBlockTransformer {
            val buffer = readBounded(input)
            return readInferenceCheckpointBytes(buffer.bytes, 0, buffer.length)
        }

        /** Internal bundle reader avoids copying a model byte array that is already bounded. */
        internal fun readCheckpointBytes(bytes: ByteArray): KellvynMultiBlockTransformer =
            readCheckpointBytes(bytes, 0, bytes.size, retainOptimizerState = true)

        /** Loads verified trained weights without allocating a second full checkpoint byte array. */
        internal fun readInferenceCheckpointBytes(bytes: ByteArray): KellvynMultiBlockTransformer =
            readInferenceCheckpointBytes(bytes, 0, bytes.size)

        /** Reads a checkpoint directly from a verified bundle slice without copying its model payload. */
        internal fun readInferenceCheckpointBytes(
            bytes: ByteArray,
            offset: Int,
            length: Int
        ): KellvynMultiBlockTransformer =
            readCheckpointBytes(bytes, offset, length, retainOptimizerState = false)

        private fun readCheckpointBytes(
            bytes: ByteArray,
            offset: Int,
            length: Int,
            retainOptimizerState: Boolean
        ): KellvynMultiBlockTransformer {
            require(offset >= 0 && length in (CHECKSUM_BYTES + 64)..MAX_CHECKPOINT_BYTES)
            require(offset <= bytes.size - length) {
                "O intervalo do checkpoint KN-004 está fora do pacote."
            }
            val payloadSize = length - CHECKSUM_BYTES
            val checksumOffset = offset + payloadSize
            val storedDigest = bytes.copyOfRange(checksumOffset, offset + length)
            val digestEngine = MessageDigest.getInstance("SHA-256")
            digestEngine.update(bytes, offset, payloadSize)
            val digest = digestEngine.digest()
            require(MessageDigest.isEqual(storedDigest, digest)) {
                "A integridade do checkpoint KN-004 não confere."
            }

            val data = DataInputStream(ByteArrayInputStream(bytes, offset, payloadSize))
            require(data.readInt() == CHECKPOINT_MAGIC) {
                "Checkpoint não pertence ao Transformer KN-004."
            }
            require(data.readInt() == CHECKPOINT_VERSION) {
                "Versão do checkpoint KN-004 não suportada."
            }
            val config = Config(
                vocabularySize = data.readInt(),
                contextLength = data.readInt(),
                embeddingSize = data.readInt(),
                headCount = data.readInt(),
                feedForwardSize = data.readInt(),
                depth = data.readInt(),
                seed = data.readLong()
            )
            val trainingSteps = data.readLong()
            val optimizerSteps = data.readLong()
            require(trainingSteps >= 0L && optimizerSteps == trainingSteps) {
                "Contadores do checkpoint KN-004 inválidos."
            }
            val parameters = readParameters(data, config)
            val firstMoment = if (retainOptimizerState) {
                readParameters(data, config)
            } else {
                skipParameters(data, config)
                null
            }
            val secondMoment = if (retainOptimizerState) {
                readParameters(data, config)
            } else {
                skipParameters(data, config)
                null
            }
            require(data.available() == 0) {
                "Checkpoint KN-004 contém bytes extras."
            }
            return KellvynMultiBlockTransformer(
                config, parameters, firstMoment, secondMoment,
                trainingSteps, optimizerSteps
            )
        }

        private fun skipParameters(data: DataInputStream, config: Config) {
            val d = config.embeddingSize
            val v = config.vocabularySize
            val f = config.feedForwardSize
            val expectedSizes = buildList {
                add(v * d)
                repeat(config.depth) {
                    addAll(listOf(d * d, d * d, d * d, d * d, d, d, d, d, d * f, d * f, f * d))
                }
                add(d * v)
                add(v)
            }
            for (expectedSize in expectedSizes) {
                val count = data.readInt()
                require(count == expectedSize) {
                    "Dimensões de estado AdamW no checkpoint KN-004 inválidas."
                }
                var remaining = count.toLong() * Float.SIZE_BYTES.toLong()
                while (remaining > 0L) {
                    val skipped = data.skipBytes(
                        minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
                    )
                    require(skipped > 0) {
                        "Checkpoint KN-004 truncado nos estados AdamW."
                    }
                    remaining -= skipped.toLong()
                }
            }
        }

        private fun randomArray(size: Int, random: Random, limit: Float): FloatArray =
            FloatArray(size) { ((random.nextDouble() * 2.0 - 1.0) * limit).toFloat() }

        private fun xavierLimit(input: Int, output: Int): Float =
            sqrt(6.0 / (input + output)).toFloat()

        private fun zeroParameters(config: Config): ParameterSet {
            val d = config.embeddingSize
            val v = config.vocabularySize
            val f = config.feedForwardSize
            return ParameterSet(
                tokenEmbeddings = FloatArray(v * d),
                blocks = List(config.depth) {
                    BlockParameters(
                        queryWeights = FloatArray(d * d),
                        keyWeights = FloatArray(d * d),
                        valueWeights = FloatArray(d * d),
                        attentionOutputWeights = FloatArray(d * d),
                        normAttentionGamma = FloatArray(d),
                        normAttentionBeta = FloatArray(d),
                        normFeedForwardGamma = FloatArray(d),
                        normFeedForwardBeta = FloatArray(d),
                        gateWeights = FloatArray(d * f),
                        upWeights = FloatArray(d * f),
                        downWeights = FloatArray(f * d)
                    )
                },
                outputWeights = FloatArray(d * v),
                outputBias = FloatArray(v)
            )
        }

        private fun copyParameters(source: ParameterSet): ParameterSet =
            ParameterSet(
                tokenEmbeddings = source.tokenEmbeddings.copyOf(),
                blocks = source.blocks.map { block ->
                    val a = block.arrays().map { it.copyOf() }
                    BlockParameters(
                        a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7], a[8], a[9], a[10]
                    )
                },
                outputWeights = source.outputWeights.copyOf(),
                outputBias = source.outputBias.copyOf()
            )

        private fun readParameters(data: DataInputStream, config: Config): ParameterSet {
            val template = zeroParameters(config)
            val arrays = template.arrays().map { readFloatArray(data, it.size) }
            var index = 1
            val blocks = List(config.depth) {
                BlockParameters(
                    arrays[index++], arrays[index++], arrays[index++], arrays[index++],
                    arrays[index++], arrays[index++], arrays[index++], arrays[index++],
                    arrays[index++], arrays[index++], arrays[index++]
                )
            }
            return ParameterSet(arrays[0], blocks, arrays[index++], arrays[index])
        }

        private fun readFloatArray(data: DataInputStream, expectedSize: Int): FloatArray {
            val count = data.readInt()
            require(count == expectedSize) {
                "Dimensão de parâmetro inválida no checkpoint KN-004."
            }
            return FloatArray(count) {
                data.readFloat().also { value ->
                    require(value.isFinite()) {
                        "Checkpoint KN-004 contém parâmetro não finito."
                    }
                }
            }
        }

        private data class ReadBuffer(val bytes: ByteArray, val length: Int)

        private class ExposedByteArrayOutputStream(initialCapacity: Int) :
            ByteArrayOutputStream(initialCapacity) {
            fun backingArray(): ByteArray = buf
            fun writtenLength(): Int = count
        }

        private fun readBounded(input: InputStream): ReadBuffer {
            val initialCapacity = input.available().coerceIn(8192, MAX_CHECKPOINT_BYTES)
            val output = ExposedByteArrayOutputStream(initialCapacity)
            val chunk = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                if (count == 0) {
                    val value = input.read()
                    if (value < 0) break
                    require(total < MAX_CHECKPOINT_BYTES)
                    output.write(value)
                    total++
                } else {
                    require(total <= MAX_CHECKPOINT_BYTES - count) {
                        "Checkpoint KN-004 acima do limite."
                    }
                    output.write(chunk, 0, count)
                    total += count
                }
            }
            return ReadBuffer(output.backingArray(), output.writtenLength())
        }
    }

    /** True when AdamW moments are resident and another training step is permitted. */
    internal fun hasTrainingState(): Boolean =
        firstMoment != null && secondMoment != null

    /**
     * Produces an immutable training snapshot for periodic checkpoint callbacks.
     * The live model continues training independently; weights and both AdamW moments
     * are copied together with their counters so the manifest and checkpoint stay atomic.
     */
    internal fun deepCopyForTrainingCheckpoint(): KellvynMultiBlockTransformer {
        val first = requireNotNull(firstMoment) {
            "Não é possível criar snapshot sem o primeiro momento AdamW."
        }
        val second = requireNotNull(secondMoment) {
            "Não é possível criar snapshot sem o segundo momento AdamW."
        }
        return KellvynMultiBlockTransformer(
            config = config,
            parameters = copyParameters(parameters),
            firstMoment = copyParameters(first),
            secondMoment = copyParameters(second),
            trainingSteps = trainingSteps,
            optimizerSteps = optimizerSteps
        )
    }

    fun evaluateNextTokenProbabilities(contextTokenIds: IntArray): FloatArray {
        validateContext(contextTokenIds)
        return forward(contextTokenIds, firstAbsolutePosition = 0).probabilities.copyOf()
    }

    /** Full-window reference for a cached session whose sliding context starts at an absolute RoPE offset. */
    internal fun evaluateNextTokenProbabilities(
        contextTokenIds: IntArray,
        firstAbsolutePosition: Int
    ): FloatArray {
        validateContext(contextTokenIds)
        require(firstAbsolutePosition >= 0)
        require(firstAbsolutePosition <= Int.MAX_VALUE - contextTokenIds.size)
        return forward(contextTokenIds, firstAbsolutePosition).probabilities.copyOf()
    }

    fun predictNext(contextTokenIds: IntArray): Int {
        val probabilities = evaluateNextTokenProbabilities(contextTokenIds)
        var best = 0
        for (index in 1 until probabilities.size) {
            if (probabilities[index] > probabilities[best]) best = index
        }
        return best
    }

    fun evaluateCompletionLoss(
        promptTokenIds: IntArray,
        completionTokenIds: IntArray
    ): Double {
        validateCompletion(promptTokenIds, completionTokenIds)
        var loss = 0.0
        for (index in completionTokenIds.indices) {
            val context = contextFor(promptTokenIds, completionTokenIds, index)
            loss += singleLoss(context, completionTokenIds[index])
        }
        return loss / completionTokenIds.size.toDouble()
    }

    fun trainCompletion(
        promptTokenIds: IntArray,
        completionTokenIds: IntArray,
        epochs: Int,
        learningRate: Float = 0.003f,
        weightDecay: Float = DEFAULT_WEIGHT_DECAY,
        cancellationCheck: (() -> Unit)? = null
    ): TrainingReport {
        validateCompletion(promptTokenIds, completionTokenIds)
        check(hasTrainingState()) {
            "Treinamento KN-004 indisponível: o modelo foi carregado em modo somente inferência."
        }
        require(epochs in 1..10_000)
        require(completionTokenIds.size.toLong() * epochs.toLong() <= MAX_TRAINING_STEPS_PER_CALL)
        validateOptimizerArguments(learningRate, weightDecay)
        cancellationCheck?.invoke()
        val initialLoss = evaluateCompletionLoss(promptTokenIds, completionTokenIds)
        repeat(epochs) {
            trainCompletionPassValidated(
                promptTokenIds, completionTokenIds, learningRate, weightDecay, cancellationCheck
            )
        }
        cancellationCheck?.invoke()
        val finalLoss = evaluateCompletionLoss(promptTokenIds, completionTokenIds)
        return TrainingReport(
            initialLoss, finalLoss, completionTokenIds.size, epochs, trainingSteps
        )
    }

    /**
     * Executes one TRAIN-example epoch without calculating per-example report losses.
     * The corpus pipeline measures validation loss once before/after the full schedule.
     */
    internal fun trainCompletionEpoch(
        promptTokenIds: IntArray,
        completionTokenIds: IntArray,
        learningRate: Float = 0.003f,
        weightDecay: Float = DEFAULT_WEIGHT_DECAY,
        cancellationCheck: (() -> Unit)? = null
    ) {
        validateCompletion(promptTokenIds, completionTokenIds)
        check(hasTrainingState()) {
            "Treinamento KN-004 indisponível: o modelo foi carregado em modo somente inferência."
        }
        require(completionTokenIds.size.toLong() <= MAX_TRAINING_STEPS_PER_CALL)
        validateOptimizerArguments(learningRate, weightDecay)
        cancellationCheck?.invoke()
        trainCompletionPassValidated(
            promptTokenIds, completionTokenIds, learningRate, weightDecay, cancellationCheck
        )
        cancellationCheck?.invoke()
    }

    /**
     * Trains one completion with a single causal forward/backward pass when the full
     * prompt and completion fit in the context window. Longer samples retain the exact
     * rolling-context token path, so no target tokens are truncated.
     */
    internal fun trainCompletionSequenceEpoch(
        promptTokenIds: IntArray,
        completionTokenIds: IntArray,
        learningRate: Float = 0.003f,
        weightDecay: Float = DEFAULT_WEIGHT_DECAY,
        scheduledSamplingProbability: Float = 0.0f,
        samplingSeed: Long = 7L,
        endOfSequenceTokenId: Int? = null,
        cancellationCheck: (() -> Unit)? = null
    ) {
        validateCompletion(promptTokenIds, completionTokenIds)
        check(hasTrainingState()) {
            "Treinamento KN-004 indisponível: o modelo foi carregado em modo somente inferência."
        }
        require(completionTokenIds.size.toLong() <= MAX_TRAINING_STEPS_PER_CALL)
        validateOptimizerArguments(learningRate, weightDecay)
        require(scheduledSamplingProbability.isFinite() &&
            scheduledSamplingProbability in 0.0f..0.5f) {
            "A probabilidade de scheduled sampling KN-004 deve estar entre 0 e 0,5."
        }
        require(endOfSequenceTokenId == null || endOfSequenceTokenId in 0 until config.vocabularySize)
        cancellationCheck?.invoke()

        if (promptTokenIds.size.toLong() + completionTokenIds.size.toLong() - 1L <=
            config.contextLength.toLong()
        ) {
            val context = buildScheduledSamplingContext(
                promptTokenIds = promptTokenIds,
                completionTokenIds = completionTokenIds,
                replacementProbability = scheduledSamplingProbability,
                random = Random(samplingSeed),
                endOfSequenceTokenId = endOfSequenceTokenId,
                cancellationCheck = cancellationCheck
            )
            val targetPositions = IntArray(completionTokenIds.size) { index ->
                promptTokenIds.lastIndex + index
            }
            trainOneSequence(
                context, targetPositions, completionTokenIds, learningRate, weightDecay
            )
        } else {
            trainCompletionPassValidated(
                promptTokenIds = promptTokenIds,
                completionTokenIds = completionTokenIds,
                learningRate = learningRate,
                weightDecay = weightDecay,
                cancellationCheck = cancellationCheck,
                scheduledSamplingProbability = scheduledSamplingProbability,
                samplingSeed = samplingSeed,
                endOfSequenceTokenId = endOfSequenceTokenId
            )
        }
        cancellationCheck?.invoke()
    }

    /**
     * Mini-lote teacher-forcing: calcula a média dos gradientes de cada completion
     * antes de um único update AdamW. Cada amostra mantém a loss média sobre seus
     * próprios tokens, depois as amostras recebem peso igual no mini-lote.
     */
    internal fun trainCompletionSequenceBatch(
        examples: List<Pair<IntArray, IntArray>>,
        learningRate: Float = 0.003f,
        weightDecay: Float = DEFAULT_WEIGHT_DECAY,
        scheduledSamplingProbability: Float = 0.0f,
        samplingSeed: Long = 7L,
        endOfSequenceTokenId: Int? = null,
        cancellationCheck: (() -> Unit)? = null
    ) {
        require(examples.size in 1..64)
        check(hasTrainingState()) {
            "Treinamento KN-004 indisponível: o modelo foi carregado em modo somente inferência."
        }
        validateOptimizerArguments(learningRate, weightDecay)
        require(scheduledSamplingProbability.isFinite() &&
            scheduledSamplingProbability in 0.0f..0.5f) {
            "A probabilidade de scheduled sampling KN-004 deve estar entre 0 e 0,5."
        }
        require(endOfSequenceTokenId == null || endOfSequenceTokenId in 0 until config.vocabularySize)
        val samplingRandom = Random(samplingSeed)
        val accumulated = zeroParameters(config)
        val accumulatedArrays = accumulated.arrays()
        cancellationCheck?.invoke()

        examples.forEachIndexed { exampleIndex, (promptTokenIds, completionTokenIds) ->
            cancellationCheck?.invoke()
            validateCompletion(promptTokenIds, completionTokenIds)
            val fitsInWindow =
                promptTokenIds.size.toLong() + completionTokenIds.size.toLong() - 1L <=
                    config.contextLength.toLong()

            if (fitsInWindow) {
                val context = buildScheduledSamplingContext(
                    promptTokenIds = promptTokenIds,
                    completionTokenIds = completionTokenIds,
                    replacementProbability = scheduledSamplingProbability,
                    random = samplingRandom,
                    endOfSequenceTokenId = endOfSequenceTokenId,
                    cancellationCheck = cancellationCheck
                )
                val targetPositions = IntArray(completionTokenIds.size) { index ->
                    promptTokenIds.lastIndex + index
                }
                val sampleGradients = computeSequenceGradients(
                    context, targetPositions, completionTokenIds
                ).arrays()
                require(sampleGradients.size == accumulatedArrays.size)
                for (groupIndex in accumulatedArrays.indices) {
                    val target = accumulatedArrays[groupIndex]
                    val source = sampleGradients[groupIndex]
                    require(target.size == source.size)
                    for (parameterIndex in target.indices) {
                        target[parameterIndex] += source[parameterIndex]
                    }
                }
            } else {
                // Long targets keep the complete causal history through a bounded rolling
                // window. Accumulate each target's mean-per-example gradient, then let the
                // enclosing mini-batch apply AdamW once. This avoids one full optimizer update
                // per target token while preserving every completion token and its context.
                val longSampleRandom = Random(samplingSeed + exampleIndex.toLong())
                val sampledPrefix = if (scheduledSamplingProbability > 0.0f) {
                    ArrayList<Int>(promptTokenIds.size + completionTokenIds.size).apply {
                        promptTokenIds.forEach { add(it) }
                    }
                } else {
                    null
                }
                val targetScale = 1.0f / completionTokenIds.size.toFloat()
                for (targetIndex in completionTokenIds.indices) {
                    if (targetIndex and 7 == 0) cancellationCheck?.invoke()
                    val context = sampledPrefix?.takeLast(config.contextLength)?.toIntArray()
                        ?: contextFor(promptTokenIds, completionTokenIds, targetIndex)
                    val targetToken = completionTokenIds[targetIndex]
                    val selectedToken = if (sampledPrefix != null &&
                        longSampleRandom.nextFloat() < scheduledSamplingProbability
                    ) {
                        val predictedToken = predictNext(context)
                        if (endOfSequenceTokenId == null || predictedToken != endOfSequenceTokenId) {
                            predictedToken
                        } else {
                            targetToken
                        }
                    } else {
                        targetToken
                    }
                    val tokenGradients = computeGradients(context, targetToken).arrays()
                    require(tokenGradients.size == accumulatedArrays.size)
                    for (groupIndex in accumulatedArrays.indices) {
                        val target = accumulatedArrays[groupIndex]
                        val source = tokenGradients[groupIndex]
                        require(target.size == source.size)
                        for (parameterIndex in target.indices) {
                            target[parameterIndex] += source[parameterIndex] * targetScale
                        }
                    }
                    sampledPrefix?.add(selectedToken)
                }
            }
        }

        val scale = 1.0f / examples.size.toFloat()
        for (array in accumulatedArrays) {
            for (index in array.indices) array[index] *= scale
        }
        cancellationCheck?.invoke()
        applyGradients(accumulated, learningRate, weightDecay)
        cancellationCheck?.invoke()
    }

    /**
     * Builds a causal prefix with a deterministic fraction of previous gold tokens replaced
     * by greedy predictions from the current KN-004 weights. Gold targets remain unchanged,
     * teaching the decoder to recover when its own generated output diverges.
     */
    private fun buildScheduledSamplingContext(
        promptTokenIds: IntArray,
        completionTokenIds: IntArray,
        replacementProbability: Float,
        random: Random,
        endOfSequenceTokenId: Int?,
        cancellationCheck: (() -> Unit)?
    ): IntArray {
        val previousTokenCount = completionTokenIds.lastIndex
        if (replacementProbability <= 0.0f || previousTokenCount <= 0) {
            return promptTokenIds + completionTokenIds.copyOfRange(0, previousTokenCount)
        }
        val session = newGenerationSession(promptTokenIds)
        val sampledPreviousTokens = IntArray(previousTokenCount)
        for (index in 0 until previousTokenCount) {
            if (index and 7 == 0) cancellationCheck?.invoke()
            val goldToken = completionTokenIds[index]
            val selectedToken = if (random.nextFloat() < replacementProbability) {
                val modelToken = session.predictNext()
                if (endOfSequenceTokenId == null || modelToken != endOfSequenceTokenId) {
                    modelToken
                } else {
                    goldToken
                }
            } else {
                goldToken
            }
            sampledPreviousTokens[index] = selectedToken
            session.appendToken(selectedToken)
        }
        return promptTokenIds + sampledPreviousTokens
    }

    internal fun evaluateSequenceLoss(
        contextTokenIds: IntArray,
        targetPositions: IntArray,
        targetTokenIds: IntArray
    ): Double {
        validateContext(contextTokenIds)
        validateSequenceTargets(contextTokenIds, targetPositions, targetTokenIds)
        val retainAllPositions = targetPositions.size > 1 ||
            targetPositions[0] != contextTokenIds.lastIndex
        val pass = forward(contextTokenIds, retainPositionProbabilities = retainAllPositions)
        var total = 0.0
        for (index in targetPositions.indices) {
            val probabilities = pass.probabilitiesByPosition?.get(targetPositions[index])
                ?: pass.probabilities
            total -= ln(max(probabilities[targetTokenIds[index]].toDouble(), 1.0e-12))
        }
        return total / targetPositions.size.toDouble()
    }

    internal fun checkSequenceGradients(
        contextTokenIds: IntArray,
        targetPositions: IntArray,
        targetTokenIds: IntArray,
        epsilon: Double = 0.005,
        maxCoordinatesPerGroup: Int = 2
    ): GradientCheckReport {
        validateContext(contextTokenIds)
        validateSequenceTargets(contextTokenIds, targetPositions, targetTokenIds)
        require(epsilon in 0.00001..0.01)
        require(maxCoordinatesPerGroup in 1..8)
        val gradients = computeSequenceGradients(contextTokenIds, targetPositions, targetTokenIds)
        return gradientCheckReport(gradients, epsilon, maxCoordinatesPerGroup) {
            evaluateSequenceLoss(contextTokenIds, targetPositions, targetTokenIds)
        }
    }

    private fun trainCompletionPassValidated(
        promptTokenIds: IntArray,
        completionTokenIds: IntArray,
        learningRate: Float,
        weightDecay: Float,
        cancellationCheck: (() -> Unit)?,
        scheduledSamplingProbability: Float = 0.0f,
        samplingSeed: Long = 7L,
        endOfSequenceTokenId: Int? = null
    ) {
        require(scheduledSamplingProbability.isFinite() &&
            scheduledSamplingProbability in 0.0f..0.5f)
        if (scheduledSamplingProbability <= 0.0f) {
            for (index in completionTokenIds.indices) {
                if (index and 15 == 0) cancellationCheck?.invoke()
                trainOne(
                    contextFor(promptTokenIds, completionTokenIds, index),
                    completionTokenIds[index],
                    learningRate,
                    weightDecay
                )
            }
            return
        }

        require(endOfSequenceTokenId == null || endOfSequenceTokenId in 0 until config.vocabularySize)
        val random = Random(samplingSeed)
        val sampledPrefix = ArrayList<Int>(promptTokenIds.size + completionTokenIds.size)
        promptTokenIds.forEach(sampledPrefix::add)
        for (index in completionTokenIds.indices) {
            if (index and 7 == 0) cancellationCheck?.invoke()
            val context = sampledPrefix.takeLast(config.contextLength).toIntArray()
            val goldToken = completionTokenIds[index]
            val selectedToken = if (random.nextFloat() < scheduledSamplingProbability) {
                val predictedToken = predictNext(context)
                if (endOfSequenceTokenId == null || predictedToken != endOfSequenceTokenId) {
                    predictedToken
                } else {
                    goldToken
                }
            } else {
                goldToken
            }
            trainOne(context, goldToken, learningRate, weightDecay)
            sampledPrefix += selectedToken
        }
    }

    internal fun checkGradients(
        contextTokenIds: IntArray,
        targetTokenId: Int,
        epsilon: Double = 0.005,
        maxCoordinatesPerGroup: Int = 2
    ): GradientCheckReport {
        validateContext(contextTokenIds)
        require(targetTokenId in 0 until config.vocabularySize)
        require(epsilon in 0.00001..0.01)
        require(maxCoordinatesPerGroup in 1..8)
        return gradientCheckReport(
            computeGradients(contextTokenIds, targetTokenId),
            epsilon,
            maxCoordinatesPerGroup
        ) { singleLoss(contextTokenIds, targetTokenId) }
    }

    private fun gradientCheckReport(
        gradients: ParameterSet,
        epsilon: Double,
        maxCoordinatesPerGroup: Int,
        loss: () -> Double
    ): GradientCheckReport {
        val parameterGroups = parameters.namedArrays()
        val gradientGroups = gradients.namedArrays()
        require(parameterGroups.map { it.first } == gradientGroups.map { it.first })

        var maxAbsolute = 0.0
        var maxRelative = 0.0
        var checked = 0
        val checkedByGroup = linkedMapOf<String, Int>()
        for (groupIndex in parameterGroups.indices) {
            val (name, values) = parameterGroups[groupIndex]
            val gradient = gradientGroups[groupIndex].second
            val selected = selectCoordinates(gradient, maxCoordinatesPerGroup)
            require(selected.isNotEmpty()) { "Grupo sem coordenadas: $name" }
            for (parameterIndex in selected) {
                val original = values[parameterIndex]
                try {
                    values[parameterIndex] = (original.toDouble() + epsilon).toFloat()
                    val plus = loss()
                    values[parameterIndex] = (original.toDouble() - epsilon).toFloat()
                    val minus = loss()
                    val numeric = (plus - minus) / (2.0 * epsilon)
                    val analytic = gradient[parameterIndex].toDouble()
                    require(numeric.isFinite() && analytic.isFinite())
                    val absolute = abs(numeric - analytic)
                    val scale = max(
                        GRADIENT_CHECK_RELATIVE_ERROR_FLOOR,
                        abs(numeric) + abs(analytic)
                    )
                    maxAbsolute = max(maxAbsolute, absolute)
                    maxRelative = max(maxRelative, absolute / scale)
                    checked++
                } finally {
                    values[parameterIndex] = original
                }
            }
            checkedByGroup[name] = selected.size
        }
        require(checked > 0 && checkedByGroup.size == parameterGroups.size)
        return GradientCheckReport(maxAbsolute, maxRelative, checked, checkedByGroup)
    }

    internal fun parameterFingerprint(): String {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { data ->
            for (array in parameters.arrays()) writeFloatArray(data, array)
        }
        return MessageDigest.getInstance("SHA-256").digest(buffer.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Exact serialized size, including the model-level SHA-256 trailer. */
    internal fun checkpointEncodedSizeBytes(): Long {
        val first = requireNotNull(firstMoment) {
            "Modelo KN-004 compactado para inferência: estados AdamW não estão carregados."
        }
        val second = requireNotNull(secondMoment) {
            "Modelo KN-004 compactado para inferência: estados AdamW não estão carregados."
        }
        val sets = listOf(parameters, first, second)
        val payloadBytes = 56L + sets.sumOf { set ->
            set.arrays().sumOf { array ->
                Int.SIZE_BYTES.toLong() + array.size.toLong() * Float.SIZE_BYTES.toLong()
            }
        }
        val encodedBytes = payloadBytes + CHECKSUM_BYTES.toLong()
        require(encodedBytes <= MAX_CHECKPOINT_BYTES.toLong()) {
            "Checkpoint KN-004 excede o limite de bytes."
        }
        return encodedBytes
    }

    /**
     * Streams the model and its checksum directly to the destination. This avoids creating
     * a full serialized-model byte array while saving a checkpoint on memory-constrained devices.
     */
    fun writeCheckpoint(output: OutputStream) {
        val first = requireNotNull(firstMoment) {
            "Modelo KN-004 compactado para inferência: estados AdamW não estão carregados."
        }
        val second = requireNotNull(secondMoment) {
            "Modelo KN-004 compactado para inferência: estados AdamW não estão carregados."
        }
        checkpointEncodedSizeBytes()
        val digest = MessageDigest.getInstance("SHA-256")
        val digestOutput = DigestOutputStream(output, digest)
        val data = DataOutputStream(digestOutput)
        data.writeInt(CHECKPOINT_MAGIC)
        data.writeInt(CHECKPOINT_VERSION)
        data.writeInt(config.vocabularySize)
        data.writeInt(config.contextLength)
        data.writeInt(config.embeddingSize)
        data.writeInt(config.headCount)
        data.writeInt(config.feedForwardSize)
        data.writeInt(config.depth)
        data.writeLong(config.seed)
        data.writeLong(trainingSteps)
        data.writeLong(optimizerSteps)
        listOf(parameters, first, second).forEach { set ->
            set.arrays().forEach { writeFloatArray(data, it) }
        }
        data.flush()
        output.write(digest.digest())
        output.flush()
    }

    fun generate(
        prefixTokenIds: IntArray,
        maxNewTokens: Int,
        endTokenId: Int? = null
    ): IntArray {
        require(prefixTokenIds.isNotEmpty())
        require(prefixTokenIds.all { it in 0 until config.vocabularySize })
        require(prefixTokenIds.size <= config.contextLength)
        require(maxNewTokens in 0..4096)
        require(endTokenId == null || endTokenId in 0 until config.vocabularySize)
        val session = newGenerationSession(prefixTokenIds)
        repeat(maxNewTokens) {
            val next = session.predictNext()
            if (next == endTokenId && endTokenId != null) return session.outputTokenIds()
            session.appendToken(next)
        }
        return session.outputTokenIds()
    }

    /**
     * Diagnostic beam decoder. It is deliberately separate from generate(): a candidate
     * decoder must demonstrate better VALIDATION behavior before becoming the runtime default.
     * EOS hypotheses are retained separately so a short finished path cannot evict every
     * still-growing path from the active beam.
     */
    internal fun generateBeamSearch(
        prefixTokenIds: IntArray,
        maxNewTokens: Int,
        endTokenId: Int? = null,
        beamWidth: Int = 4,
        candidatesPerBeam: Int = 8,
        lengthPenalty: Double = 0.6,
        cancellationCheck: (() -> Unit)? = null
    ): IntArray {
        require(prefixTokenIds.isNotEmpty())
        require(prefixTokenIds.all { it in 0 until config.vocabularySize })
        require(prefixTokenIds.size <= config.contextLength)
        require(maxNewTokens in 0..4096)
        require(endTokenId == null || endTokenId in 0 until config.vocabularySize)
        require(beamWidth in 1..16)
        require(candidatesPerBeam in 1..64)
        require(lengthPenalty.isFinite() && lengthPenalty in 0.0..2.0)
        if (maxNewTokens == 0) return intArrayOf()

        data class ActiveBeam(
            val session: GenerationSession,
            val generated: IntArray,
            val pathKey: String,
            val logProbability: Double
        )
        data class Expansion(
            val parent: ActiveBeam,
            val token: Int,
            val logProbability: Double,
            val score: Double,
            val finished: Boolean
        )
        data class FinishedBeam(
            val generated: IntArray,
            val logProbability: Double,
            val endedWithEos: Boolean,
            val score: Double,
            val pathKey: String
        )

        fun normalizedScore(generatedLength: Int, logProbability: Double): Double {
            val length = generatedLength.coerceAtLeast(1)
            val penalty = ((5.0 + length.toDouble()) / 6.0).pow(lengthPenalty)
            return logProbability / penalty
        }

        // Retain only the best K token IDs. Sorting every vocabulary entry at every beam
        // expansion allocated a full index list even though only a handful of tokens survived.
        fun topTokenIds(probabilities: FloatArray, limit: Int): MutableList<Int> {
            val selected = ArrayList<Int>(minOf(limit, probabilities.size))
            for (token in probabilities.indices) {
                var insertionIndex = selected.size
                for (index in selected.indices) {
                    val current = selected[index]
                    val candidateProbability = probabilities[token]
                    val currentProbability = probabilities[current]
                    if (
                        candidateProbability > currentProbability ||
                        (candidateProbability == currentProbability && token < current)
                    ) {
                        insertionIndex = index
                        break
                    }
                }
                if (insertionIndex < limit) {
                    selected.add(insertionIndex, token)
                    if (selected.size > limit) selected.removeAt(selected.lastIndex)
                } else if (selected.size < limit) {
                    selected.add(token)
                }
            }
            return selected
        }

        val expansionComparator = compareByDescending<Expansion> { it.score }
            .thenBy { it.parent.pathKey }
            .thenBy { it.token }
        val finishedComparator = compareByDescending<FinishedBeam> { it.score }
            .thenBy { it.pathKey }

        var active = listOf(
            ActiveBeam(
                session = newGenerationSession(prefixTokenIds),
                generated = intArrayOf(),
                pathKey = "",
                logProbability = 0.0
            )
        )
        val completed = mutableListOf<FinishedBeam>()

        for (step in 0 until maxNewTokens) {
            cancellationCheck?.invoke()
            val expansions = ArrayList<Expansion>(active.size * (candidatesPerBeam + 1))
            active.forEach { beam ->
                cancellationCheck?.invoke()
                val probabilities = beam.session.nextTokenProbabilities()
                val candidates = topTokenIds(probabilities, candidatesPerBeam)
                if (endTokenId != null && endTokenId !in candidates) {
                    candidates += endTokenId
                }
                for (token in candidates) {
                    val finished = endTokenId != null && token == endTokenId
                    val logProbability = beam.logProbability +
                        ln(max(probabilities[token].toDouble(), 1.0e-30))
                    expansions += Expansion(
                        parent = beam,
                        token = token,
                        logProbability = logProbability,
                        score = normalizedScore(beam.generated.size + 1, logProbability),
                        finished = finished
                    )
                }
            }

            expansions.asSequence()
                .filter { it.finished }
                .map {
                    // Parent token arrays are immutable: completed beams can share them safely.
                    FinishedBeam(
                        generated = it.parent.generated,
                        logProbability = it.logProbability,
                        endedWithEos = true,
                        score = it.score,
                        pathKey = it.parent.pathKey
                    )
                }
                .forEach(completed::add)
            completed.sortWith(finishedComparator)
            while (completed.size > beamWidth) completed.removeAt(completed.lastIndex)

            active = expansions.asSequence()
                .filterNot { it.finished }
                .sortedWith(expansionComparator)
                .take(beamWidth)
                .map { candidate ->
                    val parent = candidate.parent
                    val fork = parent.session.fork()
                    fork.appendToken(candidate.token)
                    ActiveBeam(
                        session = fork,
                        generated = parent.generated + candidate.token,
                        pathKey = if (parent.pathKey.isEmpty()) {
                            candidate.token.toString()
                        } else {
                            parent.pathKey + "," + candidate.token
                        },
                        logProbability = candidate.logProbability
                    )
                }
                .toList()
            if (active.isEmpty()) break
        }

        val unfinished = active.map { beam ->
            FinishedBeam(
                generated = beam.generated,
                logProbability = beam.logProbability,
                endedWithEos = false,
                score = normalizedScore(beam.generated.size, beam.logProbability),
                pathKey = beam.pathKey
            )
        }
        return (completed + unfinished)
            .maxWithOrNull(compareBy<FinishedBeam> { it.score }.thenBy { it.pathKey })
            ?.generated
            ?.copyOf()
            ?: intArrayOf()
    }

    fun newGenerationSession(prefixTokenIds: IntArray): GenerationSession =
        GenerationSession(prefixTokenIds.copyOf())

    /**
     * Incremental generation with one independent key/value cache for every KN-004 block.
     * RoPE positions remain absolute as the oldest entry is evicted from the sliding window.
     * Caches are transient and are never serialized into model checkpoints.
     */
    internal inner class GenerationSession internal constructor(
        prefixTokenIds: IntArray,
        copyFrom: GenerationSession? = null
    ) {
        private val outputTokens = ArrayList<Int>(prefixTokenIds.size + 64)
        private val contextTokens = ArrayList<Int>(config.contextLength)
        private val keyCaches = List(config.depth) {
            ArrayList<FloatArray>(config.contextLength)
        }
        private val valueCaches = List(config.depth) {
            ArrayList<FloatArray>(config.contextLength)
        }
        private var nextAbsolutePosition = 0
        private var latestProbabilities: FloatArray? = null

        init {
            val source = copyFrom
            if (source == null) {
                require(prefixTokenIds.isNotEmpty()) { "O prefixo da sessão KV está vazio." }
                require(prefixTokenIds.size <= config.contextLength) {
                    "O prefixo excede a janela de contexto KN-004."
                }
                require(prefixTokenIds.all { it in 0 until config.vocabularySize }) {
                    "O prefixo contém um token fora do vocabulário."
                }
                prefixTokenIds.forEach(::appendInternal)
            } else {
                require(prefixTokenIds.isEmpty()) {
                    "Uma cópia de sessão KV não pode receber um segundo prefixo."
                }
                outputTokens.addAll(source.outputTokens)
                contextTokens.addAll(source.contextTokens)
                // Cached KV vectors are immutable after insertion. Copy only each
                // layer's bounded list so sibling beams share prefix vectors safely,
                // while appending/eviction remains isolated per generation branch.
                source.keyCaches.forEachIndexed { layer, entries ->
                    entries.forEach { keyCaches[layer] += it }
                }
                source.valueCaches.forEachIndexed { layer, entries ->
                    entries.forEach { valueCaches[layer] += it }
                }
                nextAbsolutePosition = source.nextAbsolutePosition
                latestProbabilities = source.latestProbabilities?.copyOf()
                require(keyCaches.all { it.size == contextTokens.size } &&
                    valueCaches.all { it.size == contextTokens.size }) {
                    "A sessão KV copiada não preservou os caches por bloco."
                }
            }
        }

        /** Independent continuation branch for bounded autoregressive candidate search. */
        internal fun fork(): GenerationSession = GenerationSession(IntArray(0), this)

        fun appendToken(tokenId: Int) {
            require(tokenId in 0 until config.vocabularySize)
            appendInternal(tokenId)
        }

        fun nextTokenProbabilities(): FloatArray =
            requireNotNull(latestProbabilities) {
                "A sessão KV ainda não processou nenhum token."
            }.copyOf()

        fun predictNext(): Int {
            val probabilities = nextTokenProbabilities()
            var best = 0
            for (index in 1 until probabilities.size) {
                if (probabilities[index] > probabilities[best]) best = index
            }
            return best
        }

        fun outputTokenIds(): IntArray = outputTokens.toIntArray()

        fun contextTokenIds(): IntArray = contextTokens.toIntArray()

        internal fun cachedTokenCount(layerIndex: Int): Int {
            require(layerIndex in 0 until config.depth)
            return keyCaches[layerIndex].size
        }

        internal fun processedTokenCount(): Int = nextAbsolutePosition

        private fun appendInternal(tokenId: Int) {
            outputTokens += tokenId
            val evicted = contextTokens.size == config.contextLength
            if (evicted) {
                contextTokens.removeAt(0)
                contextTokens += tokenId
                // Rebuild the retained window because its earliest states previously attended
                // to the evicted token. Keep monotonic absolute positions while using a local
                // cache index for the bounded KV arrays.
                keyCaches.forEach { it.clear() }
                valueCaches.forEach { it.clear() }
                latestProbabilities = null
                val firstRetainedAbsolutePosition =
                    nextAbsolutePosition - contextTokens.size + 1
                contextTokens.forEachIndexed { cachePosition, cachedToken ->
                    processTokenIntoCache(
                        cachedToken,
                        firstRetainedAbsolutePosition + cachePosition,
                        cachePosition
                    )
                }
            } else {
                contextTokens += tokenId
                processTokenIntoCache(
                    tokenId,
                    nextAbsolutePosition,
                    contextTokens.lastIndex
                )
            }
            nextAbsolutePosition++
            require(keyCaches.all { it.size == contextTokens.size } &&
                valueCaches.all { it.size == contextTokens.size }) {
                "Os caches KV KN-004 divergiram do contexto ativo."
            }
        }

        private fun processTokenIntoCache(
            tokenId: Int,
            position: Int,
            cachePosition: Int
        ) {
            val d = config.embeddingSize
            val f = config.feedForwardSize
            val heads = config.headCount
            val headDim = d / heads
            val tokenOffset = tokenId * d
            var hidden = FloatArray(d) { dimension ->
                parameters.tokenEmbeddings[tokenOffset + dimension]
            }

            for (layerIndex in 0 until config.depth) {
                val block = parameters.blocks[layerIndex]
                val normalized = layerNorm(
                    hidden,
                    block.normAttentionGamma,
                    block.normAttentionBeta
                )
                val query = linear(normalized.values, block.queryWeights, d, d)
                rotateInPlace(query, position, heads)
                val key = linear(normalized.values, block.keyWeights, d, d)
                rotateInPlace(key, position, heads)
                val value = linear(normalized.values, block.valueWeights, d, d)

                val keyCache = keyCaches[layerIndex]
                val valueCache = valueCaches[layerIndex]
                keyCache += key
                valueCache += value
                require(keyCache.size == valueCache.size &&
                    keyCache.size == cachePosition + 1 &&
                    cachePosition in 0 until config.contextLength &&
                    position >= 0) {
                    "O cache KV do bloco $layerIndex ficou inconsistente."
                }

                val attentionConcat = FloatArray(d)
                for (head in 0 until heads) {
                    val headOffset = head * headDim
                    val scores = FloatArray(keyCache.size)
                    var maximum = Float.NEGATIVE_INFINITY
                    for (cachePosition in keyCache.indices) {
                        var score = 0.0f
                        for (dimension in 0 until headDim) {
                            val feature = headOffset + dimension
                            score += query[feature] * keyCache[cachePosition][feature]
                        }
                        scores[cachePosition] =
                            score / sqrt(headDim.toDouble()).toFloat()
                        if (scores[cachePosition] > maximum) maximum = scores[cachePosition]
                    }
                    val weights = FloatArray(scores.size)
                    var denominator = 0.0
                    for (cachePosition in scores.indices) {
                        val weight = exp((scores[cachePosition] - maximum).toDouble())
                        weights[cachePosition] = weight.toFloat()
                        denominator += weight
                    }
                    require(denominator.isFinite() && denominator > 0.0)
                    for (cachePosition in scores.indices) {
                        val weight = (weights[cachePosition].toDouble() / denominator).toFloat()
                        val cachedValue = valueCache[cachePosition]
                        for (dimension in 0 until headDim) {
                            val feature = headOffset + dimension
                            attentionConcat[feature] += weight * cachedValue[feature]
                        }
                    }
                }

                val attentionProjection =
                    linear(attentionConcat, block.attentionOutputWeights, d, d)
                val residualAfterAttention = FloatArray(d) { dimension ->
                    hidden[dimension] + attentionProjection[dimension]
                }
                val normalizedMlp = layerNorm(
                    residualAfterAttention,
                    block.normFeedForwardGamma,
                    block.normFeedForwardBeta
                )
                val gate = linear(normalizedMlp.values, block.gateWeights, d, f)
                val up = linear(normalizedMlp.values, block.upWeights, d, f)
                val gated = FloatArray(f) { unit -> silu(gate[unit]) * up[unit] }
                val ffnOutput = linear(gated, block.downWeights, f, d)
                hidden = FloatArray(d) { dimension ->
                    residualAfterAttention[dimension] + ffnOutput[dimension]
                }
            }

            val logits = linear(hidden, parameters.outputWeights, d, config.vocabularySize)
            for (token in logits.indices) logits[token] += parameters.outputBias[token]
            latestProbabilities = softmax(logits)
        }
    }

    private fun validateCompletion(prompt: IntArray, completion: IntArray) {
        require(prompt.isNotEmpty() && completion.isNotEmpty())
        require(prompt.all { it in 0 until config.vocabularySize })
        require(completion.all { it in 0 until config.vocabularySize })
        require(prompt.size.toLong() + completion.size.toLong() <= MAX_TRAINING_TOKENS)
    }

    private fun validateContext(context: IntArray) {
        require(context.isNotEmpty() && context.size <= config.contextLength) {
            "Contexto vazio ou acima do limite KN-004."
        }
        require(context.all { it in 0 until config.vocabularySize })
    }

    private fun contextFor(prompt: IntArray, completion: IntArray, targetIndex: Int): IntArray {
        val totalSize = prompt.size + targetIndex
        val start = max(0, totalSize - config.contextLength)
        val result = IntArray(totalSize - start)
        for (index in result.indices) {
            val sourceIndex = start + index
            result[index] = if (sourceIndex < prompt.size) {
                prompt[sourceIndex]
            } else {
                completion[sourceIndex - prompt.size]
            }
        }
        require(result.isNotEmpty() && result.size <= config.contextLength)
        return result
    }

    private fun forward(
        contextTokenIds: IntArray,
        firstAbsolutePosition: Int = 0,
        retainPositionProbabilities: Boolean = false
    ): ForwardPass {
        validateContext(contextTokenIds)
        require(firstAbsolutePosition >= 0)
        require(firstAbsolutePosition <= Int.MAX_VALUE - contextTokenIds.size)
        val d = config.embeddingSize
        val v = config.vocabularySize
        val f = config.feedForwardSize
        val h = config.headCount
        val headDim = d / h
        val length = contextTokenIds.size

        val embeddings = Array(length) { position ->
            val token = contextTokenIds[position]
            FloatArray(d) { dimension ->
                parameters.tokenEmbeddings[token * d + dimension]
            }
        }
        var current = Array(length) { embeddings[it].copyOf() }
        val blockPasses = ArrayList<BlockForward>(config.depth)

        for (layerIndex in 0 until config.depth) {
            val block = parameters.blocks[layerIndex]
            val normalizedAttention = Array(length) { FloatArray(d) }
            val normalizedAttentionXhat = Array(length) { FloatArray(d) }
            val normalizedAttentionInverseStd = FloatArray(length)
            for (position in 0 until length) {
                val norm = layerNorm(
                    current[position], block.normAttentionGamma, block.normAttentionBeta
                )
                normalizedAttention[position] = norm.values
                normalizedAttentionXhat[position] = norm.xhat
                normalizedAttentionInverseStd[position] = norm.inverseStandardDeviation
            }

            val queryRotated = Array(length) { position ->
                linear(normalizedAttention[position], block.queryWeights, d, d)
                    .also { rotateInPlace(it, firstAbsolutePosition + position, h) }
            }
            val keysRotated = Array(length) { position ->
                linear(normalizedAttention[position], block.keyWeights, d, d)
                    .also { rotateInPlace(it, firstAbsolutePosition + position, h) }
            }
            val values = Array(length) { position ->
                linear(normalizedAttention[position], block.valueWeights, d, d)
            }

            val attentionWeights = Array(length) { Array(h) { FloatArray(length) } }
            val attentionConcat = Array(length) { FloatArray(d) }
            val scale = (1.0 / sqrt(headDim.toDouble())).toFloat()
            for (queryPosition in 0 until length) {
                for (head in 0 until h) {
                    val offset = head * headDim
                    val scores = FloatArray(queryPosition + 1)
                    var maximum = Float.NEGATIVE_INFINITY
                    for (keyPosition in 0..queryPosition) {
                        var score = 0.0f
                        for (dimension in 0 until headDim) {
                            val feature = offset + dimension
                            score += queryRotated[queryPosition][feature] *
                                keysRotated[keyPosition][feature]
                        }
                        scores[keyPosition] = score * scale
                        if (scores[keyPosition] > maximum) maximum = scores[keyPosition]
                    }
                    var denominator = 0.0
                    for (keyPosition in 0..queryPosition) {
                        val probability = exp(
                            (scores[keyPosition] - maximum).toDouble()
                        )
                        attentionWeights[queryPosition][head][keyPosition] =
                            probability.toFloat()
                        denominator += probability
                    }
                    require(denominator.isFinite() && denominator > 0.0)
                    for (keyPosition in 0..queryPosition) {
                        val probability =
                            (attentionWeights[queryPosition][head][keyPosition].toDouble() /
                                denominator).toFloat()
                        attentionWeights[queryPosition][head][keyPosition] = probability
                        for (dimension in 0 until headDim) {
                            val feature = offset + dimension
                            attentionConcat[queryPosition][feature] +=
                                probability * values[keyPosition][feature]
                        }
                    }
                }
            }

            val residualAfterAttention = Array(length) { position ->
                val projection = linear(attentionConcat[position], block.attentionOutputWeights, d, d)
                FloatArray(d) { dimension ->
                    current[position][dimension] + projection[dimension]
                }
            }
            val normalizedMlp = Array(length) { FloatArray(d) }
            val normalizedMlpXhat = Array(length) { FloatArray(d) }
            val normalizedMlpInverseStd = FloatArray(length)
            val gatePreActivation = Array(length) { FloatArray(f) }
            val upProjection = Array(length) { FloatArray(f) }
            val siluGate = Array(length) { FloatArray(f) }
            val gatedIntermediate = Array(length) { FloatArray(f) }
            val output = Array(length) { FloatArray(d) }

            for (position in 0 until length) {
                val norm = layerNorm(
                    residualAfterAttention[position],
                    block.normFeedForwardGamma,
                    block.normFeedForwardBeta
                )
                normalizedMlp[position] = norm.values
                normalizedMlpXhat[position] = norm.xhat
                normalizedMlpInverseStd[position] = norm.inverseStandardDeviation
                gatePreActivation[position] = linear(norm.values, block.gateWeights, d, f)
                upProjection[position] = linear(norm.values, block.upWeights, d, f)
                siluGate[position] = FloatArray(f) { unit ->
                    silu(gatePreActivation[position][unit])
                }
                gatedIntermediate[position] = FloatArray(f) { unit ->
                    siluGate[position][unit] * upProjection[position][unit]
                }
                val ffnOutput = linear(gatedIntermediate[position], block.downWeights, f, d)
                for (dimension in 0 until d) {
                    output[position][dimension] =
                        residualAfterAttention[position][dimension] + ffnOutput[dimension]
                }
            }

            blockPasses += BlockForward(
                input = current,
                normalizedAttention = normalizedAttention,
                normalizedAttentionXhat = normalizedAttentionXhat,
                normalizedAttentionInverseStd = normalizedAttentionInverseStd,
                queryRotated = queryRotated,
                keysRotated = keysRotated,
                values = values,
                attentionWeights = attentionWeights,
                attentionConcat = attentionConcat,
                residualAfterAttention = residualAfterAttention,
                normalizedMlp = normalizedMlp,
                normalizedMlpXhat = normalizedMlpXhat,
                normalizedMlpInverseStd = normalizedMlpInverseStd,
                gatePreActivation = gatePreActivation,
                upProjection = upProjection,
                siluGate = siluGate,
                gatedIntermediate = gatedIntermediate,
                output = output
            )
            current = output
        }

        fun outputProbabilities(position: Int): FloatArray {
            val logits = linear(current[position], parameters.outputWeights, d, v)
            for (token in logits.indices) logits[token] += parameters.outputBias[token]
            return softmax(logits)
        }
        val probabilitiesByPosition = if (retainPositionProbabilities) {
            Array(length, ::outputProbabilities)
        } else {
            null
        }
        val probabilities = probabilitiesByPosition?.last()
            ?: outputProbabilities(length - 1)
        return ForwardPass(embeddings, blockPasses, probabilities, probabilitiesByPosition)
    }

    private fun computeGradients(contextTokenIds: IntArray, targetTokenId: Int): ParameterSet =
        computeSequenceGradients(
            contextTokenIds,
            intArrayOf(contextTokenIds.lastIndex),
            intArrayOf(targetTokenId)
        )

    private fun computeSequenceGradients(
        contextTokenIds: IntArray,
        targetPositions: IntArray,
        targetTokenIds: IntArray
    ): ParameterSet {
        validateContext(contextTokenIds)
        validateSequenceTargets(contextTokenIds, targetPositions, targetTokenIds)
        val retainAllPositions = targetPositions.size > 1 ||
            targetPositions[0] != contextTokenIds.lastIndex
        val pass = forward(contextTokenIds, retainPositionProbabilities = retainAllPositions)
        val d = config.embeddingSize
        val v = config.vocabularySize
        val f = config.feedForwardSize
        val h = config.headCount
        val headDim = d / h
        val length = contextTokenIds.size
        val gradients = zeroParameters(config)
        var dLayerOutput = Array(length) { FloatArray(d) }
        val probabilitiesByPosition = pass.probabilitiesByPosition
        val targetScale = 1.0f / targetPositions.size.toFloat()

        // Each output position predicts its own next token. Causal attention means
        // all predictions can share one forward pass without seeing future tokens.
        for (targetIndex in targetPositions.indices) {
            val position = targetPositions[targetIndex]
            val probabilities = probabilitiesByPosition?.get(position) ?: pass.probabilities
            val dLogits = probabilities.copyOf()
            dLogits[targetTokenIds[targetIndex]] -= 1.0f
            for (token in dLogits.indices) dLogits[token] *= targetScale
            val hidden = pass.blocks.last().output[position]
            for (dimension in 0 until d) {
                val offset = dimension * v
                for (token in 0 until v) {
                    val gradient = dLogits[token]
                    gradients.outputWeights[offset + token] += hidden[dimension] * gradient
                    dLayerOutput[position][dimension] +=
                        parameters.outputWeights[offset + token] * gradient
                }
            }
            for (token in dLogits.indices) {
                gradients.outputBias[token] += dLogits[token]
            }
        }

        for (layerIndex in config.depth - 1 downTo 0) {
            val block = parameters.blocks[layerIndex]
            val blockPass = pass.blocks[layerIndex]
            val blockGradient = gradients.blocks[layerIndex]
            val dResidualAfterAttention = Array(length) { FloatArray(d) }
            val dNormalizedMlp = Array(length) { FloatArray(d) }

            // Reverse the SwiGLU feed-forward path for every position.
            for (position in 0 until length) {
                val dHidden = dLayerOutput[position]
                val dGated = FloatArray(f)
                for (dimension in 0 until d) {
                    val offset = dimension * f
                    for (unit in 0 until f) {
                        blockGradient.downWeights[unit * d + dimension] +=
                            blockPass.gatedIntermediate[position][unit] * dHidden[dimension]
                        dGated[unit] += block.downWeights[unit * d + dimension] *
                            dHidden[dimension]
                    }
                }

                val dGate = FloatArray(f)
                val dUp = FloatArray(f)
                for (unit in 0 until f) {
                    dGate[unit] = dGated[unit] *
                        blockPass.upProjection[position][unit] *
                        siluDerivative(blockPass.gatePreActivation[position][unit])
                    dUp[unit] = dGated[unit] * blockPass.siluGate[position][unit]
                }
                for (dimension in 0 until d) {
                    val offset = dimension * f
                    for (unit in 0 until f) {
                        blockGradient.gateWeights[offset + unit] +=
                            blockPass.normalizedMlp[position][dimension] * dGate[unit]
                        blockGradient.upWeights[offset + unit] +=
                            blockPass.normalizedMlp[position][dimension] * dUp[unit]
                        dNormalizedMlp[position][dimension] +=
                            block.gateWeights[offset + unit] * dGate[unit] +
                            block.upWeights[offset + unit] * dUp[unit]
                    }
                }

                val dFromNorm = layerNormBackward(
                    xhat = blockPass.normalizedMlpXhat[position],
                    inverseStd = blockPass.normalizedMlpInverseStd[position],
                    gamma = block.normFeedForwardGamma,
                    upstream = dNormalizedMlp[position],
                    dGamma = blockGradient.normFeedForwardGamma,
                    dBeta = blockGradient.normFeedForwardBeta
                )
                for (dimension in 0 until d) {
                    dResidualAfterAttention[position][dimension] =
                        dHidden[dimension] + dFromNorm[dimension]
                }
            }

            // Reverse the attention output projection for each query position.
            val dAttentionConcat = Array(length) { FloatArray(d) }
            for (position in 0 until length) {
                for (inputDimension in 0 until d) {
                    val offset = inputDimension * d
                    for (outputDimension in 0 until d) {
                        blockGradient.attentionOutputWeights[offset + outputDimension] +=
                            blockPass.attentionConcat[position][inputDimension] *
                            dResidualAfterAttention[position][outputDimension]
                        dAttentionConcat[position][inputDimension] +=
                            block.attentionOutputWeights[offset + outputDimension] *
                            dResidualAfterAttention[position][outputDimension]
                    }
                }
            }

            // Causal attention gradients accumulate K/V contributions from all later queries.
            val dQueryRotated = Array(length) { FloatArray(d) }
            val dKeysRotated = Array(length) { FloatArray(d) }
            val dValues = Array(length) { FloatArray(d) }
            val inverseScale = (1.0 / sqrt(headDim.toDouble())).toFloat()

            for (queryPosition in 0 until length) {
                for (head in 0 until h) {
                    val offset = head * headDim
                    val dProbabilities = FloatArray(queryPosition + 1)
                    for (keyPosition in 0..queryPosition) {
                        var derivative = 0.0f
                        val probability = blockPass.attentionWeights[queryPosition][head][keyPosition]
                        for (dimension in 0 until headDim) {
                            val feature = offset + dimension
                            derivative += dAttentionConcat[queryPosition][feature] *
                                blockPass.values[keyPosition][feature]
                            dValues[keyPosition][feature] += probability *
                                dAttentionConcat[queryPosition][feature]
                        }
                        dProbabilities[keyPosition] = derivative
                    }
                    var weightedDerivative = 0.0
                    for (keyPosition in 0..queryPosition) {
                        weightedDerivative +=
                            blockPass.attentionWeights[queryPosition][head][keyPosition].toDouble() *
                            dProbabilities[keyPosition].toDouble()
                    }
                    for (keyPosition in 0..queryPosition) {
                        val probability =
                            blockPass.attentionWeights[queryPosition][head][keyPosition]
                        val dScore = probability *
                            (dProbabilities[keyPosition] - weightedDerivative.toFloat())
                        for (dimension in 0 until headDim) {
                            val feature = offset + dimension
                            dQueryRotated[queryPosition][feature] += dScore *
                                blockPass.keysRotated[keyPosition][feature] * inverseScale
                            dKeysRotated[keyPosition][feature] += dScore *
                                blockPass.queryRotated[queryPosition][feature] * inverseScale
                        }
                    }
                }
            }

            val dNormalizedAttention = Array(length) { FloatArray(d) }
            for (position in 0 until length) {
                val dQueryRaw = dQueryRotated[position].copyOf()
                val dKeyRaw = dKeysRotated[position].copyOf()
                rotateInPlace(dQueryRaw, position, h, inverse = true)
                rotateInPlace(dKeyRaw, position, h, inverse = true)
                for (inputDimension in 0 until d) {
                    val offset = inputDimension * d
                    for (projectionDimension in 0 until d) {
                        val qGradient = dQueryRaw[projectionDimension]
                        val kGradient = dKeyRaw[projectionDimension]
                        val vGradient = dValues[position][projectionDimension]
                        blockGradient.queryWeights[offset + projectionDimension] +=
                            blockPass.normalizedAttention[position][inputDimension] * qGradient
                        blockGradient.keyWeights[offset + projectionDimension] +=
                            blockPass.normalizedAttention[position][inputDimension] * kGradient
                        blockGradient.valueWeights[offset + projectionDimension] +=
                            blockPass.normalizedAttention[position][inputDimension] * vGradient
                        dNormalizedAttention[position][inputDimension] +=
                            block.queryWeights[offset + projectionDimension] * qGradient +
                            block.keyWeights[offset + projectionDimension] * kGradient +
                            block.valueWeights[offset + projectionDimension] * vGradient
                    }
                }
            }

            // Add residual gradient and propagate through the first LayerNorm to embeddings.
            val dBlockInput = Array(length) { FloatArray(d) }
            for (position in 0 until length) {
                val dFromNorm = layerNormBackward(
                    xhat = blockPass.normalizedAttentionXhat[position],
                    inverseStd = blockPass.normalizedAttentionInverseStd[position],
                    gamma = block.normAttentionGamma,
                    upstream = dNormalizedAttention[position],
                    dGamma = blockGradient.normAttentionGamma,
                    dBeta = blockGradient.normAttentionBeta
                )
                val tokenOffset = contextTokenIds[position] * d
                for (dimension in 0 until d) {
                    dBlockInput[position][dimension] =
                        dResidualAfterAttention[position][dimension] + dFromNorm[dimension]
                    if (layerIndex == 0) {
                        gradients.tokenEmbeddings[tokenOffset + dimension] +=
                            dBlockInput[position][dimension]
                    }
                }
            }
            dLayerOutput = dBlockInput
        }

        return gradients
    }

    private fun trainOne(
        contextTokenIds: IntArray,
        targetTokenId: Int,
        learningRate: Float,
        weightDecay: Float
    ) {
        applyGradients(computeGradients(contextTokenIds, targetTokenId), learningRate, weightDecay)
    }

    private fun trainOneSequence(
        contextTokenIds: IntArray,
        targetPositions: IntArray,
        targetTokenIds: IntArray,
        learningRate: Float,
        weightDecay: Float
    ) {
        applyGradients(
            computeSequenceGradients(contextTokenIds, targetPositions, targetTokenIds),
            learningRate,
            weightDecay
        )
    }

    private fun applyGradients(
        gradients: ParameterSet,
        learningRate: Float,
        weightDecay: Float
    ) {
        var squaredNorm = 0.0
        for (array in gradients.arrays()) {
            for (value in array) squaredNorm += value.toDouble() * value.toDouble()
        }
        val norm = sqrt(squaredNorm)
        if (norm > GRADIENT_CLIP_NORM) {
            val scale = GRADIENT_CLIP_NORM / norm
            gradients.arrays().forEach { array ->
                for (index in array.indices) array[index] = (array[index] * scale).toFloat()
            }
        }

        optimizerSteps++
        trainingSteps++
        val beta1Correction = 1.0 - BETA1.power(optimizerSteps)
        val beta2Correction = 1.0 - BETA2.power(optimizerSteps)
        val values = parameters.arrays()
        val gradientArrays = gradients.arrays()
        val first = requireNotNull(firstMoment) {
            "Treinamento KN-004 indisponível: o modelo foi carregado em modo somente inferência."
        }.arrays()
        val second = requireNotNull(secondMoment) {
            "Treinamento KN-004 indisponível: o modelo foi carregado em modo somente inferência."
        }.arrays()
        for (group in values.indices) {
            for (index in values[group].indices) {
                val gradient = gradientArrays[group][index].toDouble()
                first[group][index] =
                    (BETA1 * first[group][index] + (1.0 - BETA1) * gradient).toFloat()
                second[group][index] =
                    (BETA2 * second[group][index] + (1.0 - BETA2) *
                        gradient * gradient).toFloat()
                val firstHat = first[group][index].toDouble() / beta1Correction
                val secondHat = second[group][index].toDouble() / beta2Correction
                val update = firstHat / (sqrt(secondHat) + ADAM_EPSILON) +
                    weightDecay.toDouble() * values[group][index]
                values[group][index] =
                    (values[group][index] - learningRate * update).toFloat()
            }
        }
        require(parameters.arrays().all { values ->
            values.all(Float::isFinite)
        }) { "Treinamento KN-004 produziu pesos não finitos." }
    }

    private fun singleLoss(context: IntArray, target: Int): Double =
        -ln(max(forward(context).probabilities[target].toDouble(), 1.0e-12))

    private fun validateSequenceTargets(
        contextTokenIds: IntArray,
        targetPositions: IntArray,
        targetTokenIds: IntArray
    ) {
        require(targetPositions.isNotEmpty() && targetPositions.size == targetTokenIds.size)
        require(targetPositions.all { it in contextTokenIds.indices })
        require(targetPositions.distinct().size == targetPositions.size)
        require(targetTokenIds.all { it in 0 until config.vocabularySize })
    }

    private fun validateOptimizerArguments(learningRate: Float, weightDecay: Float) {
        require(learningRate.isFinite() && learningRate in 0.000001f..0.05f)
        require(weightDecay.isFinite() && weightDecay in 0.0f..0.1f)
    }

    private fun validateParameterShapes(set: ParameterSet, config: Config) {
        val d = config.embeddingSize
        val v = config.vocabularySize
        val f = config.feedForwardSize
        require(set.blocks.size == config.depth)
        require(set.tokenEmbeddings.size == v * d)
        require(set.outputWeights.size == d * v)
        require(set.outputBias.size == v)
        for (block in set.blocks) {
            val expected = listOf(
                d * d, d * d, d * d, d * d, d, d, d, d,
                d * f, d * f, f * d
            )
            require(block.arrays().map { it.size } == expected) {
                "Dimensões de parâmetros de um bloco KN-004 inválidas."
            }
        }
        require(set.arrays().all { array -> array.all(Float::isFinite) }) {
            "Parâmetros KN-004 contêm valores não finitos."
        }
    }

    private fun selectCoordinates(gradient: FloatArray, maximum: Int): List<Int> {
        if (gradient.isEmpty()) return emptyList()
        val nonZero = gradient.indices.filter {
            abs(gradient[it]) > GRADIENT_CHECK_ZERO_THRESHOLD
        }
        val zero = gradient.indices.filter {
            abs(gradient[it]) <= GRADIENT_CHECK_ZERO_THRESHOLD
        }
        val selected = linkedSetOf<Int>()
        if (nonZero.isNotEmpty()) selected += nonZero[nonZero.size / 2]
        if (zero.isNotEmpty() && selected.size < maximum) selected += zero[zero.size / 2]
        if (selected.isEmpty()) selected += gradient.lastIndex
        var sample = 0
        while (selected.size < minOf(maximum, gradient.size)) {
            val candidate = if (maximum == 1 || gradient.size == 1) {
                gradient.size / 2
            } else {
                sample * (gradient.size - 1) / (maximum - 1)
            }
            selected += candidate
            sample++
        }
        return selected.sorted()
    }

    private fun layerNorm(
        input: FloatArray,
        gamma: FloatArray,
        beta: FloatArray
    ): Normalized {
        val size = input.size
        var mean = 0.0
        input.forEach { mean += it.toDouble() }
        mean /= size.toDouble()
        var variance = 0.0
        input.forEach {
            val centered = it.toDouble() - mean
            variance += centered * centered
        }
        variance /= size.toDouble()
        val inverseStd = (1.0 / sqrt(variance + LAYER_NORM_EPSILON)).toFloat()
        val xhat = FloatArray(size)
        val values = FloatArray(size)
        for (index in 0 until size) {
            xhat[index] = ((input[index].toDouble() - mean) * inverseStd).toFloat()
            values[index] = xhat[index] * gamma[index] + beta[index]
        }
        return Normalized(values, xhat, inverseStd)
    }

    private fun layerNormBackward(
        xhat: FloatArray,
        inverseStd: Float,
        gamma: FloatArray,
        upstream: FloatArray,
        dGamma: FloatArray,
        dBeta: FloatArray
    ): FloatArray {
        val size = xhat.size
        val dxhat = FloatArray(size)
        var sum = 0.0
        var sumXhat = 0.0
        for (index in 0 until size) {
            dGamma[index] += upstream[index] * xhat[index]
            dBeta[index] += upstream[index]
            dxhat[index] = upstream[index] * gamma[index]
            sum += dxhat[index].toDouble()
            sumXhat += dxhat[index].toDouble() * xhat[index].toDouble()
        }
        return FloatArray(size) { index ->
            (inverseStd.toDouble() / size.toDouble() *
                (size.toDouble() * dxhat[index].toDouble() - sum -
                    xhat[index].toDouble() * sumXhat)).toFloat()
        }
    }

    private fun rotateInPlace(
        values: FloatArray,
        position: Int,
        headCount: Int,
        inverse: Boolean = false
    ) {
        val headDim = config.embeddingSize / headCount
        for (head in 0 until headCount) {
            val offset = head * headDim
            for (pair in 0 until headDim / 2) {
                val firstIndex = offset + pair * 2
                val secondIndex = firstIndex + 1
                val exponent = (pair * 2).toDouble() / headDim.toDouble()
                val frequency = 1.0 / Math.pow(ROPE_BASE, exponent)
                val angle = position.toDouble() * frequency
                val cosine = kotlin.math.cos(angle).toFloat()
                val sine = kotlin.math.sin(angle).toFloat()
                val first = values[firstIndex]
                val second = values[secondIndex]
                if (inverse) {
                    values[firstIndex] = first * cosine + second * sine
                    values[secondIndex] = -first * sine + second * cosine
                } else {
                    values[firstIndex] = first * cosine - second * sine
                    values[secondIndex] = first * sine + second * cosine
                }
            }
        }
    }

    private fun linear(
        input: FloatArray,
        weights: FloatArray,
        inputSize: Int,
        outputSize: Int
    ): FloatArray {
        val output = FloatArray(outputSize)
        for (inputIndex in 0 until inputSize) {
            val value = input[inputIndex]
            val offset = inputIndex * outputSize
            for (outputIndex in 0 until outputSize) {
                output[outputIndex] += value * weights[offset + outputIndex]
            }
        }
        return output
    }

    private fun softmax(logits: FloatArray): FloatArray {
        var maximum = Float.NEGATIVE_INFINITY
        logits.forEach { if (it > maximum) maximum = it }
        val probabilities = FloatArray(logits.size)
        var denominator = 0.0
        for (index in logits.indices) {
            val value = exp((logits[index] - maximum).toDouble())
            probabilities[index] = value.toFloat()
            denominator += value
        }
        require(denominator.isFinite() && denominator > 0.0)
        for (index in probabilities.indices) {
            probabilities[index] = (probabilities[index].toDouble() / denominator).toFloat()
        }
        return probabilities
    }

    private fun silu(value: Float): Float = value * sigmoid(value)

    private fun siluDerivative(value: Float): Float {
        val probability = sigmoid(value)
        return probability * (1.0f + value * (1.0f - probability))
    }

    private fun sigmoid(value: Float): Float =
        if (value >= 0.0f) {
            (1.0 / (1.0 + exp(-value.toDouble()))).toFloat()
        } else {
            val exponential = exp(value.toDouble())
            (exponential / (1.0 + exponential)).toFloat()
        }

    private fun writeFloatArray(data: DataOutputStream, values: FloatArray) {
        data.writeInt(values.size)
        values.forEach(data::writeFloat)
    }
}

private fun Double.power(exponent: Long): Double {
    var base = this
    var remaining = exponent
    var result = 1.0
    while (remaining > 0L) {
        if ((remaining and 1L) == 1L) result *= base
        base *= base
        remaining = remaining ushr 1
    }
    return result
}
