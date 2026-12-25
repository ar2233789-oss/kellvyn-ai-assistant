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

/**
 * Atomic persistence payload for the local discriminative head and its VALIDATION-only
 * abstention threshold. The generative Transformer checkpoint remains separate and untouched.
 */
internal data class KellvynCharacterIntentBundle(
    val head: KellvynCharacterIntentHead,
    val calibration: KellvynCharacterIntentCalibration
) {
    val fingerprint: String = fingerprint(
        head.fingerprint,
        calibration.minimumMargin,
        calibration.validationFingerprint
    )

    init {
        require(head.fingerprint.matches(Regex("[a-f0-9]{64}")))
        require(head.trainingFingerprint.matches(Regex("[a-f0-9]{64}")))
        require(calibration.validationFingerprint.matches(Regex("[a-f0-9]{64}")))
    }

    fun writeCheckpoint(output: OutputStream) {
        val headBytes = head.checkpointBytes()
        require(headBytes.size in 1..MAX_HEAD_BYTES)
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use { data ->
            data.writeInt(MAGIC)
            data.writeInt(VERSION)
            writeString(data, head.fingerprint, 64)
            writeString(data, head.trainingFingerprint, 64)
            data.writeInt(headBytes.size)
            data.write(headBytes)
            data.writeDouble(calibration.minimumMargin)
            data.writeInt(calibration.validationSampleCount)
            data.writeInt(calibration.validationAcceptedCount)
            data.writeInt(calibration.validationCorrectCount)
            data.writeDouble(calibration.minimumAcceptedAccuracy)
            data.writeDouble(calibration.minimumCoverage)
            writeString(data, calibration.validationFingerprint, 64)
        }
        val body = payload.toByteArray()
        require(body.size <= MAX_BUNDLE_BYTES - CHECKSUM_BYTES)
        output.write(body)
        output.write(MessageDigest.getInstance("SHA-256").digest(body))
        output.flush()
    }

    companion object {
        private const val MAGIC = 0x4B564942 // KVIB
        private const val VERSION = 1
        private const val CHECKSUM_BYTES = 32
        private const val MAX_HEAD_BYTES = 16 * 1024 * 1024
        private const val MAX_BUNDLE_BYTES = 20 * 1024 * 1024

        fun readCheckpoint(input: InputStream): KellvynCharacterIntentBundle {
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8_192)
            var total = 0
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                if (count == 0) continue
                total += count
                require(total <= MAX_BUNDLE_BYTES) {
                    "O bundle de intenção KN-004 excedeu o limite."
                }
                buffer.write(chunk, 0, count)
            }
            val bytes = buffer.toByteArray()
            require(bytes.size in (CHECKSUM_BYTES + 64)..MAX_BUNDLE_BYTES) {
                "O bundle de intenção KN-004 está vazio, truncado ou excessivo."
            }
            val payloadSize = bytes.size - CHECKSUM_BYTES
            val body = bytes.copyOfRange(0, payloadSize)
            val checksum = bytes.copyOfRange(payloadSize, bytes.size)
            require(MessageDigest.isEqual(
                checksum,
                MessageDigest.getInstance("SHA-256").digest(body)
            )) {
                "A integridade do bundle de intenção KN-004 não confere."
            }

            val data = DataInputStream(ByteArrayInputStream(body))
            require(data.readInt() == MAGIC) {
                "O arquivo não pertence ao bundle de intenção KN-004."
            }
            require(data.readInt() == VERSION) {
                "Versão do bundle de intenção KN-004 não suportada."
            }
            val storedHeadFingerprint = readString(data, 64)
            val storedTrainingFingerprint = readString(data, 64)
            val headSize = data.readInt()
            require(headSize in 1..MAX_HEAD_BYTES && headSize <= data.available())
            val headBytes = ByteArray(headSize)
            data.readFully(headBytes)
            val head = KellvynCharacterIntentHead.readCheckpoint(ByteArrayInputStream(headBytes))
            require(head.fingerprint == storedHeadFingerprint)
            require(head.trainingFingerprint == storedTrainingFingerprint)

            val calibration = KellvynCharacterIntentCalibration(
                minimumMargin = data.readDouble(),
                validationSampleCount = data.readInt(),
                validationAcceptedCount = data.readInt(),
                validationCorrectCount = data.readInt(),
                minimumAcceptedAccuracy = data.readDouble(),
                minimumCoverage = data.readDouble(),
                validationFingerprint = readString(data, 64)
            )
            require(data.available() == 0) {
                "O bundle de intenção KN-004 contém bytes extras."
            }
            return KellvynCharacterIntentBundle(head, calibration)
        }

        private fun writeString(data: DataOutputStream, value: String, maximumBytes: Int) {
            val encoded = value.toByteArray(StandardCharsets.UTF_8)
            require(encoded.size in 1..maximumBytes)
            data.writeInt(encoded.size)
            data.write(encoded)
        }

        private fun readString(data: DataInputStream, maximumBytes: Int): String {
            val size = data.readInt()
            require(size in 1..maximumBytes)
            val encoded = ByteArray(size)
            data.readFully(encoded)
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(encoded))
                .toString()
        }

        private fun fingerprint(
            headFingerprint: String,
            threshold: Double,
            validationFingerprint: String
        ): String =
            MessageDigest.getInstance("SHA-256")
                .digest("$headFingerprint\u0000$threshold\u0000$validationFingerprint".toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
