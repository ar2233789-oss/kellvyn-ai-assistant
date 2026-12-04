package com.kellvyn.assistant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

internal data class KellvynN8nTaskRequest(
    val requestId: String,
    val title: String,
    val category: String,
    val details: String,
    val createdAtMillis: Long
)

internal sealed class KellvynN8nSubmitResult {
    data class Accepted(val requestId: String) : KellvynN8nSubmitResult()
    data class Failed(val reason: String) : KellvynN8nSubmitResult()
}

internal fun interface KellvynN8nTaskSubmitter {
    suspend fun submit(
        connection: KellvynN8nConnection,
        request: KellvynN8nTaskRequest
    ): KellvynN8nSubmitResult
}

/**
 * Sends one bounded task request to the owner's n8n production webhook.
 *
 * The expected workflow response is:
 * {"protocol":"KELLVYN_N8N/1","accepted":true,"request_id":"same-id","state":"PENDING_APPROVAL"}
 *
 * This client does not accept workflow URLs, scripts, node names or credentials from model input.
 */
internal class KellvynN8nWebhookClient : KellvynN8nTaskSubmitter {
    override suspend fun submit(
        connection: KellvynN8nConnection,
        request: KellvynN8nTaskRequest
    ): KellvynN8nSubmitResult = withContext(Dispatchers.IO) {
        val safeUrl = KellvynN8nEndpointPolicy.normalize(connection.webhookUrl)
            ?: return@withContext KellvynN8nSubmitResult.Failed("O endpoint n8n salvo não passou na validação.")
        val payload = JSONObject()
            .put("protocol", PROTOCOL)
            .put("request_id", request.requestId)
            .put("source", "KN-004")
            .put("state", "PENDING_APPROVAL")
            .put("created_at_ms", request.createdAtMillis)
            .put("title", request.title)
            .put("category", request.category)
            .put("details", request.details)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        if (payload.size > MAX_REQUEST_BYTES) {
            return@withContext KellvynN8nSubmitResult.Failed("O pedido excedeu o limite de tamanho.")
        }

        var http: HttpURLConnection? = null
        try {
            http = URL(safeUrl).openConnection() as? HttpURLConnection
                ?: return@withContext KellvynN8nSubmitResult.Failed("O endpoint não aceita HTTP.")
            http.instanceFollowRedirects = false
            http.requestMethod = "POST"
            http.connectTimeout = CONNECT_TIMEOUT_MS
            http.readTimeout = READ_TIMEOUT_MS
            http.doOutput = true
            http.useCaches = false
            http.setRequestProperty("Accept", "application/json")
            http.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            http.setRequestProperty("Authorization", "Bearer ${connection.token}")
            http.setRequestProperty("Idempotency-Key", request.requestId)
            http.setRequestProperty("Connection", "close")
            http.setFixedLengthStreamingMode(payload.size)
            http.outputStream.use { output -> output.write(payload) }

            val status = http.responseCode
            if (status !in 200..299) {
                return@withContext KellvynN8nSubmitResult.Failed(
                    "O n8n recusou a solicitação (HTTP $status)."
                )
            }
            val responseBytes = http.inputStream.use { readBounded(it, MAX_RESPONSE_BYTES) }
            val response = JSONObject(String(responseBytes, StandardCharsets.UTF_8))
            val acceptedId = response.optString("request_id", "")
            if (response.optString("protocol") != PROTOCOL ||
                !response.optBoolean("accepted", false) ||
                acceptedId != request.requestId ||
                response.optString("state") != "PENDING_APPROVAL"
            ) {
                return@withContext KellvynN8nSubmitResult.Failed(
                    "A resposta do n8n não confirmou o protocolo de aprovação pendente."
                )
            }
            KellvynN8nSubmitResult.Accepted(acceptedId)
        } catch (_: Exception) {
            KellvynN8nSubmitResult.Failed(
                "Não foi possível concluir a conexão com o n8n. Verifique o serviço e o webhook."
            )
        } finally {
            http?.disconnect()
        }
    }

    private fun readBounded(input: java.io.InputStream, maximumBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= maximumBytes) { "Resposta n8n acima do limite." }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    companion object {
        const val PROTOCOL = "KELLVYN_N8N/1"
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val MAX_REQUEST_BYTES = 8 * 1024
        private const val MAX_RESPONSE_BYTES = 16 * 1024
    }
}
