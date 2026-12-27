package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.remote.HostKeyFingerprint
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.nio.file.Path
import java.security.PublicKey

/** Embedded SFTP server rooted at [root], standing in for the NAS in tests. */
class TestSftpServer(val root: Path, keyDir: Path) : AutoCloseable {
    private val server: SshServer = SshServer.setUpDefaultServer().apply {
        port = 0
        keyPairProvider = SimpleGeneratorHostKeyProvider(keyDir.resolve("hostkey.ser"))
        setPasswordAuthenticator { user, pass, _ -> user == USER && pass == PASSWORD }
        subsystemFactories = listOf(SftpSubsystemFactory())
        fileSystemFactory = VirtualFileSystemFactory(root)
        start()
    }

    val port: Int get() = server.port

    val hostKey: PublicKey = server.keyPairProvider.loadKeys(null).first().public

    val fingerprint: String = HostKeyFingerprint.of(hostKey)

    fun config(
        password: String = PASSWORD,
        fingerprint: String? = this.fingerprint,
    ) = SftpConfig(
        host = "127.0.0.1",
        port = port,
        username = USER,
        password = password,
        hostKeyFingerprint = fingerprint,
        connectTimeoutMillis = 5_000,
        socketTimeoutMillis = 10_000,
    )

    fun stop() = server.stop(true)

    override fun close() = stop()

    companion object {
        const val USER = "nas"
        const val PASSWORD = "secret"
    }
}
