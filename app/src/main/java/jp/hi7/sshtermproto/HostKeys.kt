package jp.hi7.sshtermproto

import android.content.Context
import android.util.Base64
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Locale

/** A server's host key as the user accepted it: key type plus OpenSSH-style SHA256 fingerprint. */
data class KnownHostKey(val type: String, val fingerprint: String)

/**
 * Accepted host keys (#3), one per host:port, in app-private SharedPreferences. Excluded from
 * backup and device transfer like the presets.
 */
object KnownHosts {
    private const val PREFS = "known_hosts"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun id(host: String, port: Int) = "${host.lowercase(Locale.ROOT)}:$port"

    fun get(ctx: Context, host: String, port: Int): KnownHostKey? {
        val raw = prefs(ctx).getString(id(host, port), null) ?: return null
        val parts = raw.split(' ')
        if (parts.size != 2) return null
        return KnownHostKey(parts[0], parts[1])
    }

    fun put(ctx: Context, host: String, port: Int, key: KnownHostKey) {
        prefs(ctx).edit().putString(id(host, port), "${key.type} ${key.fingerprint}").apply()
    }

    fun remove(ctx: Context, host: String, port: Int) {
        prefs(ctx).edit().remove(id(host, port)).apply()
    }

    /** "SHA256:..." as `ssh-keygen -lf` prints it, so the user can compare with the server. */
    fun describe(key: PublicKey): KnownHostKey {
        val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        val b64 = Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING)
        return KnownHostKey(KeyType.fromKey(key).toString(), "SHA256:$b64")
    }
}

/** What the verifier saw when it refused a key; read after the failed connect. */
sealed class HostKeyRefusal {
    abstract val presented: KnownHostKey

    /** First connection to this host:port: the user has to confirm the fingerprint. */
    data class Unknown(override val presented: KnownHostKey) : HostKeyRefusal()

    /** The server shows a different key than the one accepted before: possible MITM. */
    data class Changed(val known: KnownHostKey, override val presented: KnownHostKey) : HostKeyRefusal()
}

/**
 * Trust on first use (#3). An unknown key is never accepted silently: the connection is refused,
 * [refusal] tells the activity why, and after the user confirms the fingerprint the key is stored
 * and the activity connects again. A key that differs from the stored one is refused as well.
 *
 * Refusing instead of waiting for the user inside [verify] keeps the dialog off sshj's key-exchange
 * thread and its timeout.
 */
class TofuHostKeyVerifier(private val known: KnownHostKey?) : HostKeyVerifier {
    @Volatile
    var refusal: HostKeyRefusal? = null
        private set

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        val presented = KnownHosts.describe(key)
        return when {
            known == null -> {
                refusal = HostKeyRefusal.Unknown(presented)
                false
            }
            known == presented -> true
            else -> {
                refusal = HostKeyRefusal.Changed(known, presented)
                false
            }
        }
    }

    // Ask the server for the key type we already trust, so a server with several host keys
    // doesn't look "changed" just because it offered another algorithm first. An RSA key is
    // signed with rsa-sha2-* by current servers (ssh-rsa/SHA-1 is usually disabled), so those
    // names have to come first, as sshj's own OpenSSHKnownHosts does.
    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = when (known?.type) {
        null -> emptyList()
        "ssh-rsa" -> listOf("rsa-sha2-512", "rsa-sha2-256", "ssh-rsa")
        else -> listOf(known.type)
    }
}
