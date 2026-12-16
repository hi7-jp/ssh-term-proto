package jp.hi7.sshtermproto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.signature.SignatureECDSA
import net.schmizz.sshj.transport.TransportException
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Security
import java.security.spec.ECGenParameterSpec

/**
 * #1 on a real Android runtime, under the setup SshTermApp installs.
 *
 * The OpenSSH tests need a server and run only when one is given:
 *   adb shell am instrument -w -e host 192.168.0.9 [-e port 22] [-e pauseMs 2000] \
 *     jp.hi7.sshtermproto.test/androidx.test.runner.AndroidJUnitRunner
 * They stop after key exchange and host key verification, before any
 * login, so nothing on the server has to change.
 *
 * OpenSSH 9.8+ penalises a source for every connection that ends without
 * trying to log in (PerSourcePenalties, "noauth", about 1 s each) and
 * refuses it once the penalties pile up. So every connection here waits
 * [pauseMs] first; do not lower it below ~1500 against a real OpenSSH.
 */
@RunWith(AndroidJUnit4::class)
class CryptoProvidersDeviceTest {

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()

    @Test fun bouncyCastleIsLastAndSshjNamesNoProvider() {
        val names = Security.getProviders().map { it.name }
        Log.i(TAG, "providers=$names sdk=${android.os.Build.VERSION.SDK_INT}")
        assertEquals(BouncyCastleProvider.PROVIDER_NAME, names.last())
        assertEquals(1, names.count { it == BouncyCastleProvider.PROVIDER_NAME })
        assertNull(SecurityUtils.getSecurityProvider())
    }

