package jp.hi7.sshtermproto.testing

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.apache.sshd.common.channel.Channel
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.Signal
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.shell.ShellFactory
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A small SSH server (Apache MINA SSHD) that runs inside a JVM test, so
 * connection code can be exercised without a real host.
 *
 * - Listens on 127.0.0.1 on a free port ([port]).
 * - Password auth only, for [user] / [password].
 * - The shell echoes back every byte it receives (no line discipline), and
 *   keeps a copy in [received].
 * - Every PTY size the client asks for (at shell start and on each window
 *   change) is queued in [ptySizes].
 *
 * Pass the same [hostKey] to two servers to simulate "same host", or a new
 * one from [generateHostKey] to simulate a changed host key.
 */
class TestSshServer private constructor(
    private val server: SshServer,
    val user: String,
    val password: String,
    val hostKey: KeyPair,
) : Closeable {

    val host: String get() = "127.0.0.1"
    val port: Int get() = server.port

    /** PTY size as (columns, rows). */
    data class PtySize(val columns: Int, val rows: Int)

    val ptySizes = LinkedBlockingQueue<PtySize>()

    private val receivedBuf = ByteArrayOutputStream()

    /** Every byte the shell has received so far, across all sessions. */
    val received: ByteArray get() = synchronized(receivedBuf) { receivedBuf.toByteArray() }

    /** Waits for the next PTY size report, or fails after [timeoutMs]. */
    fun nextPtySize(timeoutMs: Long = 5_000): PtySize =
        ptySizes.poll(timeoutMs, TimeUnit.MILLISECONDS)
            ?: throw AssertionError("no PTY size reported within ${timeoutMs}ms")

    /** Drops every open session from the server side (simulates the host hanging up). */
    fun disconnectAll() {
        server.activeSessions.forEach { it.close(true) }
    }

    /**
     * An sshj client connected to this server, with a verifier that accepts
     * only this server's [hostKey]. Not yet authenticated.
     */
    fun newClient(): SSHClient = SSHClient().apply {
        // Fail fast instead of hanging the test run if the server is stuck.
        connectTimeout = CLIENT_TIMEOUT_MS
        transport.timeoutMs = CLIENT_TIMEOUT_MS
        addHostKeyVerifier(acceptOnly(hostKey.public))
        connect(host, port)
    }

    override fun close() {
        server.stop(true)
    }

    private inner class EchoShell : Command, Runnable {
        private lateinit var input: InputStream
        private lateinit var output: OutputStream
        private var exit: ExitCallback? = null
        private var thread: Thread? = null

        override fun setInputStream(`in`: InputStream) { input = `in` }
        override fun setOutputStream(out: OutputStream) { output = out }
        override fun setErrorStream(err: OutputStream) {}
        override fun setExitCallback(callback: ExitCallback) { exit = callback }

        override fun start(channel: ChannelSession, env: Environment) {
            reportSize(env)
            env.addSignalListener({ _: Channel, _: Signal -> reportSize(env) }, Signal.WINCH)
            thread = Thread(this, "test-ssh-echo").apply { isDaemon = true; start() }
        }

        override fun destroy(channel: ChannelSession) {
            thread?.interrupt()
        }

        override fun run() {
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    synchronized(receivedBuf) { receivedBuf.write(buf, 0, n) }
                    output.write(buf, 0, n)
                    output.flush()
                }
                exit?.onExit(0)
            } catch (_: IOException) {
                // Channel closed under us; nothing to report.
            }
        }

        private fun reportSize(env: Environment) {
            val cols = env.env[Environment.ENV_COLUMNS]?.toIntOrNull() ?: return
            val rows = env.env[Environment.ENV_LINES]?.toIntOrNull() ?: return
            ptySizes.add(PtySize(cols, rows))
        }
    }

    companion object {
        private const val CLIENT_TIMEOUT_MS = 10_000

        /** A fresh ECDSA P-256 host key. */
        fun generateHostKey(): KeyPair =
            KeyPairGenerator.getInstance("EC").run {
                initialize(ECGenParameterSpec("secp256r1"))
                generateKeyPair()
            }

        fun start(
            user: String = "tester",
            password: String = "secret",
            hostKey: KeyPair = generateHostKey(),
        ): TestSshServer {
            val sshd = SshServer.setUpDefaultServer().apply {
                host = "127.0.0.1"
                port = 0
                keyPairProvider = KeyPairProvider.wrap(hostKey)
                passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == user && p == password }
            }
            val server = TestSshServer(sshd, user, password, hostKey)
            sshd.shellFactory = ShellFactory { server.EchoShell() }
            sshd.start()
            return server
        }

        /** Host key verifier that accepts exactly [expected] and nothing else. */
        fun acceptOnly(expected: PublicKey): HostKeyVerifier = object : HostKeyVerifier {
            override fun verify(hostname: String, port: Int, key: PublicKey): Boolean =
                key.encoded.contentEquals(expected.encoded)

            override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
        }
    }
}

/**
 * Reads from [input] until the bytes read so far, decoded as UTF-8, contain
 * [expected]. Fails after [timeoutMs]. Returns everything read.
 */
fun readUntil(input: InputStream, expected: String, timeoutMs: Long = 5_000): String {
    val out = ByteArrayOutputStream()
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    val buf = ByteArray(4096)
    while (true) {
        val text = out.toString(Charsets.UTF_8.name())
        if (text.contains(expected)) return text
        if (System.nanoTime() > deadline) {
            throw AssertionError("did not read \"$expected\" within ${timeoutMs}ms; got \"$text\"")
        }
        if (input.available() > 0) {
            val n = input.read(buf)
            if (n < 0) throw AssertionError("stream ended before \"$expected\"; got \"$text\"")
            out.write(buf, 0, n)
        } else {
            Thread.sleep(10)
        }
    }
}
