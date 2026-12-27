package com.kellvyn.assistant.neural

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Remembers that one exact KN-004 checkpoint already passed the held-out behavioural benchmark,
 * so the chat does not lock again after the app process restarts.
 *
 * The approval is bound to the checkpoint's parameter fingerprint: retraining or editing any
 * weight changes the fingerprint and the approval stops applying. It never stores TEST examples.
 */
internal interface KellvynBehaviorApprovalStore {
    fun isApproved(fingerprint: String): Boolean
    fun recordApproval(fingerprint: String)
    fun revoke()
}

internal class KellvynInMemoryBehaviorApprovalStore : KellvynBehaviorApprovalStore {
    @Volatile
    private var approved: String? = null

    override fun isApproved(fingerprint: String): Boolean = approved == fingerprint

    override fun recordApproval(fingerprint: String) {
        requireSafeFingerprint(fingerprint)
        approved = fingerprint
    }

    override fun revoke() {
        approved = null
    }
}

/** Single small text file with atomic replacement, kept in the app's private model directory. */
internal class KellvynFileBehaviorApprovalStore(private val file: File) : KellvynBehaviorApprovalStore {

    @Synchronized
    override fun isApproved(fingerprint: String): Boolean {
        if (fingerprint.isBlank()) return false
        return try {
            if (!file.isFile || file.length() > MAX_FILE_BYTES) {
                false
            } else {
                val lines = file.readText(Charsets.UTF_8).lines()
                lines.contains("format=$FORMAT") && lines.contains("fingerprint=$fingerprint")
            }
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    override fun recordApproval(fingerprint: String) {
        requireSafeFingerprint(fingerprint)
        val parent = file.absoluteFile.parentFile
        check(parent != null && (parent.isDirectory || parent.mkdirs())) {
            "Não foi possível preparar a pasta da aprovação comportamental."
        }
        val temporary = File(parent, file.name + ".tmp")
        temporary.writeText(
            "format=$FORMAT\nfingerprint=$fingerprint\napprovedAtMillis=${System.currentTimeMillis()}\n",
            Charsets.UTF_8
        )
        try {
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    @Synchronized
    override fun revoke() {
        file.delete()
        File(file.absoluteFile.parentFile, file.name + ".tmp").delete()
    }

    companion object {
        const val FILE_NAME = "kn004-behavior-approval.v1.txt"
        private const val FORMAT = 1
        private const val MAX_FILE_BYTES = 4_096L

        fun forModelDirectory(directory: File): KellvynFileBehaviorApprovalStore =
            KellvynFileBehaviorApprovalStore(File(directory, FILE_NAME))
    }
}

private fun requireSafeFingerprint(fingerprint: String) {
    require(fingerprint.isNotBlank() && fingerprint.length <= 256) {
        "Impressão digital do checkpoint inválida."
    }
    require(fingerprint.none { it == '\n' || it == '\r' || it == '=' }) {
        "Impressão digital do checkpoint contém caracteres proibidos."
    }
}
