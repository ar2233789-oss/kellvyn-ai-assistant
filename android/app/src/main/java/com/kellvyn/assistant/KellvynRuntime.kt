package com.kellvyn.assistant

import android.content.Context
import android.net.Uri
import com.kellvyn.assistant.neural.KellvynNeuralModelStore
import com.kellvyn.assistant.neural.KellvynCharacterIntentHead
import com.kellvyn.assistant.neural.KellvynJsonlCorpusReader
import com.kellvyn.assistant.neural.KellvynNeuralChatRuntime
import com.kellvyn.assistant.neural.KellvynDecoderStrategy
import com.kellvyn.assistant.neural.KellvynTrainingConfig
import com.kellvyn.assistant.neural.KellvynTrainingDocument
import com.kellvyn.assistant.neural.KellvynInstructionTrainingExample
import com.kellvyn.assistant.neural.KellvynTrainingManifest
import com.kellvyn.assistant.neural.KellvynTrainingPipeline
import com.kellvyn.assistant.neural.KellvynRestoredNeuralBundle
import com.kellvyn.assistant.neural.KellvynTransformerTrainingConfig
import com.kellvyn.assistant.neural.KellvynTransformerTrainingManifest
import com.kellvyn.assistant.neural.KellvynTransformerTrainingPipeline
import com.kellvyn.assistant.neural.KellvynTransformerTrainingQualityGate
import com.kellvyn.assistant.neural.KellvynRestoredTransformerBundle
import com.kellvyn.assistant.neural.KellvynMultiBlockTrainingConfig
import com.kellvyn.assistant.neural.KellvynMultiBlockTrainingManifest
import com.kellvyn.assistant.neural.KellvynMultiBlockTrainingPipeline
import com.kellvyn.assistant.neural.KellvynMultiBlockTrainingQualityGate
import com.kellvyn.assistant.neural.KellvynNeuralBehaviorBenchmark
import com.kellvyn.assistant.neural.KellvynMultiBlockTransformer
import com.kellvyn.assistant.neural.KellvynRestoredMultiBlockBundle
import com.kellvyn.assistant.workspace.ProjectWorkspaceStore
import com.kellvyn.assistant.workspace.LocalProjectBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/**
 * Temporary application boundary while the original Kellvyn neural backend is built.
 *
 * This class intentionally contains no downloaded model and no hidden fallback provider.
 * It reports that inference is unavailable instead of pretending the agent is ready.
 * The real runtime will be connected only after the neural model and runtime gates pass.
 */
internal class KellvynRuntime(context: Context) {
    interface Listener {
        fun onStatus(message: String)
        fun onPartial(text: String)
        fun onComplete(text: String, backend: String)
        fun onError(message: String)
    }

    interface TrainingListener {
        fun onStatus(message: String)
        fun onComplete(summary: String)
        fun onError(message: String)
    }

    private val appContext = context.applicationContext
    private val memoryRepository = KellvynEncryptedMemoryRepository(appContext)
    private val localMemory = KellvynMemory(memoryRepository)
    private val conversationContext = KellvynConversationContext()
    private val projectWorkspace = ProjectWorkspaceStore(appContext)
    private val localProjectBuilder = LocalProjectBuilder(appContext)
    private val projectWriteApprovalGate = KellvynProjectWriteApprovalGate()
    private val projectContextRetriever = KellvynProjectContextRetriever(projectWorkspace)
    private val resourceRuntime = KellvynResourceRuntime.get(appContext)
    private val taskBroker = resourceRuntime.taskBroker
    private val agentLabTraceStore = KellvynAgentLabTraceStore(
        File(appContext.filesDir, "agent-lab-traces"),
        KellvynAndroidTaskCheckpointCipher("kellvyn.agent-lab-traces.aes-gcm.v1")
    )
    private val agentLabTraceRecorder = KellvynAgentLabTraceStoreRecorder(agentLabTraceStore)
    private val specialistProfileStore = KellvynSpecialistProfileStore(
        File(appContext.filesDir, "specialist-profiles"),
        KellvynAndroidTaskCheckpointCipher("kellvyn.specialist-profiles.aes-gcm.v1")
    )
    @Volatile
    private var activeSpecialistProfilesSnapshot =
        KellvynSpecialistProfileRegistry.default().profiles()

    init {
        resourceRuntime.studioModules.registerIfAbsent(
            KellvynCodeNavigationStudio.definition(projectWorkspace)
        )
        resourceRuntime.studioModules.registerIfAbsent(
            KellvynImageStudio.definition(appContext, resourceRuntime.artifacts)
        )
        resourceRuntime.studioModules.registerIfAbsent(
            KellvynAnimationStudio.definition(appContext, resourceRuntime.artifacts)
        )
        resourceRuntime.studioModules.registerIfAbsent(
            KellvynVectorStudio.definition(appContext, resourceRuntime.artifacts)
        )
        // O exportador 3D legado foi isolado: seu arquivo-fonte está corrompido.
        // Só será reativado depois de reconstrução e testes próprios.
        resourceRuntime.studioModules.registerIfAbsent(
            KellvynSecurityAuditStudio.definition(projectWorkspace)
        )
        resourceRuntime.studioModules.registerIfAbsent(
            KellvynDataArchitectureStudio.definition(projectWorkspace)
        )
        resourceRuntime.studioModules.registerIfAbsent(
            KellvynAndroidBuildStatusStudio.definition(appContext, projectWorkspace)
        )
        resourceRuntime.studioModules.registerIfAbsent(
            KellvynWebResearchStudio.definition(appContext)
        )
        // Legacy agent studios are intentionally not registered in the central KN runtime.
        // Their sources, tests and encrypted history remain available for migration/audit.
        resourceRuntime.studioModules.registerIfAbsent(
            KellvynBotOperationsStudio.definition(appContext) { isReady() }
        )
    }
    private val neuralModelStore = KellvynNeuralModelStore(
        File(appContext.filesDir, "neural")
    )
    private val neuralChatRuntime = KellvynNeuralChatRuntime(neuralModelStore)
    private val readinessPreferences = appContext.getSharedPreferences(
        "kellvyn-kn004-readiness",
        Context.MODE_PRIVATE
    )
    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var centralKernel: KellvynCognitiveKernel? = null
    @Volatile private var activeReplyJob: Job? = null
    @Volatile private var activeTrainingJob: Job? = null
    @Volatile private var initializationJob: Job? = null
    @Volatile private var initializationDetail: String =
        "KN-004 ainda não foi carregado."
    private val taskCheckpointStore = KellvynTaskCheckpointStore(
        File(appContext.filesDir, "task-checkpoints"),
        KellvynAndroidTaskCheckpointCipher()
    )
    private val taskCheckpointRepository = object : KellvynTaskCheckpointRepository {
        override suspend fun append(
            state: KellvynTaskState,
            createdAtMillis: Long,
            expectedPreviousSha256: String?
        ): KellvynTaskCheckpointMetadata = saveTaskCheckpoint(
            state,
            createdAtMillis,
            expectedPreviousSha256
        )

        override suspend fun loadLatest(
            taskId: String
        ): KellvynTaskCheckpointSnapshot? = restoreLatestTaskCheckpoint(taskId)
    }

    init {
        initializeCentralKernel()
    }

    /** Gives the agent layer access to the same app-private memory store. */
    fun memoryStore(): KellvynMemory = localMemory

    /** A fresh resource snapshot for the operations specialist and diagnostics. */
    suspend fun resourceSnapshot(): KellvynResourceSnapshot = resourceRuntime.snapshot()

    /**
     * Imports one explicitly selected Android image into the private artifact store.
     * This is a trusted Android-content-resolver boundary for the main chat attachment flow;
     * the model never receives a filesystem path or raw image bytes.
     */
    suspend fun importUserImageArtifact(
        uri: Uri,
        displayName: String,
        taskId: String
    ): KellvynArtifactRef = withContext(Dispatchers.IO) {
        val resolver = appContext.contentResolver
        val mimeType = resolver.getType(uri)
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?: throw IOException("O Android não informou o tipo do anexo selecionado.")
        val extension = when (mimeType) {
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/webp" -> "webp"
            else -> throw IllegalArgumentException(
                "O importador local aceita somente PNG, JPEG e WebP."
            )
        }
        val stem = displayName.substringAfterLast('/').substringAfterLast('\\')
            .substringBeforeLast('.', displayName)
            .replace(Regex("[^A-Za-z0-9_-]+"), "-")
            .trim('-', '_')
            .take(96)
            .ifBlank { "imagem" }
        val safeName = "$stem.$extension"
        val input = resolver.openInputStream(uri)
            ?: throw IOException("Não foi possível abrir o anexo selecionado.")
        input.use { stream ->
            resourceRuntime.artifacts.put(
                taskId = taskId,
                fileName = safeName,
                mediaType = mimeType,
                producerId = "user.import",
                input = BoundedArtifactInputStream(stream, MAX_IMPORTED_IMAGE_BYTES)
            )
        }
    }

