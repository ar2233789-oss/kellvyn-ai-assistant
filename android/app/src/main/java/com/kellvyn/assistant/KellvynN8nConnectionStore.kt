package com.kellvyn.assistant

import android.content.Context
import java.net.URI
import java.util.Locale

internal data class KellvynN8nConnection(
    val webhookUrl: String,
    val token: String
)

/**
 * Stores only the webhook URL in preferences. The secret is delegated to BotTokenStore,
 * which encrypts it with an AES-GCM key held by Android Keystore.
 */
internal object KellvynN8nConnectionStore {
    private const val PREFS = "kellvyn_n8n_connection"
    private const val KEY_WEBHOOK_URL = "webhook_url"
    private const val KEY_ENABLED = "enabled"

    @JvmStatic
    fun configure(context: Context, rawWebhookUrl: String, rawToken: String): Boolean {
        val url = KellvynN8nEndpointPolicy.normalize(rawWebhookUrl) ?: return false
        val token = rawToken.trim()
        if (token.length !in 16..512 || token.any { it.isWhitespace() || it.isISOControl() }) {
            return false
        }
        val app = context.applicationContext
        if (!BotTokenStore.save(app, "n8n", token)) return false
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_WEBHOOK_URL, url)
            .putBoolean(KEY_ENABLED, true)
            .apply()
        return true
    }

    @JvmStatic
    fun read(context: Context): KellvynN8nConnection? {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ENABLED, false)) return null
        val url = prefs.getString(KEY_WEBHOOK_URL, null) ?: return null
        val normalized = KellvynN8nEndpointPolicy.normalize(url) ?: return null
        val token = BotTokenStore.read(app, "n8n")?.takeIf { it.length in 16..512 } ?: return null
        return KellvynN8nConnection(normalized, token)
    }

    @JvmStatic
    fun hasConnection(context: Context): Boolean = read(context) != null

    @JvmStatic
    fun configuredEndpoint(context: Context): String? =
        read(context)?.webhookUrl

    @JvmStatic
    fun disconnect(context: Context) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_WEBHOOK_URL)
            .putBoolean(KEY_ENABLED, false)
            .apply()
        BotTokenStore.clear(app, "n8n")
    }
}

internal object KellvynN8nEndpointPolicy {
    /**
     * Production webhook endpoints must use HTTPS. Plain HTTP is accepted only for loopback,
     * which supports a private n8n instance running on this same Android device.
     */
    fun normalize(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.length > 512 || value.any { it.isWhitespace() || it.isISOControl() }) {
            return null
        }
        return try {
            val uri = URI(value)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            val loopback = host == "localhost" || host == "127.0.0.1"
            if (scheme != "https" && !(scheme == "http" && loopback)) return null
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
            if (uri.port != -1 && uri.port !in 1..65535) return null
            val path = uri.rawPath ?: return null
            val encodedTraversal = Regex("%(?:2e|2f|5c)", RegexOption.IGNORE_CASE).containsMatchIn(path)
            if (!path.startsWith("/webhook/") || path.contains("\\") || encodedTraversal ||
                path.split('/').any { it == "." || it == ".." }
            ) {
                return null
            }
            uri.normalize().toASCIIString().trimEnd('/')
        } catch (_: Exception) {
            null
        }
    }
}
