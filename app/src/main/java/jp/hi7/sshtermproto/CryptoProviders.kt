package jp.hi7.sshtermproto

import net.schmizz.sshj.common.SecurityUtils
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

/**
 * Process-wide crypto provider setup (#1). Call once, before sshj is used.
 *
 * - Android's built-in "BC" is a crippled stub (no X25519 and so on), so it
 *   is replaced by the real BouncyCastle, but at the END of the provider
 *   list: it only serves what the platform lacks (X25519 on older Android).
 *   Everything the platform has (Conscrypt, AndroidKeyStore) wins.
 * - sshj is told not to register BouncyCastle and not to name any provider,
 *   so `Signature.getInstance(alg)` picks the provider from the key. That is
 *   what lets a key that lives in Android Keystore sign; naming "BC" fails
 *   with "no encoding for EC private key" (see docs/keystore-spike.md).
 *
 * The two sshj calls must go together: `setSecurityProvider(null)` alone is
 * undone by sshj's next registration, which names "BC" again.
 */
object CryptoProviders {

    fun install() {
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.addProvider(BouncyCastleProvider())
        SecurityUtils.setRegisterBouncyCastle(false)
        SecurityUtils.setSecurityProvider(null)
    }
}
