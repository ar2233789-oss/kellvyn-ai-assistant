package com.kellvyn.assistant

import android.content.Context
import android.net.Uri

/**
 * Keeps the approved chat screen API unchanged while routing every turn through
 * the single central KN-004 kernel and its registered local tools.
 */
class LocalBrain(context: Context) : AutoCloseable {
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

    private val runtime = KellvynRuntime(context.applicationContext)

    /**
     * The locked chat screen uses this as its local-request gate. A bundled trainable
     * corpus lets the explicit KELLVYN/1 training command reach the runtime even before
     * the Transformer checkpoint exists; ordinary replies still fail closed until approval.
     */
    fun hasModel(): Boolean =
        runtime.isReady() || runtime.hasBundledJointTrainingCorpus()

    /** External bot services require an approved central kernel, never just a trainable corpus. */
    fun hasApprovedRuntime(): Boolean = runtime.isReady()

    /** Allows an explicit local JSONL training request before a checkpoint is installed. */
    fun canStartLocalTraining(prompt: String, attachmentName: String?): Boolean =
        !attachmentName.isNullOrBlank() &&
            KellvynLocalTrainingRequest.isExplicit(prompt) &&
            KellvynLocalTrainingRequest.isJsonlFile(attachmentName)

    fun hasActiveConversation(): Boolean = runtime.hasActiveConversation()

    fun resetConversation() = runtime.resetConversation()

    fun resetConversationAndWait() = runtime.resetConversationAndWait()

    fun trainOwnMultiBlockModelFromUri(uri: Uri, listener: TrainingListener) {
        runtime.trainOwnMultiBlockModelFromUri(uri, object : KellvynRuntime.TrainingListener {
            override fun onStatus(message: String) = listener.onStatus(message)
            override fun onComplete(summary: String) = listener.onComplete(summary)
            override fun onError(message: String) = listener.onError(message)
        })
    }

    /** Explicit KELLVYN/1 training uses the same single local Transformer and strict gates. */
    fun canStartJointProtocolTraining(prompt: String, attachmentName: String?): Boolean =
        !attachmentName.isNullOrBlank() &&
            KellvynLocalTrainingRequest.isJointProtocolExplicit(prompt) &&
            KellvynLocalTrainingRequest.isJsonlFile(attachmentName)

    fun trainOwnJointProtocolModelFromUri(uri: Uri, listener: TrainingListener) {
        runtime.trainOwnJointProtocolModelFromUri(uri, object : KellvynRuntime.TrainingListener {
            override fun onStatus(message: String) = listener.onStatus(message)
            override fun onComplete(summary: String) = listener.onComplete(summary)
            override fun onError(message: String) = listener.onError(message)
        })
    }

    /** The bundled corpus is used only after an explicit owner training command. */
    fun canStartBundledJointProtocolTraining(prompt: String): Boolean =
        KellvynLocalTrainingRequest.isJointProtocolExplicit(prompt)

    fun trainOwnBundledJointProtocolModel(listener: TrainingListener) {
        runtime.trainOwnBundledJointProtocolModel(object : KellvynRuntime.TrainingListener {
            override fun onStatus(message: String) = listener.onStatus(message)
            override fun onComplete(summary: String) = listener.onComplete(summary)
            override fun onError(message: String) = listener.onError(message)
        })
    }

    fun reply(
        prompt: String,
        attachmentUri: Uri?,
        attachmentName: String?,
        listener: Listener
    ) {
        runtime.reply(
            prompt = prompt,
            attachmentUri = attachmentUri,
            attachmentName = attachmentName,
            listener = object : KellvynRuntime.Listener {
                override fun onStatus(message: String) = listener.onStatus(message)
                override fun onPartial(text: String) = listener.onPartial(text)
                override fun onComplete(text: String, backend: String) =
                    listener.onComplete(text, backend)
                override fun onError(message: String) = listener.onError(message)
            }
        )
    }

    override fun close() = runtime.close()
}
