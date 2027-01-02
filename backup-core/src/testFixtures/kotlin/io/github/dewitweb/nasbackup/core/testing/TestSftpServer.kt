// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.remote.HostKeyFingerprint
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.common.SftpException
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.apache.sshd.core.CoreModuleProperties
import java.io.IOException
import java.nio.file.CopyOption
import java.nio.file.Path
import java.time.Duration
import java.security.PublicKey
import java.util.concurrent.CopyOnWriteArrayList

/** Embedded SFTP server rooted at [root], standing in for the NAS in tests. */
class TestSftpServer(
    val root: Path,
    keyDir: Path,
    idleTimeout: Duration? = null,
    port: Int = 0,
) : AutoCloseable {
    /** When set, the server answers each remove with this SFTP status code and removes nothing. */
    @Volatile
    var removeStatus: Int? = null

    /** The same for each move and each new folder. */
    @Volatile
    var moveStatus: Int? = null

    @Volatile
    var makeDirStatus: Int? = null

    enum class Drop { BEFORE, AFTER }

    /** When set, the connection is lost before or after the server moves or removes something or makes a folder. */
    @Volatile
    var dropOnChange: Drop? = null

    /** The SFTP message type of every request, in order. */
    val requests = CopyOnWriteArrayList<Int>()

    private val server: SshServer = SshServer.setUpDefaultServer().apply {
        this.port = port
        keyPairProvider = SimpleGeneratorHostKeyProvider(keyDir.resolve("hostkey.ser"))
        setPasswordAuthenticator { user, pass, _ -> user == USER && pass == PASSWORD }
        subsystemFactories = listOf(
            SftpSubsystemFactory().apply {
                addSftpEventListener(object : SftpEventListener {
                    override fun received(session: ServerSession, type: Int, id: Int) {
                        requests += type
                    }

                    override fun removing(session: ServerSession, path: Path, isDirectory: Boolean) = before(session, removeStatus)

                    override fun removed(session: ServerSession, path: Path, isDirectory: Boolean, thrown: Throwable?) =
                        after(session)

                    override fun moving(session: ServerSession, srcPath: Path, dstPath: Path, opts: Collection<CopyOption>) =
                        before(session, moveStatus)

                    override fun moved(
                        session: ServerSession,
                        srcPath: Path,
                        dstPath: Path,
                        opts: Collection<CopyOption>,
                        thrown: Throwable?,
                    ) = after(session)

                    override fun creating(session: ServerSession, path: Path, attrs: Map<String, *>) = before(session, makeDirStatus)

                    override fun created(session: ServerSession, path: Path, attrs: Map<String, *>, thrown: Throwable?) =
                        after(session)
                })
            },
        )
        fileSystemFactory = VirtualFileSystemFactory(root)
        idleTimeout?.let { CoreModuleProperties.IDLE_TIMEOUT.set(this, it) }
        start()
    }

    private fun before(session: ServerSession, status: Int?) {
        status?.let { throw SftpException(it, "status $it") }
        if (dropOnChange == Drop.BEFORE) drop(session)
    }

    private fun after(session: ServerSession) {
        if (dropOnChange == Drop.AFTER) drop(session)
    }

    private fun drop(session: ServerSession): Nothing {
        session.close(true)
        throw IOException("connection dropped")
    }

    val port: Int get() = server.port

    val hostKey: PublicKey = server.keyPairProvider.loadKeys(null).first().public

    val fingerprint: String = HostKeyFingerprint.of(hostKey)

    fun config(
        password: String = PASSWORD,
        fingerprint: String? = this.fingerprint,
        keepAliveSeconds: Int = 15,
    ) = SftpConfig(
        host = "127.0.0.1",
        port = port,
        username = USER,
        password = password,
        hostKeyFingerprint = fingerprint,
        connectTimeoutMillis = 5_000,
        socketTimeoutMillis = 10_000,
        keepAliveSeconds = keepAliveSeconds,
    )

    fun stop() = server.stop(true)

    override fun close() = stop()

    companion object {
        const val USER = "nas"
        const val PASSWORD = "secret"
    }
}
