package com.kellvyn.assistant.neural

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * App-private atomic persistence for the trained tokenizer + neural model bundle.
 *
 * A temporary file is fully written and fsynced before replacing the previous valid bundle.
 * A backup is kept until the replacement is committed, allowing recovery after interruption.
 */
internal class KellvynNeuralModelStore(
    private val rootDirectory: File
) {
    private val lock = Any()

    fun save(result: KellvynTrainingResult) = synchronized(lock) {
        val root = requireNotNull(prepareRoot())
        val target = checkedChild(root, MODEL_FILE)
        val temporary = checkedChild(root, TEMP_FILE)
        val backup = checkedChild(root, BACKUP_FILE)

        if (temporary.exists() && !temporary.delete()) {
            error("Não foi possível remover o pacote temporário anterior.")
        }
        FileOutputStream(temporary).use { output ->
            KellvynNeuralCheckpointBundle.writeCheckpoint(result, output)
            output.fd.sync()
        }
        check(temporary.isFile && temporary.length() in 1..MAX_BUNDLE_BYTES.toLong()) {
            "O pacote neural temporário ficou vazio ou excedeu o limite."
        }

        if (backup.exists() && !backup.delete()) {
            temporary.delete()
            error("Não foi possível preparar o backup do cérebro anterior.")
        }
        if (target.exists() && !target.renameTo(backup)) {
            temporary.delete()
            error("Não foi possível preservar o último pacote neural válido.")
        }
        if (!temporary.renameTo(target)) {
            if (backup.exists()) backup.renameTo(target)
            temporary.delete()
            error("Não foi possível confirmar o novo pacote neural.")
        }

        if (backup.exists() && !backup.delete()) {
            // The new target is already committed; a stale backup is safe to clean next time.
        }
    }

    fun load(): KellvynRestoredNeuralBundle? = synchronized(lock) {
        val root = prepareRoot(create = false) ?: return@synchronized null
        val target = checkedChild(root, MODEL_FILE)
        val backup = checkedChild(root, BACKUP_FILE)

        if (target.isFile) {
            try {
                return@synchronized readBundle(target)
            } catch (primaryError: Exception) {
                if (!backup.isFile) throw primaryError
                val restored = readBundle(backup)
                val damaged = checkedChild(root, DAMAGED_FILE)
                if (damaged.exists()) damaged.delete()
                if (!target.renameTo(damaged)) {
                    // Keep the verified backup available even if the damaged file cannot move.
                    return@synchronized restored
                }
                if (!backup.renameTo(target)) {
                    damaged.renameTo(target)
                    return@synchronized restored
                }
                damaged.delete()
                return@synchronized restored
            }
        }

        if (backup.isFile) {
            val restored = readBundle(backup)
            if (!backup.renameTo(target)) return@synchronized restored
            return@synchronized restored
        }
        null
    }

    /** Saves an independently versioned KN-003 Transformer bundle. */
    fun saveTransformer(result: KellvynTransformerTrainingResult) = synchronized(lock) {
        val root = requireNotNull(prepareRoot())
        val target = checkedChild(root, TRANSFORMER_MODEL_FILE)
        val temporary = checkedChild(root, TRANSFORMER_TEMP_FILE)
        val backup = checkedChild(root, TRANSFORMER_BACKUP_FILE)

        if (temporary.exists() && !temporary.delete()) {
            error("Não foi possível remover o pacote Transformer temporário anterior.")
        }
        FileOutputStream(temporary).use { output ->
            KellvynTransformerCheckpointBundle.writeCheckpoint(result, output)
            output.fd.sync()
        }
        check(temporary.isFile && temporary.length() in 1..MAX_BUNDLE_BYTES.toLong()) {
            "O pacote Transformer temporário ficou vazio ou excedeu o limite."
        }

        if (backup.exists() && !backup.delete()) {
            temporary.delete()
            error("Não foi possível preparar o backup Transformer anterior.")
        }
        if (target.exists() && !target.renameTo(backup)) {
            temporary.delete()
            error("Não foi possível preservar o último pacote Transformer válido.")
        }
        if (!temporary.renameTo(target)) {
            if (backup.exists()) backup.renameTo(target)
            temporary.delete()
            error("Não foi possível confirmar o pacote Transformer.")
        }
        if (backup.exists() && !backup.delete()) {
            // The new bundle is already committed; keep the stale backup for next cleanup.
        }
    }

    /** Loads KN-003 only after validating checksum, tokenizer, dimensions and manifest. */
    fun loadTransformer(): KellvynRestoredTransformerBundle? = synchronized(lock) {
        val root = prepareRoot(create = false) ?: return@synchronized null
        val target = checkedChild(root, TRANSFORMER_MODEL_FILE)
        val backup = checkedChild(root, TRANSFORMER_BACKUP_FILE)

        if (target.isFile) {
            try {
                return@synchronized readTransformerBundle(target)
            } catch (primaryError: Exception) {
                if (!backup.isFile) throw primaryError
                val restored = readTransformerBundle(backup)
                val damaged = checkedChild(root, TRANSFORMER_DAMAGED_FILE)
                if (damaged.exists()) damaged.delete()
                if (!target.renameTo(damaged)) return@synchronized restored
                if (!backup.renameTo(target)) {
                    damaged.renameTo(target)
                    return@synchronized restored
                }
                damaged.delete()
                return@synchronized restored
            }
        }

        if (backup.isFile) {
            val restored = readTransformerBundle(backup)
            if (!backup.renameTo(target)) return@synchronized restored
            return@synchronized restored
        }
        null
    }

    /** Saves KN-004 independently; existing KN-002/KN-003 bundles are never replaced. */
    fun saveMultiBlock(result: KellvynMultiBlockTrainingResult) = synchronized(lock) {
        val root = requireNotNull(prepareRoot())
        val target = checkedChild(root, MULTIBLOCK_MODEL_FILE)
        val temporary = checkedChild(root, MULTIBLOCK_TEMP_FILE)
        val backup = checkedChild(root, MULTIBLOCK_BACKUP_FILE)

        if (temporary.exists() && !temporary.delete()) {
            error("Não foi possível remover o pacote KN-004 temporário anterior.")
        }
        FileOutputStream(temporary).use { output ->
            KellvynMultiBlockCheckpointBundle.writeCheckpoint(result, output)
            output.fd.sync()
        }
        check(
            temporary.isFile &&
                temporary.length() in 1..MAX_MULTIBLOCK_BUNDLE_BYTES.toLong()
        ) { "O pacote KN-004 temporário ficou vazio ou excedeu o limite." }

        if (backup.exists() && !backup.delete()) {
            temporary.delete()
            error("Não foi possível preparar o backup KN-004.")
        }
        if (target.exists() && !target.renameTo(backup)) {
            temporary.delete()
            error("Não foi possível preservar o último pacote KN-004 válido.")
        }
        if (!temporary.renameTo(target)) {
            if (backup.exists()) backup.renameTo(target)
            temporary.delete()
            error("Não foi possível confirmar o novo pacote KN-004.")
        }
        // Keep the previous verified bundle as the recovery point until the next save.
        // The next save removes this older backup only after its new temporary bundle is durable.
    }

    /**
     * Stores an unapproved KN-004 candidate separately from the active chat bundle.
     * The full AdamW state is retained for exact-corpus continuation; chat never loads this file.
     */
    fun saveMultiBlockTrainingCandidate(result: KellvynMultiBlockTrainingResult) = synchronized(lock) {
        val root = requireNotNull(prepareRoot())
        val target = checkedChild(root, MULTIBLOCK_CANDIDATE_FILE)
        val temporary = checkedChild(root, MULTIBLOCK_CANDIDATE_TEMP_FILE)
        val backup = checkedChild(root, MULTIBLOCK_CANDIDATE_BACKUP_FILE)
        if (temporary.exists() && !temporary.delete()) {
            error("Não foi possível remover o candidato KN-004 temporário anterior.")
        }
        FileOutputStream(temporary).use { output ->
            KellvynMultiBlockCheckpointBundle.writeCheckpoint(result, output)
            output.fd.sync()
        }
        check(temporary.isFile &&
            temporary.length() in 1..MAX_MULTIBLOCK_BUNDLE_BYTES.toLong()) {
            "O candidato KN-004 temporário ficou vazio ou excedeu o limite."
        }
        if (backup.exists() && !backup.delete()) {
            temporary.delete()
            error("Não foi possível preparar o backup do candidato KN-004.")
        }
        if (target.exists() && !target.renameTo(backup)) {
            temporary.delete()
            error("Não foi possível preservar o candidato KN-004 anterior.")
        }
        if (!temporary.renameTo(target)) {
            if (backup.exists()) backup.renameTo(target)
            temporary.delete()
            error("Não foi possível confirmar o candidato KN-004.")
        }
    }

    /** Loads only a resumable candidate with full AdamW state; it is not an active chat model. */
    fun loadMultiBlockTrainingCandidate(): KellvynRestoredMultiBlockBundle? = synchronized(lock) {
        val root = prepareRoot(create = false) ?: return@synchronized null
        val target = checkedChild(root, MULTIBLOCK_CANDIDATE_FILE)
        val backup = checkedChild(root, MULTIBLOCK_CANDIDATE_BACKUP_FILE)
        if (target.isFile) {
            try {
                return@synchronized readMultiBlockBundle(target, inferenceOnly = false)
            } catch (primaryError: Exception) {
                if (!backup.isFile) throw primaryError
                val restored = readMultiBlockBundle(backup, inferenceOnly = false)
                val damaged = checkedChild(root, MULTIBLOCK_CANDIDATE_DAMAGED_FILE)
                if (damaged.exists()) damaged.delete()
                if (!target.renameTo(damaged)) return@synchronized restored
                if (!backup.renameTo(target)) {
                    damaged.renameTo(target)
                    return@synchronized restored
                }
                damaged.delete()
                return@synchronized restored
            }
        }
        if (backup.isFile) {
            val restored = readMultiBlockBundle(backup, inferenceOnly = false)
            if (!backup.renameTo(target)) return@synchronized restored
            return@synchronized restored
        }
        null
    }

    fun deleteMultiBlockTrainingCandidate() = synchronized(lock) {
        val root = prepareRoot(create = false) ?: return@synchronized
        listOf(
            MULTIBLOCK_CANDIDATE_FILE,
            MULTIBLOCK_CANDIDATE_TEMP_FILE,
            MULTIBLOCK_CANDIDATE_BACKUP_FILE,
            MULTIBLOCK_CANDIDATE_DAMAGED_FILE
        ).forEach { name ->
            val file = checkedChild(root, name)
            if (file.exists() && !file.delete()) {
                error("Não foi possível remover o candidato neural $name.")
            }
        }
    }

    /** Persists the calibrated, corpus-bound KN-004 intent head independently of AdamW state. */
    fun saveCharacterIntentHead(head: KellvynCharacterIntentHead) = synchronized(lock) {
        require(head.approvedForRouting) {
            "O cabeçalho de intenção não passou pela calibração e pelo gate TEST."
        }
        val root = requireNotNull(prepareRoot())
        val target = checkedChild(root, INTENT_HEAD_FILE)
        val temporary = checkedChild(root, INTENT_HEAD_TEMP_FILE)
        val backup = checkedChild(root, INTENT_HEAD_BACKUP_FILE)
        if (temporary.exists() && !temporary.delete()) {
            error("Não foi possível remover o cabeçalho temporário anterior.")
        }
        FileOutputStream(temporary).use { output ->
            head.writeCheckpoint(output)
            output.fd.sync()
        }
        check(temporary.isFile && temporary.length() in 1..MAX_INTENT_HEAD_BYTES.toLong()) {
            "O cabeçalho KN-004 ficou vazio ou excedeu o limite."
        }
        if (backup.exists() && !backup.delete()) {
            temporary.delete()
            error("Não foi possível preparar o backup do cabeçalho KN-004.")
        }
        if (target.exists() && !target.renameTo(backup)) {
            temporary.delete()
            error("Não foi possível preservar o cabeçalho KN-004 anterior.")
        }
        if (!temporary.renameTo(target)) {
            if (backup.exists()) backup.renameTo(target)
            temporary.delete()
            error("Não foi possível confirmar o cabeçalho KN-004.")
        }
    }

    /** Loads a checksummed calibrated head; a damaged target falls back to its verified backup. */
    fun loadCharacterIntentHead(): KellvynCharacterIntentHead? = synchronized(lock) {
        val root = prepareRoot(create = false) ?: return@synchronized null
        val target = checkedChild(root, INTENT_HEAD_FILE)
        val backup = checkedChild(root, INTENT_HEAD_BACKUP_FILE)
        if (target.isFile) {
            try {
                return@synchronized readCharacterIntentHead(target)
            } catch (primaryError: Exception) {
                if (!backup.isFile) throw primaryError
                val restored = readCharacterIntentHead(backup)
                val damaged = checkedChild(root, INTENT_HEAD_DAMAGED_FILE)
                if (damaged.exists()) damaged.delete()
                if (!target.renameTo(damaged)) return@synchronized restored
                if (!backup.renameTo(target)) {
                    damaged.renameTo(target)
                    return@synchronized restored
                }
                damaged.delete()
                return@synchronized restored
            }
        }
        if (backup.isFile) {
            val restored = readCharacterIntentHead(backup)
            if (!backup.renameTo(target)) return@synchronized restored
            return@synchronized restored
        }
        null
    }

    fun deleteCharacterIntentHead() = synchronized(lock) {
        val root = prepareRoot(create = false) ?: return@synchronized
        listOf(INTENT_HEAD_FILE, INTENT_HEAD_TEMP_FILE, INTENT_HEAD_BACKUP_FILE, INTENT_HEAD_DAMAGED_FILE)
            .forEach { name ->
                val file = checkedChild(root, name)
                if (file.exists() && !file.delete()) {
                    error("Não foi possível remover o arquivo neural $name.")
                }
            }
    }

    private fun readCharacterIntentHead(file: File): KellvynCharacterIntentHead {
        require(file.isFile && file.length() in 1..MAX_INTENT_HEAD_BYTES.toLong()) {
            "O cabeçalho KN-004 salvo está vazio ou excedeu o limite."
        }
        return FileInputStream(file).use(KellvynCharacterIntentHead::readCheckpoint)
    }

    /** Restores KN-004 with full AdamW state when future training/resume is required. */
    fun loadMultiBlock(): KellvynRestoredMultiBlockBundle? =
        loadMultiBlock(inferenceOnly = false)

    /**
     * Restores KN-004 for chat inference without allocating AdamW first/second moments.
     * Parameters, tokenizer and provenance remain checksum- and shape-validated.
     */
    fun loadMultiBlockForInference(): KellvynRestoredMultiBlockBundle? =
        loadMultiBlock(inferenceOnly = true)

    private fun loadMultiBlock(
        inferenceOnly: Boolean
    ): KellvynRestoredMultiBlockBundle? = synchronized(lock) {
        val root = prepareRoot(create = false) ?: return@synchronized null
        val target = checkedChild(root, MULTIBLOCK_MODEL_FILE)
        val backup = checkedChild(root, MULTIBLOCK_BACKUP_FILE)

        if (target.isFile) {
            try {
                return@synchronized readMultiBlockBundle(target, inferenceOnly)
            } catch (primaryError: Exception) {
                if (!backup.isFile) throw primaryError
                val restored = readMultiBlockBundle(backup, inferenceOnly)
                val damaged = checkedChild(root, MULTIBLOCK_DAMAGED_FILE)
                if (damaged.exists()) damaged.delete()
                if (!target.renameTo(damaged)) return@synchronized restored
                if (!backup.renameTo(target)) {
                    damaged.renameTo(target)
                    return@synchronized restored
                }
                damaged.delete()
                return@synchronized restored
            }
        }
        if (backup.isFile) {
            val restored = readMultiBlockBundle(backup, inferenceOnly)
            if (!backup.renameTo(target)) return@synchronized restored
            return@synchronized restored
        }
        null
    }

    private fun readMultiBlockBundle(
        file: File,
        inferenceOnly: Boolean
    ): KellvynRestoredMultiBlockBundle {
        require(
            file.isFile &&
                file.length() in 1..MAX_MULTIBLOCK_BUNDLE_BYTES.toLong()
        ) { "O pacote KN-004 salvo está vazio ou excedeu o limite." }
        return FileInputStream(file).use { input ->
            if (inferenceOnly) {
                KellvynMultiBlockCheckpointBundle.readInferenceCheckpoint(input)
            } else {
                KellvynMultiBlockCheckpointBundle.readCheckpoint(input)
            }
        }
    }

    private fun readTransformerBundle(file: File): KellvynRestoredTransformerBundle {
        require(file.isFile && file.length() in 1..MAX_BUNDLE_BYTES.toLong()) {
            "O pacote Transformer salvo está vazio ou excedeu o limite."
        }
        return FileInputStream(file).use(KellvynTransformerCheckpointBundle::readCheckpoint)
    }

    fun exists(): Boolean = synchronized(lock) {
        val root = prepareRoot(create = false) ?: return@synchronized false
        checkedChild(root, MODEL_FILE).isFile || checkedChild(root, BACKUP_FILE).isFile ||
            checkedChild(root, TRANSFORMER_MODEL_FILE).isFile || checkedChild(root, TRANSFORMER_BACKUP_FILE).isFile ||
            checkedChild(root, MULTIBLOCK_MODEL_FILE).isFile || checkedChild(root, MULTIBLOCK_BACKUP_FILE).isFile
    }

    fun delete() = synchronized(lock) {
        val root = prepareRoot(create = false) ?: return@synchronized
        listOf(MODEL_FILE, TEMP_FILE, BACKUP_FILE, DAMAGED_FILE, TRANSFORMER_MODEL_FILE, TRANSFORMER_TEMP_FILE, TRANSFORMER_BACKUP_FILE, TRANSFORMER_DAMAGED_FILE, MULTIBLOCK_MODEL_FILE, MULTIBLOCK_TEMP_FILE,
            MULTIBLOCK_BACKUP_FILE, MULTIBLOCK_DAMAGED_FILE, MULTIBLOCK_CANDIDATE_FILE,
            MULTIBLOCK_CANDIDATE_TEMP_FILE, MULTIBLOCK_CANDIDATE_BACKUP_FILE,
            MULTIBLOCK_CANDIDATE_DAMAGED_FILE, INTENT_HEAD_FILE, INTENT_HEAD_TEMP_FILE,
            INTENT_HEAD_BACKUP_FILE, INTENT_HEAD_DAMAGED_FILE).forEach { name ->
            val file = checkedChild(root, name)
            if (file.exists() && !file.delete()) {
                error("Não foi possível remover o arquivo neural $name.")
            }
        }
    }

    private fun readBundle(file: File): KellvynRestoredNeuralBundle {
        require(file.isFile && file.length() in 1..MAX_BUNDLE_BYTES.toLong()) {
            "O pacote neural salvo está vazio ou excedeu o limite."
        }
        return FileInputStream(file).use(KellvynNeuralCheckpointBundle::readCheckpoint)
    }

    private fun prepareRoot(create: Boolean = true): File? {
        if (!rootDirectory.exists()) {
            if (!create) return null
            check(rootDirectory.mkdirs()) { "Não foi possível criar o diretório privado do cérebro." }
        }
        check(rootDirectory.isDirectory) { "O diretório do cérebro não é uma pasta." }
        return rootDirectory.canonicalFile
    }

    private fun checkedChild(root: File, name: String): File {
        val child = File(root, name)
        check(child.canonicalFile.parentFile == root) {
            "O caminho do pacote neural saiu do diretório privado."
        }
        return child
    }

    private companion object {
        const val MODEL_FILE = "kellvyn-kn-002.bundle"
        const val TEMP_FILE = "kellvyn-kn-002.bundle.tmp"
        const val BACKUP_FILE = "kellvyn-kn-002.bundle.bak"
        const val DAMAGED_FILE = "kellvyn-kn-002.bundle.damaged"
        const val TRANSFORMER_MODEL_FILE = "kellvyn-kn-003.bundle"
        const val TRANSFORMER_TEMP_FILE = "kellvyn-kn-003.bundle.tmp"
        const val TRANSFORMER_BACKUP_FILE = "kellvyn-kn-003.bundle.bak"
        const val TRANSFORMER_DAMAGED_FILE = "kellvyn-kn-003.bundle.damaged"
        const val MULTIBLOCK_MODEL_FILE = "kellvyn-kn-004.bundle"
        const val MULTIBLOCK_TEMP_FILE = "kellvyn-kn-004.bundle.tmp"
        const val MULTIBLOCK_BACKUP_FILE = "kellvyn-kn-004.bundle.bak"
        const val MULTIBLOCK_DAMAGED_FILE = "kellvyn-kn-004.bundle.damaged"
        const val MULTIBLOCK_CANDIDATE_FILE = "kellvyn-kn-004-training-candidate.bundle"
        const val MULTIBLOCK_CANDIDATE_TEMP_FILE = "kellvyn-kn-004-training-candidate.bundle.tmp"
        const val MULTIBLOCK_CANDIDATE_BACKUP_FILE = "kellvyn-kn-004-training-candidate.bundle.bak"
        const val MULTIBLOCK_CANDIDATE_DAMAGED_FILE = "kellvyn-kn-004-training-candidate.bundle.damaged"
        const val INTENT_HEAD_FILE = "kellvyn-kn-004-intent.head"
        const val INTENT_HEAD_TEMP_FILE = "kellvyn-kn-004-intent.head.tmp"
        const val INTENT_HEAD_BACKUP_FILE = "kellvyn-kn-004-intent.head.bak"
        const val INTENT_HEAD_DAMAGED_FILE = "kellvyn-kn-004-intent.head.damaged"
        const val MAX_INTENT_HEAD_BYTES = 32 * 1024 * 1024
        const val MAX_BUNDLE_BYTES = 70 * 1024 * 1024
        const val MAX_MULTIBLOCK_BUNDLE_BYTES = 136 * 1024 * 1024
    }
}