    /**
     * Persists a complete planner snapshot in app-private storage.
     * The caller must pass the last observed hash when continuing an existing task.
     */
    suspend fun saveTaskCheckpoint(
        state: KellvynTaskState,
        createdAtMillis: Long,
        expectedPreviousSha256: String? = null
    ): KellvynTaskCheckpointMetadata = withContext(Dispatchers.IO) {
        taskCheckpointStore.append(state, createdAtMillis, expectedPreviousSha256)
    }

    /** Restores only after the store has verified every hash in the task's history. */
    suspend fun restoreLatestTaskCheckpoint(
        taskId: String
    ): KellvynTaskCheckpointSnapshot? = withContext(Dispatchers.IO) {
        taskCheckpointStore.loadLatest(taskId)
    }

    /** Returns the verified checkpoint chain for displaying or auditing task history. */
    suspend fun taskCheckpointHistory(
        taskId: String
    ): List<KellvynTaskCheckpointMetadata> = withContext(Dispatchers.IO) {
        taskCheckpointStore.history(taskId)
    }

    /**
     * Trains the original Kellvyn model only from explicit local samples and saves the
     * tokenizer, weights, optimizer state and provenance manifest in app-private storage.
     *
     * This does not enable chat inference; evaluation and runtime integration remain separate gates.
     */
    suspend fun trainOwnNeuralModel(
        documents: List<KellvynTrainingDocument>,
        config: KellvynTrainingConfig = KellvynTrainingConfig(),
        createdAtMillis: Long = System.currentTimeMillis()
    ): KellvynTrainingManifest {
        val trained = runHeavyTask("training-documents-${createdAtMillis}") {
            withContext(Dispatchers.Default) {
                val trainingContext = currentCoroutineContext()
                KellvynTrainingPipeline.train(
                    documents = documents,
                    config = config,
                    createdAtMillis = createdAtMillis,
                    cancellationCheck = { trainingContext.ensureActive() }
                )
            }
        }
        withContext(Dispatchers.IO) {
            neuralModelStore.save(trained)
        }
        return trained.manifest
    }

    /**
     * Trains the original Kellvyn model from explicitly authorized prompt/response examples.
     * Only response tokens are optimized; the prompt is used as conditioning context.
     */
    suspend fun trainOwnInstructionModel(
        examples: List<KellvynInstructionTrainingExample>,
        config: KellvynTrainingConfig = KellvynTrainingConfig(),
        createdAtMillis: Long = System.currentTimeMillis()
    ): KellvynTrainingManifest {
        val trained = runHeavyTask("training-instructions-${createdAtMillis}") {
            withContext(Dispatchers.Default) {
                val trainingContext = currentCoroutineContext()
                KellvynTrainingPipeline.trainInstructions(
                    examples = examples,
                    config = config,
                    createdAtMillis = createdAtMillis,
                    cancellationCheck = { trainingContext.ensureActive() }
                )
            }
        }
        withContext(Dispatchers.IO) {
            neuralModelStore.save(trained)
        }
        return trained.manifest
    }

    /**
     * Trains the original KN-003 decoder-only Transformer from authorized local instruction
     * examples and stores its own tokenizer, weights, optimizer moments and manifest.
     * This does not connect the model to chat or silently replace the KN-002 experiment.
     */
    suspend fun trainOwnTransformerModel(
        examples: List<KellvynInstructionTrainingExample>,
        config: KellvynTransformerTrainingConfig = KellvynTransformerTrainingConfig(),
        createdAtMillis: Long = System.currentTimeMillis()
    ): KellvynTransformerTrainingManifest {
        val trained = runHeavyTask("training-transformer-${createdAtMillis}") {
            withContext(Dispatchers.Default) {
                val trainingContext = currentCoroutineContext()
                KellvynTransformerTrainingPipeline.train(
                    examples = examples,
                    config = config,
                    createdAtMillis = createdAtMillis,
                    cancellationCheck = { trainingContext.ensureActive() }
                )
            }
        }
        withContext(Dispatchers.IO) {
            neuralModelStore.saveTransformer(trained)
        }
        return trained.manifest
    }

    /**
     * Trains the original KN-004 multi-block Transformer from explicitly authorized local
     * examples. The checkpoint is stored separately from KN-003 and is not connected to chat.
     */
    /**
     * Trains the local KN-004 Transformer and installs it only after both numeric and
     * held-out behavioral gates approve the exact same parameter fingerprint.
     */
    suspend fun trainOwnMultiBlockModel(
        examples: List<KellvynInstructionTrainingExample>,
        config: KellvynMultiBlockTrainingConfig = KellvynMultiBlockTrainingConfig(),
        createdAtMillis: Long = System.currentTimeMillis()
    ): KellvynMultiBlockTrainingManifest =
        trainOwnMultiBlockModelWithReport(examples, config, createdAtMillis).first

    private suspend fun trainOwnMultiBlockModelWithReport(
        examples: List<KellvynInstructionTrainingExample>,
        config: KellvynMultiBlockTrainingConfig,
        createdAtMillis: Long,
        onProgress: ((String) -> Unit)? = null
    ): Pair<KellvynMultiBlockTrainingManifest, String> {
        val modelConfig = KellvynMultiBlockTransformer.Config(
            vocabularySize = 256 + config.maxMerges + 1,
            contextLength = config.contextLength,
            embeddingSize = config.embeddingSize,
            headCount = config.headCount,
            feedForwardSize = config.feedForwardSize,
            depth = config.depth,
            seed = config.seed
        )
        val (trained, resumedFromCheckpoint) = runHeavyTask(
            taskId = "training-kn004-$createdAtMillis",
            estimatedWorkingSetBytes = modelConfig.estimatedTrainingWorkingSetBytes()
        ) {
            val resumeCandidate = withContext(Dispatchers.IO) {
                val storedCandidate = try {
                    neuralModelStore.loadMultiBlockTrainingCandidate()
                } catch (_: Exception) {
                    null
                }
                if (storedCandidate != null &&
                    KellvynMultiBlockTrainingPipeline.canResume(storedCandidate, examples, config)
                ) {
                    storedCandidate
                } else {
                    neuralModelStore.loadMultiBlock()?.takeIf {
                        KellvynMultiBlockTrainingPipeline.canResume(it, examples, config)
                    }
                }
            }
            withContext(Dispatchers.Default) {
                val trainingContext = currentCoroutineContext()
                val candidate = KellvynMultiBlockTrainingPipeline.train(
                    examples = examples,
                    config = config,
                    createdAtMillis = createdAtMillis,
                    cancellationCheck = { trainingContext.ensureActive() },
                    resumeFrom = resumeCandidate,
                    checkpointCallback = { snapshot ->
                        kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                            neuralModelStore.saveMultiBlockTrainingCandidate(snapshot)
                        }
                        val completed = snapshot.manifest.completedEpochs
                        val percent = (completed * 100 / config.epochsPerExample).coerceIn(0, 100)
                        onProgress?.invoke(
                            "KN-004 treinando: época ${completed}/${config.epochsPerExample} " +
                                "(${percent}%); updates=${snapshot.model.trainingSteps}; " +
                                "loss VALIDATION=${"%.4f".format(Locale.US, snapshot.manifest.finalValidationLoss)}. " +
                                "Checkpoint de recuperação salvo."
                        )
                    },
                    epochProgressCallback = { completed, total, updates, samplingProbability ->
                        val percent = (completed * 100 / total).coerceIn(0, 100)
                        onProgress?.invoke(
                            "KN-004 em treinamento: época ${completed}/${total} (${percent}%); " +
                                "updates=${updates}; exposição às próprias previsões=" +
                                "${"%.0f".format(Locale.US, samplingProbability * 100.0)}%. " +
                                "O checkpoint de recuperação é salvo nos marcos do treino."
                        )
                    }
                )
                candidate to (resumeCandidate != null)
            }
        }

        // Train the closed-set capability separately: TRAIN fits, VALIDATION calibrates,
        // and untouched TEST decides whether the local 68% intent gate is met.
        val intentHeadReport = trainAndPersistCharacterIntentHead(examples)

        // The Transformer candidate remains in memory until its own numeric and TEST gates pass.
        val status = withContext(Dispatchers.Default) {
            neuralChatRuntime.initializeCandidate(trained)
        }
        if (!status.ready || !status.qualityApprovedForBenchmark || status.modelFingerprint == null) {
            withContext(Dispatchers.IO) {
                neuralModelStore.saveMultiBlockTrainingCandidate(trained)
            }
            neuralChatRuntime.unload()
            if (intentHeadReport.approved) {
                refreshCentralKernel()
                initializationJob?.join()
            }
            val reasons = status.qualityReasons.ifEmpty { listOf(status.detail) }
            return trained.manifest to buildString {
                appendLine(if (resumedFromCheckpoint) "TREINO CONTINUADO DO CHECKPOINT ADAMW" else "TREINO NOVO DO ZERO")
                appendLine("CHECKPOINT TRANSFORMER NÃO INSTALADO")
                appendLine("O gate numérico não aprovou este candidato.")
                reasons.forEach { appendLine("- " + it) }
                appendLine(intentHeadReport.summary)
                append("O checkpoint Transformer anteriormente instalado foi preservado.")
            }
        }

