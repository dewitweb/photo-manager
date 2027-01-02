// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.remote.SftpRemoteFs
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPEngine
import net.schmizz.sshj.sftp.SFTPException

/** What the server tells about itself; null when unknown. */
data class ServerFacts(val software: String?, val sftpVersion: Int?, val extensions: List<String>?)

/** A connection for [NasTrashTest]. */
interface TrashTestConnection : AutoCloseable {
    val fs: RemoteFs
    val server: ServerFacts

    /** The bare rename request of [RemoteFs.moveFile], without its own look at the target: this tests the server. */
    fun rawMove(from: String, to: String)

    override fun close() = fs.close()
}

class SftpTrashTestConnection(config: SftpConfig) : TrashTestConnection {
    override val fs = SftpRemoteFs.connect(config)

    override val server = ServerFacts(
        software = fs.ssh.transport.serverVersion,
        sftpVersion = fs.sftp.sftpEngine.operativeProtocolVersion,
        extensions = extensionNames(fs.sftp.sftpEngine),
    )

    override fun rawMove(from: String, to: String) = fs.sftp.rename(from, to)

    private companion object {
        /** sshj only answers questions about one extension at a time, so this reads its own list. */
        fun extensionNames(engine: SFTPEngine): List<String>? = runCatching {
            val field = SFTPEngine::class.java.getDeclaredField("serverExtensions").apply { isAccessible = true }
            (field.get(engine) as Map<*, *>).keys.map { it.toString() }.sorted()
        }.getOrNull()
    }
}

/** The reply of the NAS behind [error] in a few words, without a path or the message of the server. */
internal fun replyOf(error: Throwable): String {
    val status = generateSequence(error) { it.cause }.take(MAX_CAUSES).filterIsInstance<SFTPException>()
        .map { it.statusCode }.firstOrNull { it != Response.StatusCode.UNKNOWN }
    return if (status != null) "antwoord $status" else "zonder duidelijk antwoord"
}

private const val MAX_CAUSES = 10
