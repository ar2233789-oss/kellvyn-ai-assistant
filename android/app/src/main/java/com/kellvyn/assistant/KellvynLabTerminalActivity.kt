package com.kellvyn.assistant

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.io.File
import java.io.FileDescriptor

/**
 * Real interactive PTY terminal for the KN laboratory.
 *
 * The shell is Android's own /system/bin/sh and runs with this application's UID.
 * It is not root, does not bypass Android's sandbox, and is deliberately not exposed
 * as a brain tool. Commands can modify private KN files, so first use requires consent.
 */
class KellvynLabTerminalActivity : Activity() {

    private lateinit var terminalView: TerminalView
    private lateinit var statusText: TextView
    private lateinit var sessionText: TextView
    private val sessions = mutableListOf<TerminalSession>()
    private var activeSessionIndex = -1
    private var fontSizeDp = DEFAULT_FONT_SIZE_DP
    private var controlPressed = false
    private var altPressed = false
    private var terminalStarted = false
    private var nextSessionNumber = 1

    private val terminalSessionClient = object : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            if (::terminalView.isInitialized && sessions.getOrNull(activeSessionIndex) === changedSession) {
                terminalView.onScreenUpdated()
            }
        }

        override fun onTitleChanged(changedSession: TerminalSession) {
            runOnUiThread {
                if (sessions.getOrNull(activeSessionIndex) === changedSession) updateSessionLabel()
            }
        }

        override fun onSessionFinished(finishedSession: TerminalSession) {
            runOnUiThread {
                if (sessions.getOrNull(activeSessionIndex) === finishedSession) {
                    updateSessionLabel()
                    terminalView.onScreenUpdated()
                }
                val index = sessions.indexOf(finishedSession)
                if (index >= 0) {
                    Toast.makeText(
                        this@KellvynLabTerminalActivity,
                        "Sessão " + (index + 1) + " encerrada. Código: " + finishedSession.exitStatus,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("KN Terminal", text))
            runOnUiThread {
                Toast.makeText(this@KellvynLabTerminalActivity, "Texto copiado.", Toast.LENGTH_SHORT).show()
            }
        }

        override fun onPasteTextFromClipboard(session: TerminalSession) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip ?: return
            if (clip.itemCount == 0) return
            val text = clip.getItemAt(0).coerceToText(this@KellvynLabTerminalActivity).toString()
            session.emulator?.paste(text)
        }

        override fun onBell(session: TerminalSession) = Unit

        override fun onColorsChanged(changedSession: TerminalSession) {
            if (::terminalView.isInitialized && sessions.getOrNull(activeSessionIndex) === changedSession) {
                runOnUiThread { terminalView.invalidate() }
            }
        }

        override fun onTerminalCursorStateChange(state: Boolean) {
            if (::terminalView.isInitialized) {
                runOnUiThread {
                    if (sessions.getOrNull(activeSessionIndex)?.isRunning == true) {
                        terminalView.setTerminalCursorBlinkerState(state, true)
                    }
                }
            }
        }

        override fun getTerminalCursorStyle(): Int? = null

        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
            Log.w(tag, message, e)
        }
        override fun logStackTrace(tag: String, e: Exception) { Log.w(tag, e) }
    }

    private val terminalViewClient = object : TerminalViewClient {
        override fun onScale(scale: Float): Float {
            if (scale > 1.06f && fontSizeDp < MAX_FONT_SIZE_DP) {
                fontSizeDp += 1
                terminalView.setTextSize(fontSizeDp)
            } else if (scale < 0.94f && fontSizeDp > MIN_FONT_SIZE_DP) {
                fontSizeDp -= 1
                terminalView.setTextSize(fontSizeDp)
            }
            return 1.0f
        }

        override fun onSingleTapUp(e: MotionEvent) {
            terminalView.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
        }

        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) = Unit
        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
        override fun onLongPress(event: MotionEvent): Boolean = false
        override fun readControlKey(): Boolean = controlPressed
        override fun readAltKey(): Boolean = altPressed
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false
        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false

        override fun onEmulatorSet() {
            terminalView.setTerminalCursorBlinkerState(true, true)
        }

        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
            Log.w(tag, message, e)
        }
        override fun logStackTrace(tag: String, e: Exception) { Log.w(tag, e) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        window.statusBarColor = Color.rgb(7, 15, 14)
        window.navigationBarColor = Color.rgb(7, 15, 14)
        buildTerminalScreen()

        val preferences = getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (preferences.getBoolean(KEY_SHELL_WARNING_ACCEPTED, false)) {
            startFirstSession()
        } else {
            showShellWarning()
        }
    }

    private fun buildTerminalScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND)
            setPadding(dp(8), dp(8), dp(8), dp(6))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val heading = TextView(this).apply {
            text = "KN LAB  /  TERMINAL"
            textSize = 15f
            setTextColor(EMERALD)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
        }
        header.addView(heading, LinearLayout.LayoutParams(0, dp(42), 1f))
        header.addView(makeButton("SESSÕES") { showSessions() })
        header.addView(makeButton("+") { createSession() })
        header.addView(makeButton("REINICIAR") { restartActiveSession() })
        root.addView(header, LinearLayout.LayoutParams(-1, dp(44)))

        sessionText = TextView(this).apply {
            text = "Preparando ambiente local…"
            textSize = 11f
            setTextColor(MUTED)
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        root.addView(sessionText, LinearLayout.LayoutParams(-1, -2))

        val keyStrip = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
        }
        val keys = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        keyStrip.addView(keys)
        addKey(keys, "ESC") { sendText("\u001b") }
        addKey(keys, "TAB") { sendText("\t") }
        addKey(keys, "CTRL", true) {
            controlPressed = !controlPressed
            refreshModifierButtons()
        }
        addKey(keys, "ALT", true) {
            altPressed = !altPressed
            refreshModifierButtons()
        }
        addKey(keys, "↑") { sendText("\u001b[A") }
        addKey(keys, "↓") { sendText("\u001b[B") }
        addKey(keys, "←") { sendText("\u001b[D") }
        addKey(keys, "→") { sendText("\u001b[C") }
        addKey(keys, "LIMPAR") { sendText("\u000c") }
        root.addView(keyStrip, LinearLayout.LayoutParams(-1, dp(42)))

        terminalView = TerminalView(this, null).apply {
            setTerminalViewClient(terminalViewClient)
            setTextSize(fontSizeDp)
            setTypeface(Typeface.MONOSPACE)
            setBackgroundColor(BACKGROUND)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        root.addView(terminalView, LinearLayout.LayoutParams(-1, 0, 1f))

        statusText = TextView(this).apply {
            text = "SHELL DO ANDROID · SEM ROOT · EXECUÇÃO SOB O UID DO APP"
            textSize = 10f
            setTextColor(MUTED)
            setPadding(dp(4), dp(7), dp(4), dp(2))
        }
        root.addView(statusText, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
    }

    private fun showShellWarning() {
        AlertDialog.Builder(this)
            .setTitle("Terminal real do laboratório")
            .setMessage(
                "Este terminal executa /system/bin/sh de verdade, sob o mesmo usuário e as permissões do aplicativo Kellvyn. " +
                    "Ele não tem root nem acesso privilegiado ao Android, mas pode ler, alterar ou apagar arquivos privados do próprio KN. " +
                    "Não execute comandos destrutivos sem entender o efeito. Nesta primeira etapa, a shell usa as ferramentas do sistema Android; " +
                    "Python, Git e Gradle ainda não estão instalados aqui."
            )
            .setNegativeButton("CANCELAR") { _, _ -> finish() }
            .setPositiveButton("ENTENDI · ABRIR") { _, _ ->
                getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_SHELL_WARNING_ACCEPTED, true).apply()
                startFirstSession()
            }
            .setCancelable(false)
            .show()
    }

    private fun startFirstSession() {
        if (terminalStarted || isFinishing) return
        terminalStarted = true
        createSession()
    }

    private fun verifyPtyCompatibility(): Boolean {
        return try {
            val descriptor = try {
                FileDescriptor::class.java.getDeclaredField("descriptor")
            } catch (_: NoSuchFieldException) {
                FileDescriptor::class.java.getDeclaredField("fd")
            }
            descriptor.isAccessible = true
            true
        } catch (error: Exception) {
            Log.e(TAG, "Terminal PTY library cannot access FileDescriptor on this Android build.", error)
            false
        }
    }

    private fun createSession() {
        if (!::terminalView.isInitialized || isFinishing) return
        if (sessions.size >= MAX_SESSIONS) {
            Toast.makeText(this, "Limite de " + MAX_SESSIONS + " sessões nesta abertura do terminal.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!verifyPtyCompatibility()) {
            statusText.text = "PTY INDISPONÍVEL · Android bloqueou a API interna usada pela biblioteca"
            Toast.makeText(this, "Este Android bloqueou a inicialização segura do PTY.", Toast.LENGTH_LONG).show()
            return
        }

        val shellHome = File(filesDir, "kn_lab_terminal/home")
        val temporaryDirectory = File(shellHome, "tmp")
        if (!temporaryDirectory.exists() && !temporaryDirectory.mkdirs()) {
            statusText.text = "ERRO · não foi possível preparar a pasta privada do terminal"
            return
        }

        val sessionNumber = nextSessionNumber++
        val environment = arrayOf(
            "HOME=" + shellHome.absolutePath,
            "PWD=" + shellHome.absolutePath,
            "TMPDIR=" + temporaryDirectory.absolutePath,
            "PATH=/system/bin:/system/xbin",
            "TERM=xterm-256color",
            "COLORTERM=truecolor",
            "PS1=kn-lab$ "
        )

        val session = try {
            TerminalSession(
                ANDROID_SHELL,
                shellHome.absolutePath,
                arrayOf("sh", "-i"),
                environment,
                TRANSCRIPT_ROWS,
                terminalSessionClient
            ).apply {
                mSessionName = "KN Lab " + sessionNumber
            }
        } catch (error: Exception) {
            statusText.text = "FALHA AO INICIAR PTY · " + (error.message ?: error.javaClass.simpleName)
            Log.e(TAG, "Could not create terminal session", error)
            return
        } catch (error: LinkageError) {
            statusText.text = "FALHA NA BIBLIOTECA NATIVA · " + error.javaClass.simpleName
            Log.e(TAG, "Native terminal library failed to load", error)
            return
        }

        sessions.add(session)
        activeSessionIndex = sessions.lastIndex
        terminalView.attachSession(session)
        terminalView.requestFocus()
        updateSessionLabel()
    }

    private fun switchToSession(index: Int) {
        if (index !in sessions.indices) return
        activeSessionIndex = index
        terminalView.attachSession(sessions[index])
        terminalView.requestFocus()
        updateSessionLabel()
    }

    private fun showSessions() {
        if (sessions.isEmpty()) return
        val labels = sessions.mapIndexed { index, session ->
            (if (index == activeSessionIndex) "● " else "○ ") +
                (session.mSessionName ?: ("Sessão " + (index + 1))) +
                when {
                    session.pid == 0 -> " · preparando"
                    session.isRunning -> " · ativa"
                    else -> " · encerrada"
                }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Sessões do laboratório")
            .setItems(labels) { _, which -> switchToSession(which) }
            .setNegativeButton("FECHAR", null)
            .show()
    }

    private fun restartActiveSession() {
        val current = sessions.getOrNull(activeSessionIndex)
        if (current != null) {
            terminateSession(current)
            sessions.removeAt(activeSessionIndex)
            activeSessionIndex = -1
        }
        createSession()
    }

    private fun updateSessionLabel() {
        val session = sessions.getOrNull(activeSessionIndex)
        val title = session?.title?.takeIf { it.isNotBlank() }
        val processState = when {
            session == null -> "sem sessão"
            session.pid == 0 -> "preparando PTY"
            session.isRunning -> "PID " + session.pid
            else -> "encerrada"
        }
        sessionText.text = (session?.mSessionName ?: "Nenhuma sessão") +
            "  ·  " + (title ?: "Android /system/bin/sh") +
            "  ·  " + processState
        statusText.text = when {
            session == null -> "NENHUMA SESSÃO ATIVA"
            session.pid == 0 -> "PREPARANDO A SESSÃO PTY"
            session.isRunning -> "SHELL DO ANDROID · SEM ROOT · UID DO APLICATIVO"
            else -> "SESSÃO ENCERRADA · USE REINICIAR PARA ABRIR OUTRA"
        }
    }

    private fun sendText(value: String) {
        val session = sessions.getOrNull(activeSessionIndex) ?: return
        if (!session.isRunning) {
            Toast.makeText(this, "A sessão atual já foi encerrada.", Toast.LENGTH_SHORT).show()
            return
        }
        val bytes = value.toByteArray(Charsets.UTF_8)
        session.write(bytes, 0, bytes.size)
    }



    private fun makeButton(label: String, action: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 9f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FOREGROUND)
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            background = rounded(PANEL, 8, BORDER)
            setOnClickListener { action() }
        }
    }

    private fun addKey(parent: LinearLayout, label: String, modifier: Boolean = false, action: () -> Unit) {
        val key = makeButton(label, action)
        key.tag = if (modifier) "modifier:" + label else null
        val params = LinearLayout.LayoutParams(-2, dp(34))
        params.marginEnd = dp(5)
        parent.addView(key, params)
    }

    private fun refreshModifierButtons() {
        val strip = (terminalView.parent as? LinearLayout)?.getChildAt(2) as? HorizontalScrollView ?: return
        val row = strip.getChildAt(0) as? LinearLayout ?: return
        for (index in 0 until row.childCount) {
            val view = row.getChildAt(index) as? TextView ?: continue
            when (view.tag as? String) {
                "modifier:CTRL" -> view.setTextColor(if (controlPressed) EMERALD else FOREGROUND)
                "modifier:ALT" -> view.setTextColor(if (altPressed) EMERALD else FOREGROUND)
            }
        }
    }

    private fun rounded(fill: Int, radiusDp: Int, stroke: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), stroke)
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    @Deprecated("Deprecated in Android API 33; retained for devices using the back button.")
    override fun onBackPressed() {
        AlertDialog.Builder(this)
            .setTitle("Encerrar terminal?")
            .setMessage("As sessões abertas serão encerradas.")
            .setNegativeButton("CONTINUAR NO TERMINAL", null)
            .setPositiveButton("ENCERRAR") { _, _ -> finish() }
            .show()
    }

    private fun terminateSession(session: TerminalSession) {
        // TerminalSession starts with pid=0 and creates the child only after the view has a size.
        // kill(0, SIGKILL) targets the caller's process group, so never signal a non-positive PID.
        if (session.pid > 0 && session.isRunning) {
            session.finishIfRunning()
        }
    }

    override fun onDestroy() {
        sessions.forEach(::terminateSession)
        sessions.clear()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "KellvynLabTerminal"
        const val PREFERENCES = "kn_lab_terminal"
        const val KEY_SHELL_WARNING_ACCEPTED = "shell_warning_accepted"
        const val ANDROID_SHELL = "/system/bin/sh"
        const val TRANSCRIPT_ROWS = 4_000
        const val MAX_SESSIONS = 4
        const val DEFAULT_FONT_SIZE_DP = 14
        const val MIN_FONT_SIZE_DP = 9
        const val MAX_FONT_SIZE_DP = 24
        val BACKGROUND = Color.rgb(7, 15, 14)
        val PANEL = Color.rgb(20, 31, 29)
        val BORDER = Color.rgb(38, 93, 78)
        val EMERALD = Color.rgb(69, 224, 177)
        val FOREGROUND = Color.rgb(224, 238, 233)
        val MUTED = Color.rgb(139, 158, 151)
    }
}
