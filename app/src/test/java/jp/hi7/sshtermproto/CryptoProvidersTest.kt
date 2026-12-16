package jp.hi7.sshtermproto

import android.content.Context
import jp.hi7.sshtermproto.testing.TestSshServer
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.transport.TransportException
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyPairGeneratorSpi
import java.security.Security

/**
 * The provider setup of #1 (real BouncyCastle last, sshj names no provider)
 * and that SSH connections with the app's TOFU verifier still work under it,
 * for every host key type and the key exchanges the app relies on.
 *
 * Android-only parts (AndroidKeyStore, the platform's provider list) are
 * covered by the instrumented test on an emulator, not here.
 */
@RunWith(RobolectricTestRunner::class)
class CryptoProvidersTest {

    private lateinit var ctx: Context

    @Before fun setUp() {
        // SshTermApp.onCreate has already called CryptoProviders.install().
        ctx = RuntimeEnvironment.getApplication()
    }

    @Test fun bouncyCastleIsLastAndSshjNamesNoProvider() {
        val names = Security.getProviders().map { it.name }
        assertEquals(BouncyCastleProvider.PROVIDER_NAME, names.last())
        assertEquals(1, names.count { it == BouncyCastleProvider.PROVIDER_NAME })
        assertNull(SecurityUtils.getSecurityProvider())
    }

    @Test fun installIsIdempotent() {
        CryptoProviders.install()
        CryptoProviders.install()
        val names = Security.getProviders().map { it.name }
        assertEquals(1, names.count { it == BouncyCastleProvider.PROVIDER_NAME })
        assertEquals(BouncyCastleProvider.PROVIDER_NAME, names.last())
        assertNull(SecurityUtils.getSecurityProvider())
    }

    /** Even if sshj registered and named BC first, install() undoes it. */
    @Test fun installRecoversAfterSshjNamedBc() {
        try {
            SecurityUtils.setRegisterBouncyCastle(true)
            SecurityUtils.setSecurityProvider(null)
            assertEquals(BouncyCastleProvider.PROVIDER_NAME, SecurityUtils.getSecurityProvider())
        } finally {
            CryptoProviders.install()
        }
        assertNull(SecurityUtils.getSecurityProvider())
        assertEquals(BouncyCastleProvider.PROVIDER_NAME, Security.getProviders().last().name)
    }

    private fun ecdsa(): KeyPair = TestSshServer.generateHostKey()

    private fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").run {
        initialize(2048)
        generateKeyPair()
    }

    /** sshj's i2p EdDSA is only on the runtime classpath, so it is created by name. */
    private fun ed25519(): KeyPair =
        (Class.forName("net.i2p.crypto.eddsa.KeyPairGenerator")
            .getDeclaredConstructor().newInstance() as KeyPairGeneratorSpi)
            .generateKeyPair()

    /** A client limited to one key exchange, verifying with the app's TOFU verifier. */
    private fun client(kex: String, verifier: TofuHostKeyVerifier): SSHClient {
        val config = DefaultConfig()
        config.keyExchangeFactories = config.keyExchangeFactories.filter { it.name == kex }
        assertEquals("sshj offers $kex", 1, config.keyExchangeFactories.size)
        return SSHClient(config).apply {
            connectTimeout = 10_000
            transport.timeoutMs = 10_000
            addHostKeyVerifier(verifier)
        }
    }

    /**
     * Full TOFU round against [server]: unknown key refused, then accepted
     * once saved and the password login works, then a different stored key
     * is refused as changed.
     */
    private fun tofuRound(server: TestSshServer, kex: String, expectedType: String) {
        val first = TofuHostKeyVerifier(ctx)
        client(kex, first).use { c ->
            try {
                c.connect(server.host, server.port)
                throw AssertionError("unknown host key must be refused ($kex, $expectedType)")
            } catch (e: TransportException) {
                assertNotNull("connection failed for another reason: $e", first.rejection)
            }
        }
        val unknown = first.rejection as TofuHostKeyVerifier.Rejection.Unknown
        assertEquals(expectedType, unknown.presented.type)
        KnownHosts.save(ctx, server.host, server.port, unknown.presented)

        val second = TofuHostKeyVerifier(ctx)
        client(kex, second).use { c ->
            c.connect(server.host, server.port)
            c.authPassword(server.user, server.password)
            assertTrue(c.isAuthenticated)
        }
        assertNull(second.rejection)

        KnownHosts.save(ctx, server.host, server.port, KnownHosts.HostKey.of(ecdsa().public))
        val third = TofuHostKeyVerifier(ctx)
        client(kex, third).use { c ->
            try {
                c.connect(server.host, server.port)
                throw AssertionError("changed host key must be refused ($kex, $expectedType)")
            } catch (e: TransportException) {
                assertNotNull("connection failed for another reason: $e", third.rejection)
            }
        }
        assertTrue(third.rejection is TofuHostKeyVerifier.Rejection.Changed)
        KnownHosts.remove(ctx, server.host, server.port)
    }

    private val kexes = listOf(
        "curve25519-sha256",
        "curve25519-sha256@libssh.org",
        "ecdh-sha2-nistp256",
        "ecdh-sha2-nistp384",
        "ecdh-sha2-nistp521",
        // Finite-field DH: on Android only BouncyCastle provides "DH".
        "diffie-hellman-group14-sha256",
        "diffie-hellman-group-exchange-sha256",
    )

    private fun allKexes(hostKey: KeyPair, expectedType: String) {
        TestSshServer.start(hostKey = hostKey).use { server ->
            for (kex in kexes) tofuRound(server, kex, expectedType)
        }
    }

    @Test fun ecdsaHostKey() = allKexes(ecdsa(), "ecdsa-sha2-nistp256")

    @Test fun rsaHostKey() = allKexes(rsa(), "ssh-rsa")

    @Test fun ed25519HostKey() = allKexes(ed25519(), "ssh-ed25519")
}
