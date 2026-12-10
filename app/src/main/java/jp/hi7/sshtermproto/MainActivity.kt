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
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.userauth.UserAuthException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class MainActivity : AppCompatActivity() {

    private companion object {
        // Keyboard show/hide and rotation fire several layout passes in quick
        // succession; only the last grid size is worth telling the server.
        const val WINDOW_SIZE_DEBOUNCE_MS = 200L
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
    private var readJob: Job? = null

    private var ssh: SSHClient? = null
    private var session: Session? = null
    private var shell: Session.Shell? = null
    private var shellOut: OutputStream? = null

    // Everything that writes to the SSH channel (keystrokes, replies from the
    // terminal emulator, window-size changes) goes through this one queue and
    // is executed by a single coroutine. Launching a coroutine per keystroke on
    // Dispatchers.IO could reorder bytes across threads.
    private var ioChannel: Channel<() -> Unit>? = null
    private var ioJob: Job? = null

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
        val port = parsePort(editPort.text.toString())
        val user = editUser.text.toString().trim()
        if (host.isEmpty() || user.isEmpty()) {
            appendLog("\n[save preset] host / username is required\n")
            return
        }
        if (port == null) {
            appendLog("\n[save preset] port must be a number 1-65535\n")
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
        if (shell == null) return
        closeConnection()
        appendLog("\n[disconnected]\n")
    }

    /** Queues a write to the SSH channel; ordering is preserved. */
    private fun sendToShell(bytes: ByteArray) {
        val out = shellOut ?: return
        ioChannel?.trySend({
            out.write(bytes)
            out.flush()
        })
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
            val sh = shell ?: return@launch
            val cols = terminalView.cols
            val rows = terminalView.rows
            val wPx = terminalView.width
            val hPx = terminalView.height
            ioChannel?.trySend({
                sh.changeWindowDimensions(cols, rows, wPx, hPx)
            })
        }
    }

    private fun startIoWriter() {
        val ch = Channel<() -> Unit>(Channel.UNLIMITED)
        ioChannel = ch
        ioJob = scope.launch(Dispatchers.IO) {
            try {
                for (op in ch) {
                    op()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { appendLog("\n[send error] ${e.javaClass.simpleName}\n") }
            }
        }
    }

    private fun onConnectClicked() {
        if (shell != null) {
            appendLog("\n[already connected]\n")
            return
        }
        val host = editHost.text.toString().trim()
        val port = parsePort(editPort.text.toString())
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
        // #17: a mistyped port must not silently turn into 22 and send the password elsewhere.
        if (port == null) {
            appendLog("\n[port must be a number 1-65535]\n")
            return
        }
        connect(host, port, user, pass)
    }

    /**
     * The port field: empty means the SSH default 22; anything else must be a plain number in
     * 1..65535, or null is returned and nothing is connected or saved (#17).
     */
    private fun parsePort(text: String): Int? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 22
        if (!trimmed.all { it in '0'..'9' }) return null
        return trimmed.toIntOrNull()?.takeIf { Presets.isValidPort(it) }
    }

    private fun connect(host: String, port: Int, user: String, pass: String) {
        btnConnect.isEnabled = false
        appendLog("\nConnecting to $user@$host:$port ...\n")

        // Size of the character grid right now; used to allocate the PTY so the
        // remote app starts with the real dimensions. (The connect form is still
        // visible at this point, so it is corrected right after via
        // notifyWindowSize() once the form is hidden and the view re-laid out.)
        val ptyCols = terminalView.cols
        val ptyRows = terminalView.rows
        val ptyWidthPx = terminalView.width
        val ptyHeightPx = terminalView.height

        // #3: the server's host key is checked against the one the user accepted before.
        val verifier = TofuHostKeyVerifier(KnownHosts.get(this, host, port))

        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val client = SSHClient()
                    // Held from the start so closeConnection() also drops a
                    // client whose key check or authentication failed.
                    ssh = client
                    client.addHostKeyVerifier(verifier)
                    client.connect(host, port)
                    client.authPassword(user, pass)

                    val sess = client.startSession()
                    // xterm-256color so TUIs (Claude Code, Codex, vim, htop ...)
                    // enable colour and cursor-addressing features.
                    sess.allocatePTY("xterm-256color", ptyCols, ptyRows, ptyWidthPx, ptyHeightPx, emptyMap())
                    session = sess

                    val sh = sess.startShell()
                    shell = sh
                    shellOut = sh.outputStream
                }
                // Remember host/port/user (never the password) only once the
                // connection actually succeeded — a failed attempt shouldn't
                // overwrite a good "last connection".
                Presets.saveLastConnection(this@MainActivity, host, port, user)
                // Drop leftovers of a previous session (alt screen, hidden
                // cursor, odd SGR state) before the new shell starts drawing.
                // The previous session's scrollback goes too.
                terminalView.reset(clearScrollback = true)
                appendLog("[connected]\n")
                startIoWriter()
                startReadingOutput()

                // Give the terminal the whole screen while a session is active.
                connectBar.visibility = android.view.View.GONE
                extraKeys.visibility = android.view.View.VISIBLE
                notifyWindowSize()
                terminalView.requestFocus()
                terminalView.post { terminalView.showKeyboard() }
            } catch (e: CancellationException) {
                // Activity destroyed mid-connect. The blocking IO block may
                // still have stored a live client, so release it, then let the
                // cancellation propagate (no UI logging).
                closeConnection()
                throw e
            } catch (e: Exception) {
                closeConnection()
                when (val refusal = verifier.refusal) {
                    is HostKeyRefusal.Unknown -> confirmNewHostKey(host, port, user, pass, refusal)
                    is HostKeyRefusal.Changed -> warnChangedHostKey(host, port, refusal)
                    null -> appendLog("\n[connect failed] ${describeConnectError(e)}\n")
                }
            } finally {
                btnConnect.isEnabled = true
            }
        }
    }

    /** First connection to host:port (#3): show the fingerprint and connect again only on OK. */
    private fun confirmNewHostKey(host: String, port: Int, user: String, pass: String, refusal: HostKeyRefusal.Unknown) {
        appendLog("\n[host key not yet trusted]\n")
        AlertDialog.Builder(this)
            .setTitle("初めて接続するサーバーです")
            .setMessage(
                "$host:$port のホスト鍵\n\n${refusal.presented.type}\n${refusal.presented.fingerprint}\n\n" +
                    "サーバー側で `ssh-keygen -lf` の表示と一致することを確認してから接続してください。"
            )
            .setPositiveButton("信頼して接続") { _, _ ->
                KnownHosts.put(this, host, port, refusal.presented)
                connect(host, port, user, pass)
            }
            .setNegativeButton("キャンセル") { _, _ -> appendLog("[connection cancelled]\n") }
            .setCancelable(false)
            .show()
    }

    /**
     * The server shows another key than the trusted one (#3). The connection stays blocked; the
     * user can only forget the stored key on purpose and confirm the new one on the next connect.
     */
    private fun warnChangedHostKey(host: String, port: Int, refusal: HostKeyRefusal.Changed) {
        appendLog("\n[HOST KEY CHANGED - connection blocked]\n")
        AlertDialog.Builder(this)
            .setTitle("ホスト鍵が変わっています")
            .setMessage(
                "$host:$port の鍵が、以前に信頼したものと違います。通信を盗み見られている（中間者攻撃）可能性があるため、接続を止めました。\n\n" +
                    "以前: ${refusal.known.type}\n${refusal.known.fingerprint}\n\n" +
                    "今回: ${refusal.presented.type}\n${refusal.presented.fingerprint}\n\n" +
                    "サーバーの鍵を作り直したと確実に分かっている場合だけ、保存済みの鍵を削除してください。"
            )
            .setPositiveButton("接続しない", null)
            .setNegativeButton("保存済みの鍵を削除") { _, _ ->
                KnownHosts.remove(this, host, port)
                appendLog("[stored host key removed; the next connect asks again]\n")
            }
            .show()
    }

    /**
     * A message for the terminal that says what went wrong without echoing exception text, which
     * can carry host names, user names and key details (#8).
     */
    private fun describeConnectError(e: Exception): String = when (e) {
        is UserAuthException -> "authentication failed"
        is UnknownHostException -> "host not found"
        is SocketTimeoutException -> "timed out"
        is ConnectException, is NoRouteToHostException -> "could not reach the server"
        else -> "connection error (${e.javaClass.simpleName})"
    }

    private fun startReadingOutput() {
        readJob = scope.launch(Dispatchers.IO) {
            try {
                val sh = shell ?: return@launch
                // InputStreamReader keeps partial UTF-8 sequences across reads.
                val reader = InputStreamReader(sh.inputStream, Charsets.UTF_8)
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    val chunk = String(buf, 0, n)
                    // Raw remote output goes straight into the emulator (no
                    // CRLF conversion: the PTY already sends \r\n).
                    withContext(Dispatchers.Main) { terminalView.feed(chunk) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { appendLog("\n[read error] ${e.javaClass.simpleName}\n") }
            }
            withContext(Dispatchers.Main) {
                appendLog("\n[connection closed]\n")
                closeConnection()
            }
        }
    }

    private fun closeConnection() {
        readJob?.cancel()
        readJob = null
        resizeJob?.cancel()
        resizeJob = null
        ioChannel?.close()
        ioChannel = null
        ioJob?.cancel()
        ioJob = null

        // Hand the live objects to a background closer and clear the fields
        // right away. Closing writes to the socket, which throws
        // NetworkOnMainThreadException on the main thread. A scope of its own
        // is used so the close still runs after `scope` is cancelled in
        // onDestroy, and a reconnect can't be confused with the old objects.
        val oldShell = shell
        val oldSession = session
        val oldSsh = ssh
        shell = null
        shellOut = null
        session = null
        ssh = null
        if (oldShell != null || oldSession != null || oldSsh != null) {
            CoroutineScope(Dispatchers.IO).launch {
                try { oldShell?.close() } catch (_: Exception) {}
                try { oldSession?.close() } catch (_: Exception) {}
                try { oldSsh?.disconnect() } catch (_: Exception) {}
            }
        }

        // Bring the connect form back so the user can reconnect.
        connectBar.visibility = android.view.View.VISIBLE
        extraKeys.visibility = android.view.View.GONE
    }

    override fun onDestroy() {
        // Cancel first so no coroutine touches the views while we tear down.
        scope.cancel()
        closeConnection()
        super.onDestroy()
    }
}
