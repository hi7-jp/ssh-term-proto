package jp.hi7.sshtermproto

import android.app.Application

class SshTermApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Before any sshj use: real BouncyCastle last, sshj names no provider.
        CryptoProviders.install()
    }
}
