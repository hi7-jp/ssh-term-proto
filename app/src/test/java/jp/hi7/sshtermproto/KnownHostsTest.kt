package jp.hi7.sshtermproto

import android.content.Context
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Pins the TOFU host key store and verifier (v2.1.0 behaviour, #3). */
@RunWith(RobolectricTestRunner::class)
class KnownHostsTest {

    private lateinit var ctx: Context

    @Before fun setUp() { ctx = RuntimeEnvironment.getApplication() }

    private fun ecKey(): PublicKey = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair().public
    }

    private fun rsaKey(): PublicKey = KeyPairGenerator.getInstance("RSA").run {
        initialize(2048)
        generateKeyPair().public
    }

    private fun prefs() = ctx.getSharedPreferences("known_hosts", Context.MODE_PRIVATE)

    @Test fun unknownKeyIsRefusedAsFirstContact() {
        val v = TofuHostKeyVerifier(ctx)
        val key = ecKey()
        assertFalse(v.verify("pi.local", 22, key))
        val r = v.rejection as TofuHostKeyVerifier.Rejection.Unknown
        assertEquals("pi.local", r.host)
        assertEquals(22, r.port)
        assertTrue(r.presented.sameAs(KnownHosts.HostKey.of(key)))
        assertEquals("ecdsa-sha2-nistp256", r.presented.type)
    }

    @Test fun storedKeyIsAccepted() {
        val key = ecKey()
        KnownHosts.save(ctx, "pi.local", 22, KnownHosts.HostKey.of(key))
        val v = TofuHostKeyVerifier(ctx)
        assertTrue(v.verify("pi.local", 22, key))
        assertNull(v.rejection)
    }

    @Test fun differentKeyIsRefusedAsChanged() {
        val old = KnownHosts.HostKey.of(ecKey())
        KnownHosts.save(ctx, "pi.local", 22, old)
        val v = TofuHostKeyVerifier(ctx)
        val now = ecKey()
        assertFalse(v.verify("pi.local", 22, now))
        val r = v.rejection as TofuHostKeyVerifier.Rejection.Changed
        assertTrue(r.known.sameAs(old))
        assertTrue(r.presented.sameAs(KnownHosts.HostKey.of(now)))
    }

    @Test fun hostNameIsCaseInsensitiveButPortMatters() {
        val key = KnownHosts.HostKey.of(ecKey())
        KnownHosts.save(ctx, "Pi.Local", 22, key)
        assertTrue(KnownHosts.lookup(ctx, "pi.local", 22)!!.sameAs(key))
        assertTrue(KnownHosts.lookup(ctx, "PI.LOCAL", 22)!!.sameAs(key))
        assertNull(KnownHosts.lookup(ctx, "pi.local", 2222))
    }

    @Test fun removeForgetsOnlyThatEntry() {
        val key = KnownHosts.HostKey.of(ecKey())
        KnownHosts.save(ctx, "a", 22, key)
        KnownHosts.save(ctx, "a", 2222, key)
        KnownHosts.remove(ctx, "A", 22)
        assertNull(KnownHosts.lookup(ctx, "a", 22))
        assertTrue(KnownHosts.lookup(ctx, "a", 2222)!!.sameAs(key))
    }

    @Test fun storedRsaKeyAsksForRsaSha2First() {
        val v = TofuHostKeyVerifier(ctx)
        assertEquals(emptyList<String>(), v.findExistingAlgorithms("h", 22))

        KnownHosts.save(ctx, "h", 22, KnownHosts.HostKey.of(rsaKey()))
        assertEquals(listOf("rsa-sha2-512", "rsa-sha2-256", "ssh-rsa"), v.findExistingAlgorithms("h", 22))

        KnownHosts.save(ctx, "h", 22, KnownHosts.HostKey.of(ecKey()))
        assertEquals(listOf("ecdsa-sha2-nistp256"), v.findExistingAlgorithms("h", 22))
    }

    @Test fun fingerprintIsSha256WithoutPadding() {
        val key = KnownHosts.HostKey.of(ecKey())
        val expected = "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key.blob))
        assertEquals(expected, key.fingerprint)
        assertFalse(key.fingerprint.contains('='))
        assertEquals(7 + 43, key.fingerprint.length)
    }

    @Test fun storageFormatRoundTrips() {
        val key = KnownHosts.HostKey.of(ecKey())
        KnownHosts.save(ctx, "pi.local", 22, key)
        // Format as written by v2.1.0: "[host]:port" -> "<type> <base64 blob>".
        val raw = prefs().getString("[pi.local]:22", null)!!
        assertEquals("ecdsa-sha2-nistp256 " + Base64.getEncoder().encodeToString(key.blob), raw)
        val back = KnownHosts.lookup(ctx, "pi.local", 22)!!
        assertEquals(key.type, back.type)
        assertArrayEquals(key.blob, back.blob)
    }

    @Test fun entryWrittenByV210IsRead() {
        val blob = KnownHosts.HostKey.of(ecKey()).blob
        prefs().edit().putString("[pi.local]:22", "ecdsa-sha2-nistp256 " + Base64.getEncoder().encodeToString(blob)).commit()
        assertArrayEquals(blob, KnownHosts.lookup(ctx, "pi.local", 22)!!.blob)
    }

    @Test fun corruptEntriesAreIgnored() {
        prefs().edit()
            .putString("[a]:22", "no-space-here")
            .putString("[b]:22", " leadingspace")
            .putString("[c]:22", "ssh-ed25519 !!!not base64!!!")
            .commit()
        assertNull(KnownHosts.lookup(ctx, "a", 22))
        assertNull(KnownHosts.lookup(ctx, "b", 22))
        assertNull(KnownHosts.lookup(ctx, "c", 22))
        // A corrupt entry counts as unknown: the user is asked again.
        val v = TofuHostKeyVerifier(ctx)
        assertFalse(v.verify("a", 22, ecKey()))
        assertTrue(v.rejection is TofuHostKeyVerifier.Rejection.Unknown)
    }
}
