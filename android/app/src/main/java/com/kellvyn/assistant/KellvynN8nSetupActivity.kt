package com.kellvyn.assistant

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Separate setup screen; the locked MainActivity remains unchanged. */
class KellvynN8nSetupActivity : Activity() {
    private val backgroundColor = Color.rgb(10, 18, 17)
    private val panelColor = Color.rgb(19, 34, 31)
    private val accentColor = Color.rgb(56, 230, 188)
    private val textColor = Color.rgb(232, 244, 241)
    private val mutedColor = Color.rgb(163, 184, 178)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = backgroundColor
        window.navigationBarColor = backgroundColor

        val scroll = ScrollView(this).apply { setBackgroundColor(backgroundColor) }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(28))
        }
        scroll.addView(content, ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        content.addView(label("KELLVYN · AUTOMAÇÃO N8N", 20, accentColor, true))
        content.addView(label(
            "Conecte o KN-004 a um webhook n8n. O n8n será uma ponte de automação; o cérebro e as decisões continuam no KN.",
            14, mutedColor, false
        ).apply { setPadding(0, dp(12), 0, dp(20)) })

        val existing = KellvynN8nConnectionStore.read(this)
        val endpoint = EditText(this).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = "https://seu-n8n/webhook/kellvyn/kn/v1"
            setText(existing?.webhookUrl.orEmpty())
            setTextColor(textColor)
            setHintTextColor(mutedColor)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(panelColor)
        }
        content.addView(label("URL do webhook de produção", 13, textColor, true))
        content.addView(endpoint, fieldLayout())

        val secret = EditText(this).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = if (existing != null) "Token salvo — deixe vazio para manter" else "Token Header Auth (mínimo 16 caracteres)"
            setTextColor(textColor)
            setHintTextColor(mutedColor)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(panelColor)
        }
        content.addView(label("Token secreto", 13, textColor, true).apply {
            setPadding(0, dp(18), 0, dp(4))
        })
        content.addView(secret, fieldLayout())

        val status = label(
            if (existing == null) "Nenhum webhook configurado." else "Webhook salvo: ${existing.webhookUrl}",
            13, mutedColor, false
        ).apply { setPadding(0, dp(18), 0, dp(12)) }
        content.addView(status)

        val save = Button(this).apply {
            text = "Salvar conexão"
            setTextColor(Color.BLACK)
            setBackgroundColor(accentColor)
            setOnClickListener {
                val previousToken = KellvynN8nConnectionStore.read(this@KellvynN8nSetupActivity)?.token
                val suppliedToken = secret.text.toString().trim()
                val token = suppliedToken.ifEmpty { previousToken.orEmpty() }
                val saved = KellvynN8nConnectionStore.configure(
                    this@KellvynN8nSetupActivity,
                    endpoint.text.toString(),
                    token
                )
                if (saved) {
                    secret.setText("")
                    secret.hint = "Token salvo com criptografia no Android Keystore"
                    status.text = "Conexão salva. Agora ative Acesso à Web no app Kellvyn IA."
                    status.setTextColor(accentColor)
                } else {
                    status.text = "Não foi possível salvar. Use HTTPS ou localhost, caminho /webhook/ e token válido."
                    status.setTextColor(Color.rgb(255, 178, 110))
                }
            }
        }
        content.addView(save, buttonLayout())

        val disconnect = Button(this).apply {
            text = "Desconectar n8n"
            isEnabled = existing != null
            setOnClickListener {
                KellvynN8nConnectionStore.disconnect(this@KellvynN8nSetupActivity)
                endpoint.setText("")
                secret.setText("")
                secret.hint = "Token removido"
                status.text = "Conexão e token removidos deste aparelho."
                status.setTextColor(mutedColor)
                isEnabled = false
            }
        }
        content.addView(disconnect, buttonLayout())

        content.addView(label(
            "Segurança: endpoints externos exigem HTTPS. HTTP só é aceito em localhost/127.0.0.1. O aplicativo aceita somente a rota /webhook/ de produção. O pedido enviado ao n8n fica PENDENTE DE APROVAÇÃO; esta tela não executa workflows.",
            12, mutedColor, false
        ).apply { setPadding(0, dp(18), 0, 0) })

        setContentView(scroll)
    }

    private fun label(value: String, size: Int, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(6))
        }

    private fun fieldLayout() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        dp(52)
    )

    private fun buttonLayout() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        dp(52)
    ).apply { topMargin = dp(10) }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()
}