        onProgress?.invoke("Treino de pesos concluído. Iniciando geração livre no TEST e validação KELLVYN/1...")
        val protocolTestExamples = examples.filter {
            it.split == com.kellvyn.assistant.neural.KellvynTrainingSplit.TEST &&
                it.id.startsWith("kn004v4_protocol_")
        }
        val protocolGenerated = linkedMapOf<String, String>()
        val behavior = withContext(Dispatchers.Default) {
            neuralChatRuntime.runBehaviorBenchmark(
                examples = examples.filter {
                    it.split == com.kellvyn.assistant.neural.KellvynTrainingSplit.TEST
                },
                validationExamples = examples.filter {
                    it.split == com.kellvyn.assistant.neural.KellvynTrainingSplit.VALIDATION
                },
                onGenerated = { example, output ->
                    if (example.id.startsWith("kn004v4_protocol_")) {
                        protocolGenerated[example.id] = output
                    }
                }
            )
        }
        onProgress?.invoke(
            "Geração livre concluída: exact=${"%.1f".format(Locale.US, behavior.exactMatchRate * 100.0)}%; " +
                "F1=${"%.3f".format(Locale.US, behavior.meanTokenF1)}. Conferindo decisões KELLVYN/1..."
        )
        val protocolGate = if (protocolTestExamples.isEmpty()) {
            null
        } else {
            KellvynProtocolBehaviorGate.evaluate(
                examples = protocolTestExamples,
                generatedById = protocolGenerated,
                tools = createProjectWorkspaceToolRegistry()
            )
        }
        if (behavior.modelFingerprint != status.modelFingerprint) {
            withContext(Dispatchers.IO) {
                neuralModelStore.saveMultiBlockTrainingCandidate(trained)
            }
            neuralChatRuntime.unload()
            if (intentHeadReport.approved) {
                refreshCentralKernel()
                initializationJob?.join()
            }
            return trained.manifest to buildString {
                appendLine(if (resumedFromCheckpoint) "TREINO CONTINUADO DO CHECKPOINT ADAMW" else "TREINO NOVO DO ZERO")
                appendLine("CHECKPOINT TRANSFORMER NÃO INSTALADO: fingerprint TEST divergente.")
                appendLine(intentHeadReport.summary)
                append("O checkpoint Transformer anteriormente instalado foi preservado.")
            }
        }
        if (protocolGate == null) {
            withContext(Dispatchers.IO) {
                neuralModelStore.saveMultiBlockTrainingCandidate(trained)
            }
            neuralChatRuntime.unload()
            if (intentHeadReport.approved) {
                refreshCentralKernel()
                initializationJob?.join()
            }
            return trained.manifest to buildString {
                appendLine(if (resumedFromCheckpoint) "TREINO CONTINUADO DO CHECKPOINT ADAMW" else "TREINO NOVO DO ZERO")
                appendLine("CHECKPOINT TRANSFORMER NÃO INSTALADO")
                appendLine("Este corpus não contém o conjunto de decisões KELLVYN/1. O Transformer atual exige exemplos de FINAL, CALL_TOOL e PLAN no TEST.")
                appendLine(intentHeadReport.summary)
                append("O candidato foi preservado; o checkpoint ativo não foi substituído.")
            }
        }

        if (protocolGate != null && !protocolGate.eligible) {
            withContext(Dispatchers.IO) {
                neuralModelStore.saveMultiBlockTrainingCandidate(trained)
            }
            neuralChatRuntime.unload()
            return trained.manifest to buildString {
                appendLine(if (resumedFromCheckpoint) "TREINO CONTINUADO DO CHECKPOINT ADAMW" else "TREINO NOVO DO ZERO")
                appendLine("CHECKPOINT TRANSFORMER NÃO INSTALADO")
                appendLine("O gate específico KELLVYN/1 recusou este candidato.")
                appendLine("TEST de protocolo: ${protocolGate.sampleCount} amostras; parse=${"%.1f".format(Locale.US, protocolGate.parseRate * 100.0)}%; decisões válidas=${"%.1f".format(Locale.US, protocolGate.validDecisionRate * 100.0)}%.")
                protocolGate.reasons.forEach { appendLine("- " + it) }
                appendLine(intentHeadReport.summary)
                append("O checkpoint Transformer anteriormente instalado foi preservado.")
            }
        }

        if (!behavior.eligibleForIntegrationReview) {
            withContext(Dispatchers.IO) {
                neuralModelStore.saveMultiBlockTrainingCandidate(trained)
            }
            neuralChatRuntime.unload()
            if (intentHeadReport.approved) {
                refreshCentralKernel()
                initializationJob?.join()
            }
            return trained.manifest to buildString {
                appendLine(if (resumedFromCheckpoint) "TREINO CONTINUADO DO CHECKPOINT ADAMW" else "TREINO NOVO DO ZERO")
                appendLine("CHECKPOINT TRANSFORMER NÃO INSTALADO")
                appendLine("O benchmark comportamental TEST recusou o candidato.")
                appendLine("Amostras TEST: " + behavior.sampleCount)
                appendLine("Correspondência exata: " + "%.1f".format(Locale.US, behavior.exactMatchRate * 100.0) + "%")
                appendLine("F1 médio: " + "%.3f".format(Locale.US, behavior.meanTokenF1))
                behavior.reasons.forEach { appendLine("- " + it) }
                appendLine(intentHeadReport.summary)
                append("O checkpoint Transformer anteriormente instalado foi preservado.")
            }
        }

        withContext(Dispatchers.IO) {
            neuralModelStore.saveMultiBlock(trained)
            neuralModelStore.deleteMultiBlockTrainingCandidate()
        }
        val approvedDecoderStrategy =
            neuralChatRuntime.approvedDecoderStrategy(behavior.modelFingerprint)
                ?: KellvynDecoderStrategy.GREEDY
        readinessPreferences.edit()
            .putString(KEY_APPROVED_FINGERPRINT, behavior.modelFingerprint)
            .putString(KEY_PROTOCOL_APPROVED_FINGERPRINT, behavior.modelFingerprint)
            .putString(KEY_APPROVED_DECODER_STRATEGY, approvedDecoderStrategy.name)
            .putInt(KEY_APPROVED_TEST_COUNT, behavior.sampleCount)
            .putFloat(KEY_APPROVED_EXACT_RATE, behavior.exactMatchRate.toFloat())
            .putFloat(KEY_APPROVED_TOKEN_F1, behavior.meanTokenF1.toFloat())
            .putLong(KEY_APPROVED_AT_MILLIS, System.currentTimeMillis())
            .apply()

