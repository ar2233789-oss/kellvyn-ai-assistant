package com.kellvyn.assistant

import android.content.Context
import java.util.UUID

/**
 * n8n is an execution/automation bridge, not another language model or decision-maker.
 * The only initial capability is creating an immutable request marked PENDING_APPROVAL.
 */
internal object KellvynN8nTools {
    const val TOOL_NAME = "n8n_create_pending_task"
    val ALLOWED_CATEGORIES = setOf("research", "organization", "communication", "device")

    fun create(context: Context): List<KellvynAgentTool> {
        val app = context.applicationContext
        return listOf(
            KellvynN8nTaskTool(
                connectionProvider = { KellvynN8nConnectionStore.read(app) },
                networkAccessEnabled = { KellvynWebAccessGate.isEnabled(app) },
                submitter = KellvynN8nWebhookClient()
            )
        )
    }
}

internal class KellvynN8nTaskTool(
    private val connectionProvider: () -> KellvynN8nConnection?,
    private val networkAccessEnabled: () -> Boolean,
    private val submitter: KellvynN8nTaskSubmitter
) : KellvynAgentTool {
    override val spec = KellvynToolSpec(
        name = KellvynN8nTools.TOOL_NAME,
        description = "Registra no n8n um pedido de automação como PENDENTE DE APROVAÇÃO. Não executa scripts nem ações externas diretamente. Categorias permitidas: research, organization, communication, device.",
        requiredArguments = setOf("title", "category", "details"),
        risk = KellvynToolRisk.APPEND_ONLY_TASK_CREATE,
        timeoutMs = 18_000L,
        argumentSchemas = listOf(
            KellvynToolArgumentSchema(
                name = "title",
                type = KellvynToolArgumentType.TEXT,
                maxLength = 100
            ),
            KellvynToolArgumentSchema(
                name = "category",
                type = KellvynToolArgumentType.ENUM,
                maxLength = 16,
                allowedValues = KellvynN8nTools.ALLOWED_CATEGORIES
            ),
            KellvynToolArgumentSchema(
                name = "details",
                type = KellvynToolArgumentType.TEXT,
                maxLength = 2_800
            )
        ),
        workloadClass = KellvynWorkloadClass.STANDARD,
        estimatedWorkingSetBytes = 2L * 1024L * 1024L,
        capabilities = setOf(KellvynStudioCapability.WORKFLOW_AUTOMATION)
    )

    override suspend fun execute(arguments: Map<String, String>): KellvynToolResult {
        if (arguments.keys != setOf("title", "category", "details")) {
            return KellvynToolResult(false, "O pedido n8n exige somente título, categoria e detalhes.")
        }
        val title = arguments["title"]?.trim().orEmpty()
        val category = arguments["category"]?.trim().orEmpty()
        val details = arguments["details"]?.trim().orEmpty()
        if (title.isBlank() || title.length > 100 || title.any { it.isISOControl() }) {
            return KellvynToolResult(false, "O título do pedido é inválido.")
        }
        if (category !in KellvynN8nTools.ALLOWED_CATEGORIES) {
            return KellvynToolResult(false, "A categoria do pedido não está autorizada.")
        }
        if (details.isBlank() || details.length > 2_800 || details.any { it.isISOControl() && it != '\n' && it != '\t' }) {
            return KellvynToolResult(false, "Os detalhes do pedido são inválidos.")
        }
        if (!networkAccessEnabled()) {
            return KellvynToolResult(false, "Ative Acesso à Web para permitir comunicação com o n8n.")
        }
        val connection = connectionProvider()
            ?: return KellvynToolResult(false, "O n8n ainda não foi configurado neste aparelho.")
        val request = KellvynN8nTaskRequest(
            requestId = UUID.randomUUID().toString(),
            title = title,
            category = category,
            details = details,
            createdAtMillis = System.currentTimeMillis()
        )
        return when (val result = submitter.submit(connection, request)) {
            is KellvynN8nSubmitResult.Accepted -> KellvynToolResult(
                true,
                "Pedido registrado no n8n e mantido pendente de aprovação do proprietário. ID: ${result.requestId}"
            )
            is KellvynN8nSubmitResult.Failed -> KellvynToolResult(false, result.reason)
        }
    }
}
