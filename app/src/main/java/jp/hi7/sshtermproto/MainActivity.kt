package jp.hi7.sshtermproto

import android.os.Bundle
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.keepalive.KeepAliveRunner
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    private companion object {
        // Keyboard show/hide and rotation fire several layout passes in quick
        // succession; only the last grid size is worth telling the server.
        const val WINDOW_SIZE_DEBOUNCE_MS = 200L

        // Bounds the TCP connect only; key exchange and auth have sshj's own
        // transport timeout (30 s by default).
        const val CONNECT_TIMEOUT_MS = 15_000
        const val KEEPALIVE_INTERVAL_S = 30
        // Unanswered keepalives before the connection is dropped: about 2 min.
        const val KEEPALIVE_MAX_MISSED = 4
        const val WRITE_QUEUE_CAPACITY = 1024
        const val PASTE_PREVIEW_LINES = 5
        const val PASTE_PREVIEW_CHARS = 80
    }

    private lateinit var editHost: EditText
    private lateinit var editPort: EditText
    private lateinit var editUser: EditText
    private lateinit var editPassword: EditText
    private lateinit var terminalView: TerminalView
    private lateinit var connectBar: android.view.View
    private lateinit var extraKeys: android.view.View
    private lateinit var extraKeysRow: LinearLayout
    private lateinit var btnCtrl: Button
    private lateinit var btnConnect: Button
    private lateinit var spinnerPresets: Spinner
    private lateinit var btnSavePreset: Button
    private lateinit var btnDeletePreset: Button
    private lateinit var lockOverlay: android.view.View
    private lateinit var lockStatus: TextView
    private lateinit var btnRetryUnlock: Button

    // "" represents "no preset selected" (just the free-typed / last-connection fields)
    private var presetNames: MutableList<String> = mutableListOf()

    // Device-credential auth is required every time this activity becomes
    // visible, not just on cold start — otherwise Home/Recents would bypass
    // it entirely. Not persisted: a fresh process always starts locked.
    private var unlocked = false

    private val scope = CoroutineScope(Dispatchers.Main)

    // The live connection, or null. Only ever read or replaced on the main
    // thread (#12). Everything that writes to the SSH channel (keystrokes,
    // replies from the terminal emulator, window-size changes) goes through
    // its one queue and is executed by a single coroutine. Launching a
    // coroutine per keystroke on Dispatchers.IO could reorder bytes across
    // threads.
    private var conn: Conn? = null

    // The connect attempt in progress, or null. Main thread only.
    private var attempt: Attempt? = null

    private var resizeJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep connection targets and command output out of Recents
        // thumbnails and screen recordings while the lock is relevant.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_main)

        editHost = findViewById(R.id.editHost)
        editPort = findViewById(R.id.editPort)
        editUser = findViewById(R.id.editUser)
        editPassword = findViewById(R.id.editPassword)
        terminalView = findViewById(R.id.terminalView)
        connectBar = findViewById(R.id.connectBar)
        extraKeys = findViewById(R.id.extraKeys)
        extraKeysRow = findViewById(R.id.extraKeysRow)
        btnConnect = findViewById(R.id.btnConnect)
        spinnerPresets = findViewById(R.id.spinnerPresets)
        btnSavePreset = findViewById(R.id.btnSavePreset)
        btnDeletePreset = findViewById(R.id.btnDeletePreset)
        lockOverlay = findViewById(R.id.lockOverlay)
        lockStatus = findViewById(R.id.lockStatus)
        btnRetryUnlock = findViewById(R.id.btnRetryUnlock)

        btnConnect.setOnClickListener { onConnectClicked() }
        btnSavePreset.setOnClickListener { onSavePresetClicked() }
        btnDeletePreset.setOnClickListener { onDeletePresetClicked() }
        btnRetryUnlock.setOnClickListener { requestUnlock() }

        // Terminal wiring. Input is forwarded byte-for-byte the moment it is
        // typed (the old "EditText + Send button" is gone; see TerminalView for
        // the design note). Dropped while locked so a hardware keyboard can't
        // type into a live session behind the lock overlay.
        terminalView.onInput = { bytes -> if (unlocked) sendToShell(bytes) }
        terminalView.onResize = { _, _, _, _ -> notifyWindowSize() }
        // Replies the emulator owes the host (cursor position, device attributes).
        terminalView.emulator.responder = { reply -> sendToShell(reply.toByteArray(Charsets.UTF_8)) }
        terminalView.confirmMultilinePaste = { text, send -> confirmPaste(text, send) }
        buildExtraKeys()

        refreshPresetSpinner(selectName = Presets.getLastPresetName(this))
        spinnerPresets.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                val name = presetNames.getOrNull(position) ?: return
                if (name.isEmpty()) {
                    Presets.clearLastPresetName(this@MainActivity)
                    return
                }
                val preset = Presets.loadAll(this@MainActivity).firstOrNull { it.name == name } ?: return
                applyPresetToFields(preset)
                Presets.setLastPresetName(this@MainActivity, name)
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        // Nothing saved as a named preset yet? At least restore the last
        // successful connection's host/port/user so the fields aren't blank.
        if (Presets.getLastPresetName(this) == null) {
            Presets.loadLastConnection(this)?.let { applyPresetToFields(it) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!unlocked) {
            requestUnlock()
        }
    }

    override fun onPause() {
        super.onPause()
        // Require fresh auth next time this activity is shown again,
        // including a plain Home/Recents round-trip.
        unlocked = false
        lockOverlay.visibility = android.view.View.VISIBLE
    }

    private fun requestUnlock() {
        lockOverlay.visibility = android.view.View.VISIBLE
        btnRetryUnlock.visibility = android.view.View.GONE

        val biometricManager = BiometricManager.from(this)
        val allowed = BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL

        when (biometricManager.canAuthenticate(allowed)) {
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED,
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> {
                // Genuinely nothing to gate on this device: no lock screen,
                // no biometric hardware, ever. Proceed but say why.
                lockStatus.text = "端末に画面ロックが設定されていないため認証をスキップしました"
                unlockApp()
                return
            }
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> {
                // Transient — do NOT fail-open. Let the user retry.
                lockStatus.text = "認証デバイスが一時的に利用できません"
                btnRetryUnlock.visibility = android.view.View.VISIBLE
                return
            }
            BiometricManager.BIOMETRIC_SUCCESS -> { /* fall through to prompt */ }
            else -> {
                lockStatus.text = "認証を利用できません"
                btnRetryUnlock.visibility = android.view.View.VISIBLE
                return
            }
        }

        lockStatus.text = "端末のロック解除で認証してください"

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                unlockApp()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                // User cancel / back also lands here. Stay locked; offer retry.
                lockStatus.text = "認証失敗: $errString"
                btnRetryUnlock.visibility = android.view.View.VISIBLE
            }

            override fun onAuthenticationFailed() {
                lockStatus.text = "認証できませんでした。再試行してください"
            }
        })

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("SshTermProto")
            .setSubtitle("端末のロック解除で開きます")
            .setAllowedAuthenticators(allowed)
            .build()

        prompt.authenticate(promptInfo)
    }

    private fun unlockApp() {
        unlocked = true
        lockOverlay.visibility = android.view.View.GONE
    }

    private fun applyPresetToFields(preset: Preset) {
        editHost.setText(preset.host)
        editPort.setText(preset.port.toString())
        editUser.setText(preset.user)
    }

    private fun refreshPresetSpinner(selectName: String? = null) {
        val names = mutableListOf("")
        names.addAll(Presets.loadAll(this).map { it.name })
        presetNames = names
        val labels = names.map { if (it.isEmpty()) "(プリセット未選択)" else it }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerPresets.adapter = adapter
        val idx = if (selectName != null) names.indexOf(selectName).let { if (it < 0) 0 else it } else 0
        spinnerPresets.setSelection(idx, false)
    }

    private fun onSavePresetClicked() {
        val host = editHost.text.toString().trim()
        val port = parsePort()
        val user = editUser.text.toString().trim()
        if (host.isEmpty() || user.isEmpty()) {
            appendLog("\n[save preset] host / username is required\n")
            return
        }
        if (port == null) {
            appendLog("\n[save preset] port must be 1-65535\n")
            return
        }

        val input = EditText(this)
        val currentName = presetNames.getOrNull(spinnerPresets.selectedItemPosition)?.takeIf { it.isNotEmpty() }
        input.setText(currentName ?: "$user@$host")

        val existingNames = Presets.loadAll(this).map { it.name }.toSet()

        AlertDialog.Builder(this)
            .setTitle("プリセット名")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    appendLog("\n[save preset] name is required\n")
                    return@setPositiveButton
                }
                if (name in existingNames) {
                    AlertDialog.Builder(this)
                        .setTitle("上書き確認")
                        .setMessage("プリセット「$name」は既に存在します。上書きしますか?")
                        .setPositiveButton("上書き") { _, _ -> doSavePreset(name, host, port, user) }
                        .setNegativeButton("キャンセル", null)
                        .show()
                } else {
                    doSavePreset(name, host, port, user)
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun doSavePreset(name: String, host: String, port: Int, user: String) {
        Presets.upsert(this, Preset(name, host, port, user))
        Presets.setLastPresetName(this, name)
        refreshPresetSpinner(selectName = name)
        appendLog("\n[preset saved] $name\n")
    }

    private fun onDeletePresetClicked() {
        val name = presetNames.getOrNull(spinnerPresets.selectedItemPosition)?.takeIf { it.isNotEmpty() }
        if (name == null) {
            appendLog("\n[delete preset] no preset selected\n")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("削除確認")
            .setMessage("プリセット「$name」を削除しますか?")
            .setPositiveButton("削除") { _, _ ->
                Presets.delete(this, name)
                refreshPresetSpinner()
                appendLog("\n[preset deleted] $name\n")
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    /** Prints a local status message into the terminal grid. */
    private fun appendLog(text: String) {
        // The emulator treats a bare LF as "down one row" (no carriage return),
        // so convert to CRLF like a tty would.
        terminalView.feed(text.replace("\n", "\r\n"))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * Builds the key row for keys a phone keyboard doesn't have. Buttons are
     * non-focusable so tapping them never steals focus (and the soft keyboard)
     * from the terminal view.
     */
    private fun buildExtraKeys() {
        fun add(label: String, onClick: () -> Unit): Button {
            val b = Button(this)
            b.text = label
            b.textSize = 12f
            b.isAllCaps = false
            b.minWidth = 0
            b.minimumWidth = 0
            b.minHeight = 0
            b.minimumHeight = 0
            b.setPadding(dp(10), 0, dp(10), 0)
            b.isFocusable = false
            b.setOnClickListener { onClick() }
            extraKeysRow.addView(
                b,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
            )
            return b
        }

        add("Esc") { terminalView.sendText("\u001b") }
        add("Tab") { terminalView.sendText("\t") }
        btnCtrl = add("Ctrl") { terminalView.ctrlArmed = !terminalView.ctrlArmed }
        terminalView.onCtrlStateChanged = { armed -> btnCtrl.text = if (armed) "Ctrl*" else "Ctrl" }
        add("^C") { terminalView.sendText("\u0003") }
        add("↑") { terminalView.sendKey(KeyEvent.KEYCODE_DPAD_UP) }
        add("↓") { terminalView.sendKey(KeyEvent.KEYCODE_DPAD_DOWN) }
        add("←") { terminalView.sendKey(KeyEvent.KEYCODE_DPAD_LEFT) }
        add("→") { terminalView.sendKey(KeyEvent.KEYCODE_DPAD_RIGHT) }
        add("Home") { terminalView.sendKey(KeyEvent.KEYCODE_MOVE_HOME) }
        add("End") { terminalView.sendKey(KeyEvent.KEYCODE_MOVE_END) }
        add("PgUp") { terminalView.sendKey(KeyEvent.KEYCODE_PAGE_UP) }
        add("PgDn") { terminalView.sendKey(KeyEvent.KEYCODE_PAGE_DOWN) }
        add("|") { terminalView.sendText("|") }
        add("~") { terminalView.sendText("~") }
        add("/") { terminalView.sendText("/") }
        add("-") { terminalView.sendText("-") }
        add("Alt+Enter") { terminalView.sendText("\u001b\r") } // newline in many TUIs
        add("Paste") { terminalView.paste() }
        add("KB") { terminalView.requestFocus(); terminalView.showKeyboard() }
        add("Disconnect") { disconnect() }
    }

    private fun disconnect() {
        if (conn == null) return
        closeConnection()
        appendLog("\n[disconnected]\n")
    }

    /** Queues a write to the SSH channel; ordering is preserved. */
    private fun sendToShell(bytes: ByteArray) {
        val c = conn ?: return
        val result = c.writes.trySend(IoOp.Write(bytes))
        // Bounded queue (#15): a stalled connection must not swallow input
        // into unbounded memory. Drop it and say so instead.
        if (result.isFailure && !result.isClosed) {
            appendLog("\n[send queue full: input dropped]\n")
        }
    }

    /**
     * Tells the server the PTY is now cols x rows (sshj
     * Session.Shell.changeWindowDimensions, i.e. an SSH "window-change"
     * request). Called on every grid-size change: rotation, soft keyboard
     * show/hide, connect form hiding. Debounced: the size is read when the
     * timer fires, so a burst of changes sends only the final one.
     */
    private fun notifyWindowSize() {
        resizeJob?.cancel()
        resizeJob = scope.launch {
            delay(WINDOW_SIZE_DEBOUNCE_MS)
            val c = conn ?: return@launch
            c.writes.trySend(
                IoOp.Resize(terminalView.cols, terminalView.rows, terminalView.width, terminalView.height)
            )
        }
    }

    /**
     * Single writer per connection. Writes queued back to back are merged
     * into one write + flush (#15), and any write error ends the connection
     * instead of leaving a session that silently stopped sending.
     */
    private fun startIoWriter(c: Conn) {
        c.writerJob = scope.launch(Dispatchers.IO) {
            val pending = ByteArrayOutputStream()
            fun flushPending() {
                if (pending.size() == 0) return
                c.out.write(pending.toByteArray())
                c.out.flush()
                pending.reset()
            }
            try {
                for (first in c.writes) {
                    var op: IoOp? = first
                    while (op != null) {
                        when (op) {
                            is IoOp.Write -> pending.write(op.bytes, 0, op.bytes.size)
                            is IoOp.Resize -> {
                                flushPending()
                                c.shell.changeWindowDimensions(op.cols, op.rows, op.widthPx, op.heightPx)
                            }
                        }
                        op = c.writes.tryReceive().getOrNull()
                    }
                    flushPending()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (conn === c) {
                        appendLog("\n[send error: ${describeError(e)}]\n")
                        closeConnection()
                    }
                }
            }
        }
    }

    /** Multi-line paste without bracketed paste would run each line (#14). */
    private fun confirmPaste(text: String, send: () -> Unit) {
        val lines = text.trimEnd('\n').split('\n')
        val preview = lines.take(PASTE_PREVIEW_LINES).joinToString("\n") { it.take(PASTE_PREVIEW_CHARS) } +
            if (lines.size > PASTE_PREVIEW_LINES) "\n…" else ""
        AlertDialog.Builder(this)
            .setTitle("複数行の貼り付け")
            .setMessage(
                "${lines.size}行を貼り付けます。改行ごとにEnterとして送られるため、" +
                    "各行がそのままコマンドとして実行される場合があります。\n\n$preview"
            )
            .setPositiveButton("貼り付ける") { _, _ -> send() }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun setConnecting(connecting: Boolean) {
        btnConnect.text = if (connecting) "Cancel" else "Connect"
    }

    private fun onConnectClicked() {
        if (attempt != null) {
            cancelConnect()
            return
        }
        if (conn != null) {
            appendLog("\n[already connected]\n")
            return
        }
        val host = editHost.text.toString().trim()
        val port = parsePort()
        val user = editUser.text.toString().trim()
        val pass = editPassword.text.toString()
        // Clear the field as soon as the password has been read into a local
        // (#5): it must not linger in the view — where instance-state saving
        // or a later screen capture could pick it up — after any attempt,
        // whether validation, connection or auth then succeeds or fails.
        editPassword.text.clear()

        if (host.isEmpty() || user.isEmpty()) {
            appendLog("\n[host / username is required]\n")
            return
        }
        if (port == null) {
            appendLog("\n[port must be a number from 1 to 65535]\n")
            return
        }

        val a = Attempt()
        attempt = a
        setConnecting(true)
        appendLog("\nConnecting to $user@$host:$port ...\n")

        // Size of the character grid right now; used to allocate the PTY so the
        // remote app starts with the real dimensions. (The connect form is still
        // visible at this point, so it is corrected right after via
        // notifyWindowSize() once the form is hidden and the view re-laid out.)
        val pty = IoOp.Resize(terminalView.cols, terminalView.rows, terminalView.width, terminalView.height)

        a.job = scope.launch {
            try {
                val opened = connectTrusted(a, host, port, user, pass, pty) ?: return@launch
                if (attempt !== a) {
                    // Cancelled while the blocking connect was finishing.
                    closeQuietly(opened.client)
                    return@launch
                }
                a.client = null // adopted by the connection below

                val c = Conn(opened.client, opened.session, opened.shell)
                conn = c
                // Remember host/port/user (never the password) only once the
                // connection actually succeeded — a failed attempt shouldn't
                // overwrite a good "last connection".
                Presets.saveLastConnection(this@MainActivity, host, port, user)
                // Drop leftovers of a previous session (alt screen, hidden
                // cursor, odd SGR state) before the new shell starts drawing.
                // The previous session's scrollback goes too.
                terminalView.reset(clearScrollback = true)
                appendLog("[connected]\n")
                startIoWriter(c)
                startReadingOutput(c)

                // Give the terminal the whole screen while a session is active.
                connectBar.visibility = android.view.View.GONE
                extraKeys.visibility = android.view.View.VISIBLE
                notifyWindowSize()
                terminalView.requestFocus()
                terminalView.post { terminalView.showKeyboard() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt === a) appendLog("\n[connect failed: ${describeError(e)}]\n")
            } finally {
                // Whatever did not get adopted by a Conn is released here,
                // including a client created after the activity was destroyed.
                a.client?.let { closeQuietly(it) }
                a.client = null
                if (attempt === a) {
                    attempt = null
                    setConnecting(false)
                }
            }
        }
    }

    /**
     * Connects with host key checking (#3). An unknown host key is shown to
     * the user; once trusted it is stored and the connection is opened again.
     * A changed key blocks the connection. Returns null when the user declined
     * or the key was refused (already reported).
     */
    private suspend fun connectTrusted(
        a: Attempt,
        host: String,
        port: Int,
        user: String,
        pass: String,
        pty: IoOp.Resize,
    ): Opened? {
        for (round in 0..1) {
            val verifier = TofuHostKeyVerifier(applicationContext)
            try {
                return withContext(Dispatchers.IO) { openSession(a, verifier, host, port, user, pass, pty) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                when (val r = verifier.rejection) {
                    null -> throw e
                    is TofuHostKeyVerifier.Rejection.Unknown -> {
                        if (round > 0 || attempt !== a || !confirmNewHostKey(r)) {
                            if (attempt === a) appendLog("\n[connect cancelled: host key not trusted]\n")
                            return null
                        }
                        KnownHosts.save(applicationContext, r.host, r.port, r.presented)
                    }
                    is TofuHostKeyVerifier.Rejection.Changed -> {
                        if (attempt === a) showHostKeyChanged(r)
                        return null
                    }
                }
            }
        }
        return null
    }

    /**
     * Blocking connect + auth + shell. Runs on Dispatchers.IO. The client is
     * published on [a] before anything blocks so [cancelConnect] can close the
     * socket and make the blocking calls return (#16).
     */
    private fun openSession(
        a: Attempt,
        verifier: TofuHostKeyVerifier,
        host: String,
        port: Int,
        user: String,
        pass: String,
        pty: IoOp.Resize,
    ): Opened {
        val config = DefaultConfig()
        // keepalive@openssh.com requests; the connection is dropped after a few
        // unanswered ones instead of hanging silently behind a NAT (#16).
        config.keepAliveProvider = KeepAliveProvider.KEEP_ALIVE
        val client = SSHClient(config)
        client.connectTimeout = CONNECT_TIMEOUT_MS
        client.connection.keepAlive.keepAliveInterval = KEEPALIVE_INTERVAL_S
        (client.connection.keepAlive as? KeepAliveRunner)?.maxAliveCount = KEEPALIVE_MAX_MISSED
        client.addHostKeyVerifier(verifier)
        a.client = client
        if (a.cancelled) {
            closeQuietly(client)
            throw CancellationException("connect cancelled")
        }
        try {
            client.connect(host, port)
            // Cancelled while the host key was being checked: don't send the
            // password at all.
            if (a.cancelled) throw CancellationException("connect cancelled")
            client.authPassword(user, pass)
            val sess = client.startSession()
            // xterm-256color so TUIs (Claude Code, Codex, vim, htop ...)
            // enable colour and cursor-addressing features.
            sess.allocatePTY("xterm-256color", pty.cols, pty.rows, pty.widthPx, pty.heightPx, emptyMap())
            val sh = sess.startShell()
            return Opened(client, sess, sh)
        } catch (e: Exception) {
            closeQuietly(client)
            throw e
        }
    }

    private fun cancelConnect() {
        val a = attempt ?: return
        attempt = null
        a.cancelled = true
        a.client?.let { closeQuietly(it) }
        a.job?.cancel()
        setConnecting(false)
        appendLog("\n[connect cancelled]\n")
    }

    /** Asks the user to trust a host key seen for the first time. */
    private suspend fun confirmNewHostKey(r: TofuHostKeyVerifier.Rejection.Unknown): Boolean =
        suspendCancellableCoroutine { cont ->
            val dialog = AlertDialog.Builder(this)
                .setTitle("ホスト鍵の確認")
                .setMessage(
                    "${r.host}:${r.port} に初めて接続します。\n\n" +
                        "鍵の種類: ${r.presented.type}\n" +
                        "フィンガープリント:\n${r.presented.fingerprint}\n\n" +
                        "サーバー側で確認した値と一致する場合だけ信頼してください。"
                )
                .setPositiveButton("信頼して接続") { _, _ -> if (cont.isActive) cont.resume(true) }
                .setNegativeButton("キャンセル") { _, _ -> if (cont.isActive) cont.resume(false) }
                .setOnCancelListener { if (cont.isActive) cont.resume(false) }
                .show()
            cont.invokeOnCancellation { dialog.dismiss() }
        }

    /** The stored key no longer matches: block and warn (#3). */
    private fun showHostKeyChanged(r: TofuHostKeyVerifier.Rejection.Changed) {
        appendLog("\n[WARNING: host key for ${r.host}:${r.port} has changed — connection refused]\n")
        AlertDialog.Builder(this)
            .setTitle("警告: ホスト鍵が変わっています")
            .setMessage(
                "${r.host}:${r.port} が提示した鍵は、以前に信頼した鍵と一致しません。" +
                    "通信を盗聴・改ざんされている（中間者攻撃）おそれがあるため、接続を中止しました。\n\n" +
                    "保存済み: ${r.known.type}\n${r.known.fingerprint}\n\n" +
                    "今回: ${r.presented.type}\n${r.presented.fingerprint}\n\n" +
                    "サーバーの鍵を作り直したことが確かな場合だけ、保存済みの鍵を削除してください。" +
                    "次の接続で新しい鍵を確認できます。"
            )
            .setPositiveButton("閉じる", null)
            .setNegativeButton("保存済みの鍵を削除") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("保存済みの鍵を削除")
                    .setMessage("${r.host}:${r.port} の保存済みホスト鍵を削除しますか?")
                    .setPositiveButton("削除") { _, _ ->
                        KnownHosts.remove(applicationContext, r.host, r.port)
                        appendLog("\n[stored host key removed for ${r.host}:${r.port}]\n")
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
            .show()
    }

    private fun startReadingOutput(c: Conn) {
        c.readJob = scope.launch(Dispatchers.IO) {
            var error: Exception? = null
            try {
                // InputStreamReader keeps partial UTF-8 sequences across reads.
                val reader = InputStreamReader(c.shell.inputStream, Charsets.UTF_8)
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    val chunk = String(buf, 0, n)
                    // Raw remote output goes straight into the emulator (no
                    // CRLF conversion: the PTY already sends \r\n).
                    withContext(Dispatchers.Main) { if (conn === c) terminalView.feed(chunk) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e
            }
            val err = error
            withContext(Dispatchers.Main) {
                // Only the connection that is still current may touch the UI
                // (#12): after a reconnect, the old reader returning late must
                // not close the new session.
                if (conn === c) {
                    if (err != null) appendLog("\n[read error: ${describeError(err)}]\n")
                    appendLog("\n[connection closed]\n")
                    closeConnection()
                }
            }
        }
    }

    private fun closeConnection() {
        resizeJob?.cancel()
        resizeJob = null

        // Detach the connection first so nothing queues onto it any more,
        // then close it in the background: closing writes to the socket,
        // which throws NetworkOnMainThreadException on the main thread.
        val c = conn
        conn = null
        if (c != null) {
            c.readJob?.cancel()
            c.writes.close()
            c.writerJob?.cancel()
            closeQuietly(c.client, c.session, c.shell)
        }

        // Bring the connect form back so the user can reconnect.
        connectBar.visibility = android.view.View.VISIBLE
        extraKeys.visibility = android.view.View.GONE
    }

    /**
     * Closes on a scope of its own, so it still runs after `scope` is
     * cancelled in onDestroy.
     */
    private fun closeQuietly(client: SSHClient, session: Session? = null, shell: Session.Shell? = null) {
        CoroutineScope(Dispatchers.IO).launch {
            try { shell?.close() } catch (_: Exception) {}
            try { session?.close() } catch (_: Exception) {}
            try { client.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * A short, generic reason for the terminal (#8). Exception messages can
     * carry host names, user names or server banners, so they are not shown.
     */
    private fun describeError(e: Throwable): String = when (e) {
        is UserAuthException -> "authentication failed"
        is UnknownHostException -> "host not found"
        is SocketTimeoutException -> "timed out"
        is ConnectException, is NoRouteToHostException -> "could not reach the server"
        is TransportException -> "SSH transport error"
        is IOException -> "I/O error"
        else -> "error"
    } + " (" + e.javaClass.simpleName + ")"

    /**
     * Port field (#17): empty means the SSH default 22; anything else must be
     * plain digits in 1..65535, or null is returned and nothing is connected
     * or saved.
     */
    private fun parsePort(): Int? {
        val text = editPort.text.toString().trim()
        if (text.isEmpty()) return 22
        if (!text.all { it in '0'..'9' }) return null
        return text.toIntOrNull()?.takeIf { Presets.isValidPort(it) }
    }

    override fun onDestroy() {
        // Cancel first so no coroutine touches the views while we tear down.
        attempt?.let { a ->
            a.cancelled = true
            a.client?.let { closeQuietly(it) }
        }
        attempt = null
        scope.cancel()
        closeConnection()
        super.onDestroy()
    }

    /** Something to do on a connection's single writer (#15). */
    private sealed class IoOp {
        class Write(val bytes: ByteArray) : IoOp()
        class Resize(val cols: Int, val rows: Int, val widthPx: Int, val heightPx: Int) : IoOp()
    }

    /** Result of a successful connect + auth + shell. */
    private class Opened(val client: SSHClient, val session: Session, val shell: Session.Shell)

    /**
     * One connect attempt. Only the main thread replaces [MainActivity.attempt];
     * [client] and [cancelled] are also touched by the IO thread doing the
     * blocking connect.
     */
    private class Attempt {
        var job: Job? = null
        @Volatile var client: SSHClient? = null
        @Volatile var cancelled = false
    }

    /**
     * One live SSH connection and everything that belongs to it (#12). Readers
     * and writers compare against the activity's current Conn before touching the
     * UI, so a late callback from an old connection can't affect a new one.
     */
    private class Conn(val client: SSHClient, val session: Session, val shell: Session.Shell) {
        val out: OutputStream = shell.outputStream
        val writes = Channel<IoOp>(WRITE_QUEUE_CAPACITY)
        var writerJob: Job? = null
        var readJob: Job? = null
    }
}
