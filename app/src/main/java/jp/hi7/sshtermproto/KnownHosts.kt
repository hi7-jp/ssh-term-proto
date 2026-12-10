package jp.hi7.sshtermproto

import android.content.Context
import android.util.Base64
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Locale

/**
 * Trust-on-first-use host key store (#3), the app's equivalent of
 * ~/.ssh/known_hosts. One entry per "[host]:port", holding the key type and
 * the SSH wire-format public key blob (base64). Nothing secret is stored here,
 * but host names are connection metadata, so it lives in app-private storage
 * like the presets.
 */
object KnownHosts {
    private const val PREFS = "known_hosts"

    /** A host public key as the server presented it (or as we remembered it). */
    class HostKey(val type: String, val blob: ByteArray) {
        /** OpenSSH-style fingerprint, e.g. "SHA256:abc..." (no base64 padding). */
        val fingerprint: String
            get() {
                val digest = MessageDigest.getInstance("SHA-256").digest(blob)
                return "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING)
            }

        fun sameAs(other: HostKey): Boolean = type == other.type && blob.contentEquals(other.blob)

        internal fun encode(): String = type + " " + Base64.encodeToString(blob, Base64.NO_WRAP)

        companion object {
            fun of(key: PublicKey): HostKey {
                val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
                return HostKey(KeyType.fromKey(key).toString(), blob)
            }

            internal fun decode(raw: String): HostKey? {
                val sp = raw.indexOf(' ')
                if (sp <= 0) return null
                return try {
                    HostKey(raw.substring(0, sp), Base64.decode(raw.substring(sp + 1), Base64.NO_WRAP))
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun entryKey(host: String, port: Int) = "[" + host.lowercase(Locale.ROOT) + "]:" + port

    fun lookup(ctx: Context, host: String, port: Int): HostKey? =
        prefs(ctx).getString(entryKey(host, port), null)?.let { HostKey.decode(it) }

    fun save(ctx: Context, host: String, port: Int, key: HostKey) {
        prefs(ctx).edit().putString(entryKey(host, port), key.encode()).apply()
    }

    fun remove(ctx: Context, host: String, port: Int) {
        prefs(ctx).edit().remove(entryKey(host, port)).apply()
    }
}

/**
 * Host key verifier that never asks anything itself: it accepts a key only if
 * it matches the stored one, and otherwise records why it refused so the
 * activity can ask the user on the main thread and reconnect. (Prompting from
 * inside verify() would block sshj's key exchange, which has its own timeout.)
 */
class TofuHostKeyVerifier(private val ctx: Context) : HostKeyVerifier {

    sealed class Rejection {
        /** First connection to this host:port: the user has to confirm the fingerprint. */
        class Unknown(val host: String, val port: Int, val presented: KnownHosts.HostKey) : Rejection()

        /** The stored key differs: possible MITM. Blocked. */
        class Changed(
            val host: String,
            val port: Int,
            val known: KnownHosts.HostKey,
            val presented: KnownHosts.HostKey,
        ) : Rejection()
    }

    @Volatile
    var rejection: Rejection? = null
        private set

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        val presented = KnownHosts.HostKey.of(key)
        val known = KnownHosts.lookup(ctx, hostname, port)
        return when {
            known == null -> {
                rejection = Rejection.Unknown(hostname, port, presented)
                false
            }
            known.sameAs(presented) -> true
            else -> {
                rejection = Rejection.Changed(hostname, port, known, presented)
                false
            }
        }
    }

    // Ask the server for the key type we already trust, so a server with several
    // host keys doesn't look "changed" just because it offered another algorithm
    // first. An RSA key is signed with rsa-sha2-* by current servers (ssh-rsa/SHA-1
    // is usually disabled), so those names come first, as sshj's own
    // OpenSSHKnownHosts does. Unknown host: sshj's default order.
    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
        when (val type = KnownHosts.lookup(ctx, hostname, port)?.type) {
            null -> emptyList()
            "ssh-rsa" -> listOf("rsa-sha2-512", "rsa-sha2-256", "ssh-rsa")
            else -> listOf(type)
        }
}
