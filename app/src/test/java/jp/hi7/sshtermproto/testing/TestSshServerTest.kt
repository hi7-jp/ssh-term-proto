package jp.hi7.sshtermproto.testing

import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Checks the test SSH server itself, and that sshj (the app's client) and
 * MINA SSHD (test only) work together in one JVM, BouncyCastle included.
 */
class TestSshServerTest {

    private lateinit var server: TestSshServer

    @Before fun setUp() { server = TestSshServer.start() }
    @After fun tearDown() { server.close() }

    @Test fun passwordLoginEchoesAndReportsPtySizes() {
        server.newClient().use { client ->
            client.authPassword(server.user, server.password)
            client.startSession().use { session ->
                session.allocatePTY("xterm-256color", 80, 24, 0, 0, emptyMap())
                val shell = session.startShell()
                assertEquals(TestSshServer.PtySize(80, 24), server.nextPtySize())

                shell.outputStream.apply { write("héllo 日本語\r".toByteArray()); flush() }
                readUntil(shell.inputStream, "héllo 日本語\r")
                assertEquals("héllo 日本語\r", String(server.received, Charsets.UTF_8))

                shell.changeWindowDimensions(100, 30, 0, 0)
                assertEquals(TestSshServer.PtySize(100, 30), server.nextPtySize())
            }
        }
    }

    @Test(expected = UserAuthException::class)
    fun wrongPasswordIsRejected() {
        server.newClient().use { it.authPassword(server.user, "wrong") }
    }

    @Test fun differentHostKeyIsRejectedByVerifier() {
        val other = TestSshServer.generateHostKey()
        val client = net.schmizz.sshj.SSHClient().apply {
            addHostKeyVerifier(TestSshServer.acceptOnly(other.public))
        }
        try {
            client.connect(server.host, server.port)
            throw AssertionError("connect should fail when the host key does not match")
        } catch (_: TransportException) {
            // expected
        } finally {
            client.close()
        }
    }

    @Test fun sameHostKeyCanBeReusedAcrossServers() {
        TestSshServer.start(hostKey = server.hostKey).use { second ->
            second.newClient().use { assertTrue(it.isConnected) }
        }
    }

    @Test fun serverSideDisconnectClosesClient() {
        val client = server.newClient()
        client.authPassword(server.user, server.password)
        server.disconnectAll()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (client.isConnected && System.nanoTime() < deadline) Thread.sleep(10)
        assertFalse(client.isConnected)
        client.close()
    }
}
