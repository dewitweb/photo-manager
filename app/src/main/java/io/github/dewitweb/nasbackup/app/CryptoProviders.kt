package io.github.dewitweb.nasbackup.app

import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

/**
 * Android ships a stripped-down provider registered as "BC" that lacks algorithms sshj needs
 * (e.g. X25519, ChaCha20). Replace it with the full BouncyCastle provider.
 */
object CryptoProviders {
    fun install() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) is BouncyCastleProvider) return
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.insertProviderAt(BouncyCastleProvider(), 1)
    }
}