        neuralChatRuntime.unload()
        refreshCentralKernel()
        initializationJob?.join()
        val runtimeReady = isReady()
        return trained.manifest to buildString {
            appendLine(if (resumedFromCheckpoint) "TREINO CONTINUADO DO CHECKPOINT ADAMW" else "TREINO NOVO DO ZERO")
            appendLine(if (runtimeReady) "KN-004 APROVADO E CONECTADO AO CHAT" else "CHECKPOINT APROVADO, MAS O CHAT NÃO INICIALIZOU")
            appendLine("Fingerprint: ${behavior.modelFingerprint}")
            appendLine("Amostras TEST: ${behavior.sampleCount}")
            appendLine("Correspondência exata: ${"%.1f".format(Locale.US, behavior.exactMatchRate * 100.0)}%")
            appendLine("F1 médio: ${"%.3f".format(Locale.US, behavior.meanTokenF1)}")
            appendLine("Decodificador aprovado: $approvedDecoderStrategy")
            appendLine(intentHeadReport.summary)
            protocolGate?.let {
                appendLine("Gate KELLVYN/1 TEST: parse=${"%.1f".format(Locale.US, it.parseRate * 100.0)}%; decisões válidas=${"%.1f".format(Locale.US, it.validDecisionRate * 100.0)}%.")
            }
            appendLine("Passos de treinamento: ${trained.model.trainingSteps}")
            appendLine("Vocabulário: ${trained.tokenizer.vocabularySize}")
            append("Estado do runtime: ${if (runtimeReady) "READY" else initializationDetail}")
        }
    }

    private data class IntentHeadTrainingReport(
        val approved: Boolean,
        val testExactAccuracy: Double,
        val validationCoverage: Double,
        val validationAcceptedAccuracy: Double,
        val summary: String
    )

    private suspend fun trainAndPersistCharacterIntentHead(
        examples: List<KellvynInstructionTrainingExample>
    ): IntentHeadTrainingReport = withContext(Dispatchers.Default) {
        if (examples.any { it.id.startsWith("kn004v4_protocol_") }) {
            return@withContext IntentHeadTrainingReport(
                false, 0.0, 0.0, 0.0,
                "Cabeçalho de intenção separado não treinado: o corpus conjunto usa decisões KELLVYN/1; o Transformer central responde por FINAL, CALL_TOOL e PLAN."
            )
        }
        val train = examples.filter { it.split == com.kellvyn.assistant.neural.KellvynTrainingSplit.TRAIN }
        val validation = examples.filter { it.split == com.kellvyn.assistant.neural.KellvynTrainingSplit.VALIDATION }
        val test = examples.filter { it.split == com.kellvyn.assistant.neural.KellvynTrainingSplit.TEST }
        if (train.size < 3 || validation.isEmpty() || test.isEmpty()) {
            return@withContext IntentHeadTrainingReport(
                false, 0.0, 0.0, 0.0,
                "Cabeçalho de intenção: não aprovado; corpus sem partições suficientes."
            )
        }
        val context = currentCoroutineContext()
        try {
            val candidate = KellvynCharacterIntentHead.train(
                examples = train,
                cancellationCheck = { context.ensureActive() }
            )
            val calibration = candidate.calibrate(validation)
            val exact = test.count { example ->
                context.ensureActive()
                val question = example.prompt.removePrefix("Pergunta: ").removeSuffix(" Resposta:")
                val prediction = candidate.predict(question)
                KellvynCharacterIntentHead.answersMatch(prediction.answer, example.completion)
            }.toDouble() / test.size.toDouble()
            if (!calibration.isUsable || exact < 0.68) {
                IntentHeadTrainingReport(
                    false, exact, calibration.validationCoverage,
                    calibration.validationAcceptedAccuracy,
                    "Cabeçalho de intenção: NÃO APROVADO; TEST=" +
                        "%.2f".format(Locale.US, exact * 100.0) + "%, VALIDATION aceitos=" +
                        "%.2f".format(Locale.US, calibration.validationAcceptedAccuracy * 100.0) +
                        "%, cobertura=" + "%.1f".format(Locale.US, calibration.validationCoverage * 100.0) + "%."
                )
            } else {
                val approved = candidate.withBehaviorApproval(calibration, exact)
                withContext(Dispatchers.IO) {
                    neuralModelStore.saveCharacterIntentHead(approved)
                }
                IntentHeadTrainingReport(
                    true, exact, calibration.validationCoverage,
                    calibration.validationAcceptedAccuracy,
                    "Cabeçalho de intenção: APROVADO; TEST=" +
                        "%.2f".format(Locale.US, exact * 100.0) + "%, VALIDATION aceitos=" +
                        "%.2f".format(Locale.US, calibration.validationAcceptedAccuracy * 100.0) +
                        "%, cobertura=" + "%.1f".format(Locale.US, calibration.validationCoverage * 100.0) +
                        "%; salvo localmente."
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            IntentHeadTrainingReport(
                false, 0.0, 0.0, 0.0,
                "Cabeçalho de intenção: não aprovado; " +
                    (error.message?.take(180) ?: "falha no treino/calibração") + "."
            )
        }
    }

    private suspend fun activateApprovedIntentOnlyKernel(): Boolean {
        val head = withContext(Dispatchers.IO) {
            neuralModelStore.loadCharacterIntentHead()
        } ?: return false
        if (!head.approvedForRouting) return false
        centralKernel = createCentralCognition(
            inference = KellvynCharacterIntentInferenceEngine(head)
        )
        initializationDetail =
            "KN-004 ativo em modo restrito: cabeçalho local aprovado (" +
                "%.1f".format(Locale.US, head.heldOutTestExactAccuracy * 100.0) +
                "% TEST). Solicitações fora das intenções reconhecidas são recusadas até o Transformer passar pelo benchmark."
        return true
    }

    /**
     * Audits one caller-owned JSONL stream, trains only the bounded authorized sample and
     * returns an explicit audit + gate report. The stream is not closed by this method.
     */
    suspend fun trainOwnMultiBlockModelFromJsonl(
        input: InputStream,
        config: KellvynMultiBlockTrainingConfig = KellvynMultiBlockTrainingConfig(),
        createdAtMillis: Long = System.currentTimeMillis(),
        maxExamples: Int = 3_000,
        maxRetainedUtf8Bytes: Long = 3_000_000L,
        minimumTrainExamples: Int = 100,
        minimumValidationExamples: Int = 20,
        minimumTestExamples: Int = KellvynNeuralBehaviorBenchmark.MINIMUM_EXAMPLES,
        onProgress: ((String) -> Unit)? = null
    ): String {
        val selection = withContext(Dispatchers.IO) {
            val auditContext = currentCoroutineContext()
            KellvynJsonlCorpusReader.read(
                input = input,
                config = config,
                maxExamples = maxExamples,
                maxRetainedUtf8Bytes = maxRetainedUtf8Bytes,
                minimumTrainExamples = minimumTrainExamples,
                minimumValidationExamples = minimumValidationExamples,
                minimumTestExamples = minimumTestExamples,
                cancellationCheck = { auditContext.ensureActive() }
            )
        }
        val audit = selection.report
        val auditSummary = buildString {
            appendLine("AUDITORIA DO CORPUS KN-004")
            appendLine("SHA-256: ${audit.sourceSha256}")
            appendLine("Registros válidos: ${audit.validRecords}/${audit.totalLines}")
            appendLine("Selecionados: TRAIN=${audit.selectedTrain}, VALIDATION=${audit.selectedValidation}, TEST=${audit.selectedTest}")
            appendLine("Bytes selecionados: ${audit.selectedUtf8Bytes}")
            appendLine("Pronto para treino: ${audit.readyForTraining}")
            audit.reasons.forEach { appendLine("- $it") }
        }
        if (!audit.readyForTraining) {
            return auditSummary + "\nTREINAMENTO NÃO INICIADO: o corpus não passou pela auditoria."
        }
        onProgress?.invoke(
            "Corpus aceito: TRAIN=${audit.selectedTrain}, VALIDATION=${audit.selectedValidation}, " +
                "TEST=${audit.selectedTest}; iniciando o Transformer central..."
        )
        val (manifest, trainingSummary) = trainOwnMultiBlockModelWithReport(
            examples = selection.examples,
            config = config,
            createdAtMillis = createdAtMillis,
            onProgress = onProgress
        )
        return auditSummary + "\n" +
            "MANIFESTO: passos=${manifest.totalTrainingSteps}; contexto=${manifest.contextLength}; profundidade=${manifest.depth}; parâmetros aproximados conforme configuração.\n" +
            trainingSummary
    }

    /** Starts the standard owner-selected KN-004 training profile. */
    fun trainOwnMultiBlockModelFromUri(uri: Uri, listener: TrainingListener) {
        trainOwnMultiBlockModelFromUri(
            uri,
            KellvynMultiBlockTrainingConfig(),
            listener
        )
    }

    /**
     * Starts the joint Q/A + KELLVYN/1 profile using one local Transformer.
     * The corpus still passes the same streaming audit, numeric gate and held-out TEST gate.
     */
    fun trainOwnJointProtocolModelFromUri(uri: Uri, listener: TrainingListener) {
        trainOwnMultiBlockModelFromUri(
            uri,
            jointProtocolTrainingConfig(),
            listener,
            jointProtocolProfile = true
        )
    }

    /** Trains the same local Transformer from the deterministic corpus packed into the APK. */
    fun trainOwnBundledJointProtocolModel(listener: TrainingListener) {
        startLocalMultiBlockTraining(
            config = jointProtocolTrainingConfig(),
            jointProtocolProfile = true,
            listener = listener
        ) {
            appContext.assets.open(JOINT_CORPUS_ASSET)
        }
    }

    private fun jointProtocolTrainingConfig() = KellvynMultiBlockTrainingConfig(
        // Prompts peak at 996 BPE tokens; context 1,280 keeps the complete request
        // and makes the selected joint schedule fit within 2.10M optimizer updates.
        // Its measured 232 MiB training working set fits the explicit 256 MiB device budget.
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

    /** Shared local JSONL entry point; profile differences are explicit, never inferred from a provider. */
    private fun trainOwnMultiBlockModelFromUri(
        uri: Uri,
        config: KellvynMultiBlockTrainingConfig,
        listener: TrainingListener,
        jointProtocolProfile: Boolean = false
    ) {
        startLocalMultiBlockTraining(
            config = config,
            jointProtocolProfile = jointProtocolProfile,
            listener = listener
        ) {
            appContext.contentResolver.openInputStream(uri)
                ?: throw IOException("Não foi possível abrir o corpus selecionado.")
        }
    }

    private fun startLocalMultiBlockTraining(
        config: KellvynMultiBlockTrainingConfig,
        jointProtocolProfile: Boolean,
        listener: TrainingListener,
        openInput: () -> InputStream
    ) {
        if (activeTrainingJob?.isActive == true) {
            listener.onError("Já existe um treinamento KN-004 em andamento.")
            return
        }
        if (activeReplyJob?.isActive == true) {
            listener.onError("Aguarde a resposta atual terminar antes de iniciar o treinamento.")
            return
        }
        activeTrainingJob = chatScope.launch {
            try {
                listener.onStatus(
                    if (jointProtocolProfile) {
                        "Carregando o corpus conjunto KELLVYN/1 empacotado localmente..."
                    } else {
                        "Abrindo e auditando o corpus JSONL local..."
                    }
                )
                val input = withContext(Dispatchers.IO) { openInput() }
                val summary = try {
                    if (jointProtocolProfile) {
                        trainOwnMultiBlockModelFromJsonl(
                            input = input,
                            config = config,
                            maxExamples = JOINT_CORPUS_MAX_EXAMPLES,
                            maxRetainedUtf8Bytes = JOINT_CORPUS_MAX_RETAINED_BYTES,
                            minimumTrainExamples = JOINT_CORPUS_MIN_TRAIN,
                            minimumValidationExamples = JOINT_CORPUS_MIN_VALIDATION,
                            minimumTestExamples = JOINT_CORPUS_MIN_TEST,
                            onProgress = listener::onStatus
                        )
                    } else {
                        trainOwnMultiBlockModelFromJsonl(
                            input = input,
                            config = config,
                            onProgress = listener::onStatus
                        )
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { input.close() }
                }
                listener.onComplete(summary)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                listener.onError(
                    error.message?.take(600) ?: "Falha durante o treinamento local KN-004."
                )
            } finally {
                activeTrainingJob = null
            }
        }
    }

    /** Loads the independently versioned KN-004 tokenizer, model and provenance bundle. */
    suspend fun loadOwnMultiBlockModel(): KellvynRestoredMultiBlockBundle? =
        withContext(Dispatchers.IO) {
            neuralModelStore.loadMultiBlock()
        }

    /**
     * Creates a strict KN-004 inference adapter for controlled benchmarks only.
     * MainActivity.isReady() remains false until the full behavioral/device gates pass.
     */
    suspend fun createOwnMultiBlockInferenceEngine(
        config: KellvynMultiBlockInferenceEngine.Config? = null
    ): KellvynMultiBlockInferenceEngine? {
        val bundle = withContext(Dispatchers.IO) {
            neuralModelStore.loadMultiBlockForInference()
        } ?: return null
        val contextLength = bundle.model.config.contextLength
        val quality = KellvynMultiBlockTrainingQualityGate.evaluate(bundle.manifest)
        val modelFingerprint = bundle.model.parameterFingerprint()
        val approvedFingerprint = readinessPreferences.getString(KEY_APPROVED_FINGERPRINT, null)
        val protocolApprovedFingerprint = readinessPreferences.getString(
            KEY_PROTOCOL_APPROVED_FINGERPRINT,
            null
        )
        val hasProtocolCorpus = bundle.manifest.entries.count {
            it.id.startsWith("kn004v4_protocol_")
        } >= KellvynProtocolBehaviorGate.MINIMUM_EXAMPLES
        val transformerApproved = quality.eligibleForProtocolBenchmark &&
            approvedFingerprint == modelFingerprint &&
            hasProtocolCorpus &&
            protocolApprovedFingerprint == modelFingerprint
        val storedHead = withContext(Dispatchers.IO) {
            neuralModelStore.loadCharacterIntentHead()
        }
        val matchingHead = storedHead?.takeIf {
            it.approvedForRouting && it.matchesTrainingManifest(bundle.manifest.entries)
        }
        if (!transformerApproved && matchingHead == null) return null
        if (transformerApproved && contextLength < 128) return null
        // KN-004 generation uses a sliding KV window, so a structured PLAN may
        // be longer than the prompt context. Keep the output ceiling independent of context size.
        val safeDefault = KellvynMultiBlockInferenceEngine.Config(
            maxGenerationTokens = minOf(1_024, maxOf(256, contextLength * 2))
        )
        val approvedDecoderStrategy = if (transformerApproved) {
            readinessPreferences.getString(KEY_APPROVED_DECODER_STRATEGY, null)
                ?.let { runCatching { KellvynDecoderStrategy.valueOf(it) }.getOrNull() }
                ?: KellvynDecoderStrategy.GREEDY
        } else {
            KellvynDecoderStrategy.GREEDY
        }
        // Once the joint KELLVYN/1 Transformer has passed both held-out gates, it owns
        // every decision. The legacy closed-set head is retained only for restricted recovery
        // when the protocol-capable Transformer is not yet approved.
        val restrictedIntentHead = matchingHead.takeUnless { transformerApproved }
        return KellvynMultiBlockInferenceEngine(
            model = bundle.model,
            tokenizer = bundle.tokenizer,
            config = (config ?: safeDefault).copy(decoderStrategy = approvedDecoderStrategy),
            intentHead = restrictedIntentHead,
            transformerFallbackEnabled = transformerApproved
        )
    }

    /**
     * Creates the single central KN cognition loop over the validated KN-004 model.
     * This is a controlled runtime API; it does not connect or enable MainActivity chat.
     */
    suspend fun createOwnMultiBlockCognitiveKernel(
        activeProjectId: String? = null,
        inferenceConfig: KellvynMultiBlockInferenceEngine.Config? = null,
        agentConfig: KellvynAgentConfig = KellvynAgentConfig()
    ): KellvynCognitiveKernel? {
        val inference = createOwnMultiBlockInferenceEngine(inferenceConfig) ?: return null
        val resolvedProjectId = activeProjectId ?: withContext(Dispatchers.IO) {
            projectWorkspace.listProjects().singleOrNull()?.id
        }
        return createCentralCognition(
            inference = inference,
            activeProjectId = resolvedProjectId,
            config = agentConfig
        )
    }

    /**
     * Restores a locally trained KN-003 model and wraps it in the strict inference adapter.
     * This makes the adapter available to controlled tests; it does not enable MainActivity chat.
     */
    suspend fun createOwnTransformerInferenceEngine(
        config: KellvynTransformerInferenceEngine.Config? = null
    ): KellvynTransformerInferenceEngine? {
        val bundle = loadOwnTransformerModel() ?: return null
        val contextLength = bundle.model.config.contextLength
        // This is only an entry gate for the stricter KELLVYN/1 protocol benchmark. It does
        // not establish conversational ability or production readiness.
        if (contextLength < 128) return null
        val quality = KellvynTransformerTrainingQualityGate.evaluate(bundle.manifest)
        if (!quality.eligibleForProtocolBenchmark) return null
        val safeDefault = KellvynTransformerInferenceEngine.Config(
            maxGenerationTokens =
                KellvynTransformerInferenceEngine.safeDefaultGenerationTokens(contextLength)
        )
        return KellvynTransformerInferenceEngine(
            model = bundle.model,
            tokenizer = bundle.tokenizer,
            config = config ?: safeDefault
        )
    }

    /** Loads the KN-003 bundle only after validating its checksum and manifest. */
    suspend fun loadOwnTransformerModel(): KellvynRestoredTransformerBundle? =
        withContext(Dispatchers.IO) {
            neuralModelStore.loadTransformer()
        }

    /** Loads the last integrity-checked local tokenizer/model bundle, if one exists. */
    suspend fun loadOwnNeuralModel(): KellvynRestoredNeuralBundle? =
        withContext(Dispatchers.IO) {
            neuralModelStore.load()
        }

    /** Deletes the locally trained model and all recovery files. */
    suspend fun deleteOwnNeuralModel() = withContext(Dispatchers.IO) {
        neuralModelStore.delete()
    }

    /**
     * Records owner approval for one exact file write. The returned one-use ID must be
     * attached to the same project/path/content; changing any field invalidates it.
     * The UI must call this only after the owner explicitly confirms the proposed diff.
     */
    fun approveProjectFileWrite(projectId: String, path: String, content: String): String =
        projectWriteApprovalGate.approveWrite(projectId, path, content)

    /** Records a separate one-use owner approval for deleting one exact file. */
    fun approveProjectFileDeletion(projectId: String, path: String): String =
        projectWriteApprovalGate.approveDelete(projectId, path)

    /** Builds the shared local tool catalogue for the single central decision loop. */
    fun createProjectWorkspaceToolRegistry(
        activeProjectId: String? = null
    ): KellvynToolRegistry {
        val workspaceTools = KellvynProjectWorkspaceTools.create(projectWorkspace, projectWriteApprovalGate)
        val resourceTools = KellvynResourceTools.create { resourceSnapshot() }
        val automationTools = KellvynAutomationTools.create(
            pendingCountProvider = { resourceRuntime.pendingScheduledTaskCount() },
            scheduleResourceSnapshot = { delayMillis ->
                resourceRuntime.enqueueResourceSnapshotProbe(delayMillis)
            },
            taskStatusProvider = { taskId ->
                resourceRuntime.scheduledTaskStatus(taskId)
            },
            cancelQueuedTask = { taskId ->
                resourceRuntime.cancelQueuedScheduledTask(taskId)
            }
        )
        val registeredCapabilities = resourceRuntime.studioModules.manifests()
            .flatMap { it.capabilities }
            .toSet()
        val studioTools = resourceRuntime.studioModules.toolsForCapabilities(
            registeredCapabilities
        )
        val memoryAddresses = memoryAddressesFor(activeProjectId)
        val memoryTools = KellvynMemoryTools.create(localMemory, addressProvider = { memoryAddresses })
        val artifactTools = KellvynArtifactTools.create(resourceRuntime.artifacts)
        // Keep lazy module adapters separate from true central tools so the inventory
        // can report REGISTERED_LAZY modules without counting them as core engines.
        val centralTools = workspaceTools + resourceTools + automationTools + memoryTools + artifactTools
        val allTools = centralTools + studioTools
        val catalogTool = KellvynInvisibleStudioCatalogTool.create(
            moduleManager = resourceRuntime.studioModules,
            coreToolSpecs = centralTools.map { it.spec }
        )
        return KellvynToolRegistry(allTools + catalogTool)
    }

    /**
     * Creates the single central KN decision loop with the local memory, planner,
     * workspace tools, resource governor, traces and network-read gate.
     *
     * Delegation is disabled inside KellvynCognitiveKernel regardless of the supplied
     * config. The caller must provide an explicitly approved inference engine.
     */
    fun createCentralCognition(
        inference: KellvynInferenceEngine,
        activeProjectId: String? = null,
        config: KellvynAgentConfig = KellvynAgentConfig()
    ): KellvynCognitiveKernel {
        val addresses = memoryAddressesFor(activeProjectId)
        return KellvynCognitiveKernel(
            inference = inference,
            tools = createProjectWorkspaceToolRegistry(activeProjectId),
            authorization = KellvynProjectWorkspaceTools.authorization(projectWriteApprovalGate),
            config = config,
            memory = localMemory,
            memoryAddresses = addresses,
            projectContextRetriever = projectContextRetriever,
            activeProjectId = activeProjectId,
            taskCheckpoints = taskCheckpointRepository,
            taskBroker = taskBroker,
            networkReadEnabled = { KellvynWebAccessGate.isEnabled(appContext) },
            traceSessionFactory = {
                KellvynAgentLabTraceSession.create(agentLabTraceRecorder)
            },
            resourceSnapshotProvider = { resourceRuntime.snapshot() }
        )
    }

    /**
     * Legacy compatibility API. The default configuration now disables delegation.
     * New application code must use createCentralCognition.
     */
    @Deprecated("Use createCentralCognition; specialist-agent orchestration is legacy.")
    suspend fun createProjectWorkspaceAgent(
        inference: KellvynInferenceEngine,
        activeProjectId: String? = null,
        config: KellvynAgentConfig = KellvynAgentConfig()
    ): KellvynAgent = createAgent(
        inference = inference,
        tools = createProjectWorkspaceToolRegistry(activeProjectId),
        activeProjectId = activeProjectId,
        authorization = KellvynProjectWorkspaceTools.authorization(projectWriteApprovalGate),
        config = config.copy(
            systemInstruction = config.systemInstruction +
                "\n\nWORKSPACE LOCAL: use workspace_list_projects, workspace_list_files e " +
                "workspace_read_file para inspecionar. workspace_write_file e workspace_delete_file " +
                "só podem ser chamadas quando o aplicativo fornecer um approval_id válido para " +
                "o mesmo projeto, caminho e conteúdo/operação. Nunca invente, altere ou reutilize " +
                "approval_id. Se não houver aprovação, pare e solicite autorização explícita."
        )
    )

    /**
     * Creates the same Kellvyn agent with local memory and optional active-project context.
     * No inference backend is created here; the caller must supply an approved engine.
     */
    suspend fun createAgent(
        inference: KellvynInferenceEngine,
        tools: KellvynToolRegistry,
        activeProjectId: String? = null,
        authorization: KellvynToolAuthorization = ReadOnlyKellvynAuthorization,
        config: KellvynAgentConfig = KellvynAgentConfig()
    ): KellvynAgent {
        val addresses = memoryAddressesFor(activeProjectId)
        val scopedTools = tools.names()
            .filter { it != "memory_search" }
            .map { name -> requireNotNull(tools.find(name)) } +
            KellvynMemoryTools.create(localMemory, addressProvider = { addresses })

        return KellvynAgent(
            inference = inference,
            tools = KellvynToolRegistry(scopedTools),
            authorization = KellvynNetworkReadAuthorization(
                delegate = authorization,
                networkReadEnabled = { KellvynWebAccessGate.isEnabled(appContext) }
            ),
            config = config,
            memory = localMemory,
            memoryAddresses = addresses,
            projectContextRetriever = projectContextRetriever,
            activeProjectId = activeProjectId,
            taskCheckpoints = taskCheckpointRepository,
            taskBroker = taskBroker,
            networkReadEnabled = { KellvynWebAccessGate.isEnabled(appContext) },
            traceSessionFactory = {
                KellvynAgentLabTraceSession.create(agentLabTraceRecorder)
            },
            resourceSnapshotProvider = { resourceRuntime.snapshot() }
        )
    }

    /**
     * Runs a sequential, independently verified specialist suite with active or experimental
     * candidate profiles and registered tools. Candidate profiles are evaluated in memory only:
     * this method never stages, approves, promotes or rolls them back. Every case is attached to one
     * encrypted local experiment trace. Executor/verifier are supplied by trusted application code.
     */
    suspend fun runAgentLabBenchmarkSuite(
        executor: KellvynSpecialistBenchmarkExecutor,
        verifier: KellvynSpecialistBenchmarkVerifier,
        cases: List<KellvynSpecialistBenchmarkCase> = KellvynSpecialistBenchmarkRegistry.default().cases(),
        activeProjectId: String? = null,
        candidateProfiles: List<KellvynSpecialistProfile>? = null
    ): KellvynSpecialistBenchmarkReport {
        val profiles = candidateProfiles ?: activeSpecialistProfiles()
        val availableTools = createProjectWorkspaceToolRegistry(activeProjectId).descriptions()
        val harness = KellvynSpecialistEvaluationHarness(
            executor = executor,
            verifier = verifier,
            traceSessionFactory = {
                KellvynAgentLabTraceSession.create(agentLabTraceRecorder)
            }
        )
        return harness.runSuite(
            cases = cases,
            profiles = profiles,
            availableTools = availableTools,
            allowNetworkRead = KellvynWebAccessGate.isEnabled(appContext)
        )
    }

    /**
     * Convenience entry point for a real local inference engine. It constructs the production
     * benchmark executor from this runtime's registered tools and shared resource broker.
     * A separately supplied verifier is still mandatory; the executor never grades itself.
     */
    suspend fun runAgentLabBenchmarkSuite(
        inference: KellvynInferenceEngine,
        verifier: KellvynSpecialistBenchmarkVerifier,
        config: KellvynAgentConfig = KellvynAgentConfig(),
        cases: List<KellvynSpecialistBenchmarkCase> = KellvynSpecialistBenchmarkRegistry.default().cases(),
        activeProjectId: String? = null,
        candidateProfiles: List<KellvynSpecialistProfile>? = null
    ): KellvynSpecialistBenchmarkReport {
        val executor = KellvynSpecialistAgentBenchmarkExecutor(
            inference = inference,
            registeredTools = createProjectWorkspaceToolRegistry(activeProjectId),
            config = config,
            taskBroker = taskBroker,
            networkReadEnabled = { KellvynWebAccessGate.isEnabled(appContext) },
            traceSessionFactory = {
                KellvynAgentLabTraceSession.create(agentLabTraceRecorder)
            },
            resourceSnapshotProvider = { resourceRuntime.snapshot() }
        )
        return runAgentLabBenchmarkSuite(
            executor = executor,
            verifier = verifier,
            cases = cases,
            activeProjectId = activeProjectId,
            candidateProfiles = candidateProfiles
        )
    }

    /** Returns whether local trace persistence is currently healthy. */
    fun agentLabTraceRecorderHealth(): KellvynAgentLabTraceRecorderHealth =
        agentLabTraceRecorder.health()

    /**
     * Explicit owner-only cleanup. The store removes only complete, terminal traces whose
     * entire authenticated hash chain validates and whose final event predates the cutoff.
     * This operation is never registered as an agent tool.
     */
    suspend fun pruneAgentLabTracesBefore(
        cutoffMillis: Long,
        ownerConfirmed: Boolean
    ): Int {
        require(ownerConfirmed) {
            "A limpeza de traces exige confirmação explícita do proprietário no código confiável."
        }
        return withContext(Dispatchers.IO) {
            agentLabTraceStore.pruneCompletedBefore(cutoffMillis)
        }
    }

    /** Returns up to 16 newest local trace summaries after validating each event chain. */
    suspend fun agentLabTraceSummaries(): List<KellvynAgentLabTraceSummary> =
        withContext(Dispatchers.IO) { agentLabTraceStore.summaries().take(16) }

    /** Returns a bounded, integrity-checked timeline for the requested local trace. */
    suspend fun agentLabTraceHistory(
        traceId: String
    ): List<KellvynAgentLabTraceRecord> =
        withContext(Dispatchers.IO) { agentLabTraceStore.historyTail(traceId, 48) }

    /** Returns the owner-approved profiles; staged drafts never affect this list. */
    suspend fun activeSpecialistProfiles(): List<KellvynSpecialistProfile> =
        withContext(Dispatchers.IO) {
            val loaded = specialistProfileStore.activeProfiles(
                KellvynSpecialistProfileRegistry.default().profiles()
            )
            activeSpecialistProfilesSnapshot = loaded
            loaded
        }

    /** A point-in-time snapshot used by optimistic concurrency checks in the hidden Studio. */
    suspend fun specialistProfileLedgerHash(): String? =
        withContext(Dispatchers.IO) { specialistProfileStore.latestRecordSha256() }

    suspend fun specialistProfileHistory(
        role: KellvynSpecialistRole
    ): List<KellvynSpecialistProfileVersionMetadata> =
        withContext(Dispatchers.IO) { specialistProfileStore.history(role) }

    suspend fun specialistProfileDiff(
        role: KellvynSpecialistRole,
        candidate: KellvynSpecialistProfile
    ): List<String> = withContext(Dispatchers.IO) {
        require(candidate.role == role) { "O papel do candidato não corresponde à revisão solicitada." }
        val active = specialistProfileStore.activeProfile(
            KellvynSpecialistProfileRegistry.default().requireProfile(role)
        )
        specialistProfileStore.diff(active, candidate)
    }

    /**
     * Saves a proposed revision without activating it. This method is an internal app API,
     * not an agent tool. The caller must first show and review the diff with the owner.
     */
    suspend fun stageSpecialistProfileRevision(
        candidate: KellvynSpecialistProfile,
        expectedActiveProfileSha256: String,
        expectedLedgerSha256: String?,
        reason: String
    ): KellvynSpecialistProfileVersionMetadata = withContext(Dispatchers.IO) {
        specialistProfileStore.stage(
            candidate = candidate,
            fallbackActiveProfile = KellvynSpecialistProfileRegistry.default()
                .requireProfile(candidate.role),
            expectedActiveProfileSha256 = expectedActiveProfileSha256,
            expectedLedgerSha256 = expectedLedgerSha256,
            actor = "agent-creation-studio",
            reason = reason,
            createdAtMillis = System.currentTimeMillis()
        )
    }

    /**
     * Activates only the exact reviewed candidate hash. ownerConfirmed must originate from
     * an explicit owner confirmation in trusted application code; the agent cannot invoke it.
     */
    suspend fun approveSpecialistProfileRevision(
        role: KellvynSpecialistRole,
        candidateVersion: Int,
        candidateSha256: String,
        expectedActiveProfileSha256: String,
        expectedLedgerSha256: String?,
        reason: String,
        ownerConfirmed: Boolean
    ): KellvynSpecialistProfileVersionMetadata = withContext(Dispatchers.IO) {
        val approved = specialistProfileStore.approve(
            role = role,
            candidateVersion = candidateVersion,
            candidateSha256 = candidateSha256,
            fallbackActiveProfile = KellvynSpecialistProfileRegistry.default().requireProfile(role),
            expectedActiveProfileSha256 = expectedActiveProfileSha256,
            expectedLedgerSha256 = expectedLedgerSha256,
            approver = "owner",
            reason = reason,
            ownerConfirmed = ownerConfirmed,
            createdAtMillis = System.currentTimeMillis()
        )
        activeSpecialistProfilesSnapshot = specialistProfileStore.activeProfiles(
            KellvynSpecialistProfileRegistry.default().profiles()
        )
        approved
    }

    /** Explicitly restores a previously approved profile revision; never deletes history. */
    suspend fun rollbackSpecialistProfileRevision(
        role: KellvynSpecialistRole,
        targetVersion: Int,
        expectedActiveProfileSha256: String,
        expectedLedgerSha256: String?,
        reason: String,
        ownerConfirmed: Boolean
    ): KellvynSpecialistProfileVersionMetadata = withContext(Dispatchers.IO) {
        val rolledBack = specialistProfileStore.rollback(
            role = role,
            targetVersion = targetVersion,
            fallbackActiveProfile = KellvynSpecialistProfileRegistry.default().requireProfile(role),
            expectedActiveProfileSha256 = expectedActiveProfileSha256,
            expectedLedgerSha256 = expectedLedgerSha256,
            approver = "owner",
            reason = reason,
            ownerConfirmed = ownerConfirmed,
            createdAtMillis = System.currentTimeMillis()
        )
        activeSpecialistProfilesSnapshot = specialistProfileStore.activeProfiles(
            KellvynSpecialistProfileRegistry.default().profiles()
        )
        rolledBack
    }

    private suspend fun activeSpecialistProfileRegistry(): KellvynSpecialistProfileRegistry =
        KellvynSpecialistProfileRegistry(activeSpecialistProfiles())

    private fun memoryAddressesFor(activeProjectId: String?): List<KellvynMemoryAddress> {
        val addresses = mutableListOf(KellvynMemoryAddress.global())
        if (!activeProjectId.isNullOrBlank()) {
            require(activeProjectId.matches(Regex("[a-z0-9][a-z0-9-]{0,60}"))) {
                "Identificador de projeto ativo inválido."
            }
            require(projectWorkspace.getProject(activeProjectId) != null) {
                "O projeto ativo não existe no workspace privado."
            }
            addresses += KellvynMemoryAddress.project(activeProjectId)
        }
        return addresses.toList()
    }

    private suspend fun <T> runHeavyTask(
        taskId: String,
        estimatedWorkingSetBytes: Long = 0L,
        operation: suspend () -> T
    ): T = taskBroker.execute(
        KellvynResourceRequest(
            taskId = taskId.take(96),
            workload = KellvynWorkloadClass.HEAVY,
            estimatedWorkingSetBytes = estimatedWorkingSetBytes
        ),
        operation
    )

    /** A tela só é liberada quando os gates aprovam exatamente este fingerprint. */
    fun isReady(): Boolean = centralKernel != null

    /** True only when the APK contains the checksummed-in-build offline joint training corpus. */
    fun hasBundledJointTrainingCorpus(): Boolean = try {
        appContext.assets.open(JOINT_CORPUS_ASSET).use { input ->
            input.read() == '{'.code
        }
    } catch (_: Exception) {
        false
    }

    /** Indica quando o runtime já mantém turnos estruturados desta conversa. */
    fun hasActiveConversation(): Boolean = conversationContext.hasConversation()

    private fun initializeCentralKernel() {
        if (centralKernel != null || initializationJob?.isActive == true) return
        initializationJob = chatScope.launch {
            try {
                initializationDetail = "Validando checkpoint KN-004 local..."
                ensureBundledCharacterIntentHeadAvailable()
                val status = withContext(Dispatchers.IO) { neuralChatRuntime.initialize() }
                if (!status.ready) {
                    neuralChatRuntime.unload()
                    if (activateApprovedIntentOnlyKernel()) return@launch
                    initializationDetail = status.detail
                    return@launch
                }
                if (!status.qualityApprovedForBenchmark) {
                    neuralChatRuntime.unload()
                    if (activateApprovedIntentOnlyKernel()) return@launch
                    initializationDetail = status.qualityReasons.joinToString(" ")
                        .ifBlank { "O checkpoint KN-004 não passou pelo gate numérico." }
                    return@launch
                }
                val approvedFingerprint = readinessPreferences.getString(
                    KEY_APPROVED_FINGERPRINT,
                    null
                )
                val protocolApprovedFingerprint = readinessPreferences.getString(
                    KEY_PROTOCOL_APPROVED_FINGERPRINT,
                    null
                )
                if (!status.protocolCorpusPresent ||
                    protocolApprovedFingerprint.isNullOrBlank() ||
                    protocolApprovedFingerprint != status.modelFingerprint
                ) {
                    neuralChatRuntime.unload()
                    if (activateApprovedIntentOnlyKernel()) return@launch
                    initializationDetail =
                        "O checkpoint não possui aprovação KELLVYN/1 para FINAL, CALL_TOOL e PLAN. Treine o corpus conjunto e passe pelo gate específico de TEST."
                    return@launch
                }
                if (approvedFingerprint.isNullOrBlank() ||
                    approvedFingerprint != status.modelFingerprint
                ) {
                    neuralChatRuntime.unload()
                    if (activateApprovedIntentOnlyKernel()) return@launch
                    initializationDetail =
                        "O checkpoint passou pela checagem numérica, mas ainda não foi aprovado " +
                        "pelo benchmark comportamental TEST deste mesmo conjunto de pesos."
                    return@launch
                }
                // Release the benchmark loader before loading the same weights into the
                // central Q/A inference engine; never keep two inference copies resident.
                neuralChatRuntime.unload()
                val kernel = withContext(Dispatchers.IO) {
                    createOwnMultiBlockCognitiveKernel()
                }
                if (kernel == null) {
                    initializationDetail =
                        "Não foi possível montar o kernel central a partir do checkpoint aprovado."
                    return@launch
                }
                centralKernel = kernel
                initializationDetail = "KN-004 KELLVYN/1 aprovado e carregado: FINAL, CALL_TOOL e PLAN passaram pelos gates de TEST."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                centralKernel = null
                initializationDetail = error.message?.take(500)
                    ?: "Falha ao inicializar o kernel KN-004."
            }
        }
    }

    /**
     * Installs the Kotlin-trained, checksummed intent-head asset on first launch.
     * This is a closed-set offline capability, not a replacement for the Transformer.
     */
    private suspend fun ensureBundledCharacterIntentHeadAvailable(): Boolean =
        withContext(Dispatchers.IO) {
            val existing = try {
                neuralModelStore.loadCharacterIntentHead()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (existing?.approvedForRouting == true) return@withContext true

            val bundled = try {
                appContext.assets.open("kn004/intent.head").use { input ->
                    KellvynCharacterIntentHead.readCheckpoint(input)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withContext false
            }
            if (!bundled.approvedForRouting) return@withContext false
            neuralModelStore.saveCharacterIntentHead(bundled)
            true
        }

    private fun refreshCentralKernel() {
        centralKernel = null
        initializationJob?.cancel()
        initializeCentralKernel()
    }

    fun reply(prompt: String, attachmentUri: Uri?, attachmentName: String?, listener: Listener) {
        if (prompt.isBlank()) {
            listener.onError("A mensagem está vazia.")
            return
        }
        if (KellvynLocalTrainingRequest.isExplicit(prompt)) {
            val jointProtocol = KellvynLocalTrainingRequest.isJointProtocolExplicit(prompt)
            val useBundledCorpus = jointProtocol && attachmentUri == null &&
                hasBundledJointTrainingCorpus()
            val useSelectedJsonl = attachmentUri != null &&
                KellvynLocalTrainingRequest.isJsonlFile(attachmentName)
            if (!useBundledCorpus && !useSelectedJsonl) {
                listener.onError(
                    if (jointProtocol) {
                        "O corpus conjunto KELLVYN/1 não está disponível nesta APK. Reinstale a versão que contém o corpus offline ou anexe um arquivo .jsonl."
                    } else {
                        "Para treinar o perfil padrão do KN-004, anexe um arquivo .jsonl em + → Imagem ou arquivo."
                    }
                )
                return
            }
            val trainingListener = object : TrainingListener {
                override fun onStatus(message: String) = listener.onStatus(message)

                override fun onComplete(summary: String) =
                    listener.onComplete(
                        summary,
                        if (jointProtocol) {
                            "KN-004 • treino conjunto KELLVYN/1"
                        } else {
                            "KN-004 • treinamento local"
                        }
                    )

                override fun onError(message: String) = listener.onError(message)
            }
            if (jointProtocol) {
                if (useBundledCorpus) {
                    trainOwnBundledJointProtocolModel(trainingListener)
                } else {
                    trainOwnJointProtocolModelFromUri(requireNotNull(attachmentUri), trainingListener)
                }
            } else {
                trainOwnMultiBlockModelFromUri(requireNotNull(attachmentUri), trainingListener)
            }
            return
        }
        if (activeTrainingJob?.isActive == true) {
            listener.onError("O treinamento local KN-004 está em andamento; o chat será liberado após a validação.")
            return
        }
        if (activeReplyJob?.isActive == true) {
            listener.onError("A Kellvyn já está executando esta mensagem.")
            return
        }
        activeReplyJob = chatScope.launch {
            try {
                // A license reply resumes the exact pending APK build without requiring a
                // second model inference or bypassing the owner's explicit SDK acceptance.
                val resumedBuild = localProjectBuilder.handleSdkLicenseAcceptance(
                    prompt = prompt,
                    onBeforeBuild = {
                        listener.onStatus("KN-004: iniciando a compilação Android local...")
                    },
                    onProgress = { status -> listener.onStatus(status) }
                )
                if (resumedBuild != null) {
                    conversationContext.appendTurn(prompt, resumedBuild)
                    listener.onComplete(resumedBuild, "KN-004 • compilador Android local")
                    return@launch
                }

                if (centralKernel == null) {
                    listener.onStatus("Preparando o cérebro local KN-004...")
                    initializeCentralKernel()
                    initializationJob?.join()
                }
                val kernel = centralKernel
                if (kernel == null) {
                    listener.onError(
                        initializationDetail.ifBlank {
                            "O kernel local KN-004 ainda não passou pela validação."
                        }
                    )
                    return@launch
                }
                listener.onStatus("KN-004: gerando uma resposta local...")
                // For explicit Android/APK requests, include the real compiler contract
                // in the central brain's prompt before asking it to generate source files.
                var effectivePrompt = localProjectBuilder.addCompilerContract(prompt)
                if (attachmentUri != null) {
                    val taskId = "chat-${System.currentTimeMillis()}"
                    val artifact = withContext(Dispatchers.IO) {
                        importUserImageArtifact(
                            uri = attachmentUri,
                            displayName = attachmentName ?: "imagem",
                            taskId = taskId
                        )
                    }
                    effectivePrompt += "\n\n[ANEXO DE IMAGEM IMPORTADO NO ARMAZENAMENTO PRIVADO: " +
                        "artifact_id=${artifact.id}; media_type=${artifact.mediaType}; " +
                        "sha256=${artifact.sha256}. Use as ferramentas de imagem registradas " +
                        "se precisar inspecionar ou transformar o artefato.]"
                }
                val previousTurns = conversationContext.snapshot()
                when (val result = withContext(Dispatchers.Default) {
                    kernel.process(effectivePrompt, previousTurns)
                }) {
                    is KellvynAgentResult.Completed -> {
                        val buildAnswer = localProjectBuilder.compileGeneratedProject(
                            prompt = prompt,
                            response = result.answer,
                            onBeforeBuild = {
                                listener.onStatus("KN-004: preparando o compilador Android local...")
                            },
                            onProgress = { status -> listener.onStatus(status) }
                        )
                        val answer = buildAnswer ?: result.answer
                        conversationContext.appendTurn(effectivePrompt, answer)
                        listener.onComplete(
                            answer,
                            if (buildAnswer == null) "KN-004 local"
                            else "KN-004 • compilador Android local"
                        )
                    }
                    is KellvynAgentResult.Planned -> {
                        val planNotice = "Plano registrado e salvo com ${result.state.plan.steps.size} etapas. " +
                            "Ele ainda aguarda a aprovação explícita das etapas de execução."
                        conversationContext.appendTurn(effectivePrompt, planNotice)
                        listener.onComplete(planNotice, "KN-004 • plano salvo")
                    }
                    is KellvynAgentResult.Failed -> {
                        conversationContext.appendTurn(
                            effectivePrompt,
                            "A solicitação anterior não foi concluída: ${result.reason.take(1_200)}"
                        )
                        listener.onError(result.reason)
                    }
                    is KellvynAgentResult.LimitReached -> {
                        conversationContext.appendTurn(
                            effectivePrompt,
                            "A solicitação anterior atingiu um limite: ${result.reason.take(1_200)}"
                        )
                        listener.onError(result.reason)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                listener.onError(
                    error.message?.take(800) ?: "A execução KN-004 falhou sem uma mensagem detalhada."
                )
            } finally {
                activeReplyJob = null
            }
        }
    }

    fun resetConversation() {
        activeReplyJob?.cancel()
        activeReplyJob = null
        conversationContext.clear()
    }

    fun resetConversationAndWait() = resetConversation()

    fun close() {
        activeReplyJob?.cancel()
        chatScope.cancel()
        conversationContext.clear()
        neuralChatRuntime.unload()
        memoryRepository.close()
    }

    private class BoundedArtifactInputStream(
        input: InputStream,
        private val maxBytes: Long
    ) : FilterInputStream(input) {
        private var bytesRead = 0L

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) {
                bytesRead++
                if (bytesRead > maxBytes) throw IOException("O anexo excede o limite de 64 MiB.")
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = super.read(buffer, offset, length)
            if (count > 0) {
                bytesRead += count.toLong()
                if (bytesRead > maxBytes) throw IOException("O anexo excede o limite de 64 MiB.")
            }
            return count
        }
    }

    private companion object {
        const val MAX_IMPORTED_IMAGE_BYTES = 64L * 1024L * 1024L
        const val JOINT_CORPUS_ASSET = "kn004/kn_joint_seed_v10.jsonl"
        const val JOINT_CORPUS_MAX_EXAMPLES = 3_000
        const val JOINT_CORPUS_MAX_RETAINED_BYTES = 8_000_000L
        const val JOINT_CORPUS_MIN_TRAIN = 1_800
        const val JOINT_CORPUS_MIN_VALIDATION = 317
        const val JOINT_CORPUS_MIN_TEST = 634
        const val KEY_APPROVED_FINGERPRINT = "kn004.behavior.fingerprint"
        const val KEY_PROTOCOL_APPROVED_FINGERPRINT = "kn004.protocol.behavior.fingerprint"
        const val KEY_APPROVED_TEST_COUNT = "kn004.behavior.test_count"
        const val KEY_APPROVED_EXACT_RATE = "kn004.behavior.exact_rate"
        const val KEY_APPROVED_TOKEN_F1 = "kn004.behavior.token_f1"
        const val KEY_APPROVED_DECODER_STRATEGY = "kn004.behavior.decoder_strategy"
        const val KEY_APPROVED_AT_MILLIS = "kn004.behavior.approved_at"
    }
}