    /** The point of #1: sshj can sign with a key that lives in Android Keystore. */
    @Test fun sshjSignsWithKeystoreEcKey() {
        val alias = "crypto-providers-test"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            kpg.initialize(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
            )
            val kp = kpg.generateKeyPair()
            val data = "crypto-providers".toByteArray()

            val signer = SignatureECDSA.Factory256().create()
            signer.initSign(kp.private)
            signer.update(data)
            // What sshj puts on the wire: algorithm name + (r, s) blob.
            val wire = Buffer.PlainBuffer()
                .putString("ecdsa-sha2-nistp256")
                .putBytes(signer.encode(signer.sign()))
                .compactData

            val verifier = SignatureECDSA.Factory256().create()
            verifier.initVerify(kp.public)
            verifier.update(data)
            assertTrue(verifier.verify(wire))
        } finally {
            ks.deleteEntry(alias)
        }
    }

    /**
     * Finite-field DH the way sshj's DH key exchanges get it (through
     * SecurityUtils, no provider named): two parties must agree. On Android
     * only BouncyCastle provides "DH", so this breaks if BC goes missing.
     */
    @Test fun dhKeyAgreementOnDevice() {
        val a = SecurityUtils.getKeyPairGenerator("DH").apply { initialize(2048) }.generateKeyPair()
        val params = (a.public as javax.crypto.interfaces.DHPublicKey).params
        val b = SecurityUtils.getKeyPairGenerator("DH").apply { initialize(params) }.generateKeyPair()
        val ka = SecurityUtils.getKeyAgreement("DH").apply { init(a.private); doPhase(b.public, true) }
        val kb = SecurityUtils.getKeyAgreement("DH").apply { init(b.private); doPhase(a.public, true) }
        Log.i(TAG, "DH provider=${ka.provider.name}")
        assertTrue(ka.generateSecret().contentEquals(kb.generateSecret()))
    }

    private fun host(): String {
        val h = args.getString("host")
        assumeTrue("no -e host given: OpenSSH test skipped", !h.isNullOrEmpty())
        return h!!
    }

    private fun port(): Int = args.getString("port")?.toInt() ?: 22

    private fun pause() = Thread.sleep(args.getString("pauseMs")?.toLong() ?: 2000L)

    /** A client like the app's, optionally limited to one key exchange and one host key algorithm. */
    private fun client(kex: String?, hostKeyAlg: String?, verifier: TofuHostKeyVerifier): SSHClient {
        val config = DefaultConfig()
        if (kex != null) {
            config.keyExchangeFactories = config.keyExchangeFactories.filter { it.name == kex }
            assertEquals("sshj offers $kex", 1, config.keyExchangeFactories.size)
        }
        if (hostKeyAlg != null) {
            config.keyAlgorithms = config.keyAlgorithms.filter { it.name == hostKeyAlg }
            assertEquals("sshj offers $hostKeyAlg", 1, config.keyAlgorithms.size)
        }
        return SSHClient(config).apply {
            connectTimeout = 10_000
            transport.timeoutMs = 10_000
            addHostKeyVerifier(verifier)
        }
    }

    /** One connection; returns the verifier so the caller can look at its rejection. */
    private fun connect(kex: String?, hostKeyAlg: String?, expectAccepted: Boolean): TofuHostKeyVerifier {
        pause()
        val v = TofuHostKeyVerifier(ctx)
        client(kex, hostKeyAlg, v).use { c ->
            try {
                c.connect(host(), port())
                assertTrue("refused host key was accepted ($kex / $hostKeyAlg)", expectAccepted)
                assertTrue(c.isConnected)
                assertNull(v.rejection)
            } catch (e: TransportException) {
                if (expectAccepted) throw e
                assertTrue("connection failed for another reason: $e", v.rejection != null)
            }
        }
        return v
    }

    /**
     * TOFU on one host key algorithm (unknown → refused, saved → accepted,
     * other key saved → refused as changed), then every key exchange with
     * the saved key.
     */
    private fun hostKeyAlgorithm(hostKeyAlg: String, expectedType: String) {
        val h = host()
        val p = port()
        KnownHosts.remove(ctx, h, p)
        try {
            val unknown = connect(kexes.first(), hostKeyAlg, expectAccepted = false)
                .rejection as TofuHostKeyVerifier.Rejection.Unknown
            assertEquals(expectedType, unknown.presented.type)
            KnownHosts.save(ctx, h, p, unknown.presented)

            for (kex in kexes) {
                try {
                    connect(kex, hostKeyAlg, expectAccepted = true)
                    Log.i(TAG, "OK kex=$kex hostKey=$hostKeyAlg")
                } catch (e: Throwable) {
                    Log.e(TAG, "FAIL kex=$kex hostKey=$hostKeyAlg", e)
                    throw e
                }
            }

            val other = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
            KnownHosts.save(ctx, h, p, KnownHosts.HostKey.of(other.public))
            val changed = connect(kexes.first(), hostKeyAlg, expectAccepted = false).rejection
            assertTrue("expected Changed, got $changed", changed is TofuHostKeyVerifier.Rejection.Changed)
        } finally {
            KnownHosts.remove(ctx, h, p)
        }
    }

    private val kexes = listOf(
        "curve25519-sha256",
        "curve25519-sha256@libssh.org",
        "ecdh-sha2-nistp256",
        "ecdh-sha2-nistp384",
        "ecdh-sha2-nistp521",
        // No finite-field DH here: OpenSSH 10 does not offer it by default.
        // dhKeyAgreementOnDevice covers it without a server.
    )

    @Test fun openSshEd25519() = hostKeyAlgorithm("ssh-ed25519", "ssh-ed25519")

    @Test fun openSshEcdsa() = hostKeyAlgorithm("ecdsa-sha2-nistp256", "ecdsa-sha2-nistp256")

    @Test fun openSshRsaSha512() = hostKeyAlgorithm("rsa-sha2-512", "ssh-rsa")

    @Test fun openSshRsaSha256() = hostKeyAlgorithm("rsa-sha2-256", "ssh-rsa")

    /** The app's default config: whatever sshj and OpenSSH 10 agree on by themselves. */
    @Test fun openSshDefaultNegotiation() {
        val h = host()
        val p = port()
        KnownHosts.remove(ctx, h, p)
        try {
            val unknown = connect(null, null, expectAccepted = false)
                .rejection as TofuHostKeyVerifier.Rejection.Unknown
            KnownHosts.save(ctx, h, p, unknown.presented)
            connect(null, null, expectAccepted = true)
            Log.i(TAG, "OK default hostKeyType=${unknown.presented.type}")
        } finally {
            KnownHosts.remove(ctx, h, p)
        }
    }

    private companion object {
        const val TAG = "CryptoProvidersTest"
    }
}
