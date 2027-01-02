// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.PublicKey
import java.time.Instant
import java.util.EnumSet

/** [RemoteFs] over SFTP (DSM File Services → SFTP). Not thread-safe; use one instance per worker. */
class SftpRemoteFs internal constructor(
    internal val ssh: SSHClient,
    internal val sftp: SFTPClient,
) : RemoteFs {

    override fun stat(path: String): RemoteEntry? = io("stat $path") {
        sftp.statExistence(path)?.toEntry(path)
    }

    override fun lstat(path: String): RemoteNode? = io("lstat $path") {
        val attrs = try {
            sftp.lstat(path)
        } catch (e: SFTPException) {
            if (e.statusCode == Response.StatusCode.NO_SUCH_FILE) return@io null
            throw e
        }
        attrs.toNode()
    }

    override fun list(path: String): List<RemoteEntry> = io("list $path") {
        val entries = try {
            sftp.ls(path)
        } catch (e: IllegalArgumentException) {
            val cause = e.cause
            if (e.message != "Self-suppression not permitted" || cause !is IOException) throw e
            throw RemoteFsException("SFTP list $path failed: ${cause.message}", e)
        }
        entries
            .filter { it.name != "." && it.name != ".." }
            .map { it.attributes.toEntry(it.path) }
    }

    override fun mkdirs(path: String) = io("mkdirs $path") { sftp.mkdirs(path) }

    override fun openWrite(path: String, offset: Long): OutputStream = io("openWrite $path") {
        require(offset >= 0) { "offset must not be negative" }
        val modes = if (offset == 0L) {
            EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)
        } else {
            EnumSet.of(OpenMode.WRITE)
        }
        val file = sftp.open(path, modes)
        HandleClosingOutputStream(file.RemoteFileOutputStream(offset, PIPELINED_REQUESTS), file)
    }

    override fun openRead(path: String, offset: Long): InputStream = io("openRead $path") {
        require(offset >= 0) { "offset must not be negative" }
        val file = sftp.open(path, EnumSet.of(OpenMode.READ))
        HandleClosingInputStream(file.ReadAheadRemoteFileInputStream(PIPELINED_REQUESTS, offset), file)
    }

    override fun rename(from: String, to: String) = io("rename $from -> $to") {
        // SFTP v3 (DSM) renames fail when the target exists, but not all servers agree; check explicitly.
        if (sftp.statExistence(to) != null) throw RemoteFsException("Target already exists: $to")
        sftp.rename(from, to)
    }

    override fun delete(path: String) = io("delete $path") {
        val attrs = sftp.statExistence(path) ?: return@io
        if (attrs.type == FileMode.Type.DIRECTORY) sftp.rmdir(path) else sftp.rm(path)
    }

    override fun removeFile(path: String) = io("removeFile $path") {
        try {
            sftp.rm(path)
        } catch (e: SFTPException) {
            // Only these replies prove that nothing was removed; FAILURE and the others can come after a remove.
            if (e.statusCode != Response.StatusCode.PERMISSION_DENIED && e.statusCode != Response.StatusCode.OP_UNSUPPORTED) throw e
            throw RemoveRefusedException("SFTP removeFile $path refused: ${e.statusCode} ${e.message}", e)
        }
    }

    override fun moveFile(from: String, to: String) = change("moveFile $from -> $to", MOVE_REFUSALS) {
        // Extra guard for a server that overwrites. lstat, so that a broken link at the target counts as well.
        if (lstat(to) != null) throw ChangeRefusedException("Target already exists: $to")
        // Without flags this is always the plain SFTP rename, never the overwriting posix-rename extension.
        sftp.rename(from, to)
    }

    override fun makeDir(path: String) = change("makeDir $path", DIR_REFUSALS) { sftp.mkdir(path) }

    override fun removeEmptyDir(path: String) = change("removeEmptyDir $path", DIR_REFUSALS) { sftp.rmdir(path) }

    private inline fun change(operation: String, refusals: Set<Response.StatusCode>, request: () -> Unit) = io(operation) {
        try {
            request()
        } catch (e: SFTPException) {
            if (e.statusCode in refusals) throw ChangeRefusedException("SFTP $operation refused: ${e.statusCode} ${e.message}", e)
            if (e.statusCode !in ANSWERS) throw e
            throw ChangeFailedException("SFTP $operation failed: ${e.statusCode} ${e.message}", e)
        }
    }

    override fun close() {
        closeQuietly { sftp.close() }
        closeQuietly { ssh.disconnect() }
        closeQuietly { ssh.close() }
    }

    private inline fun <T> io(operation: String, block: () -> T): T = wrap(operation, block)

    private class HandleClosingOutputStream(out: OutputStream, private val file: RemoteFile) : FilterOutputStream(out) {
        // sshj sends each write as a single SFTP packet; large writes exceed the server's packet
        // limit and stall the channel, so split them into chunks every server must accept.
        override fun write(b: ByteArray, off: Int, len: Int) = wrap("write") {
            var pos = off
            val end = off + len
            while (pos < end) {
                val n = minOf(MAX_WRITE_CHUNK, end - pos)
                out.write(b, pos, n)
                pos += n
            }
        }

        override fun write(b: Int) = wrap("write") { out.write(b) }

        override fun flush() = wrap("flush") { out.flush() }

        override fun close() = wrap("close") {
            try {
                out.close()
            } finally {
                file.close()
            }
        }
    }

    private class HandleClosingInputStream(input: InputStream, private val file: RemoteFile) : FilterInputStream(input) {
        override fun read(): Int = wrap("read") { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = wrap("read") { super.read(b, off, len) }

        override fun close() = wrap("close") {
            try {
                super.close()
            } finally {
                file.close()
            }
        }
    }

    private class PinningVerifier(private val expected: String?) : HostKeyVerifier {
        var presented: String? = null
            private set

        override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
            val actual = HostKeyFingerprint.of(key)
            presented = actual
            return expected != null && expected == actual
        }

        override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
    }

    companion object {
        private const val PIPELINED_REQUESTS = 16
        private const val MAX_WRITE_CHUNK = 32 * 1024

        /** A folder request is one step on the NAS, so these replies prove that it was not done. FAILURE can mean anything. */
        private val DIR_REFUSALS = setOf(Response.StatusCode.PERMISSION_DENIED, Response.StatusCode.OP_UNSUPPORTED)

        /**
         * A server can move in two steps: link the new name, then remove the old one. No permission or a missing file in the
         * second step can leave both names, so those replies prove nothing here.
         */
        private val MOVE_REFUSALS = setOf(Response.StatusCode.OP_UNSUPPORTED)

        /**
         * Errors that only the NAS gives, after it handled the request. Not UNKNOWN: sshj also uses that for a timeout and a
         * lost connection.
         */
        private val ANSWERS = setOf(
            Response.StatusCode.FAILURE,
            Response.StatusCode.NO_SUCH_FILE,
            Response.StatusCode.PERMISSION_DENIED,
            Response.StatusCode.FILE_ALREADY_EXISTS,
        )

        private inline fun <T> wrap(operation: String, block: () -> T): T = try {
            block()
        } catch (e: RemoteFsException) {
            throw e
        } catch (e: SFTPException) {
            throw RemoteFsException("SFTP $operation failed: ${e.statusCode} ${e.message}", e)
        } catch (e: IOException) {
            throw RemoteFsException("SFTP $operation failed: ${e.message}", e)
        }

        private inline fun closeQuietly(block: () -> Unit) {
            try {
                block()
            } catch (_: Exception) {
                // Best effort while tearing down a possibly broken connection.
            }
        }

        /** Connects, verifies the pinned host key and authenticates. */
        fun connect(config: SftpConfig): SftpRemoteFs {
            val ssh = SSHClient(DefaultConfig())
            val verifier = PinningVerifier(config.hostKeyFingerprint)
            ssh.addHostKeyVerifier(verifier)
            ssh.connectTimeout = config.connectTimeoutMillis
            ssh.timeout = config.socketTimeoutMillis
            // sshj only starts the keep-alive thread during connect(), so this must be set beforehand.
            ssh.connection.keepAlive.keepAliveInterval = config.keepAliveSeconds
            try {
                try {
                    ssh.connect(config.host, config.port)
                } catch (e: IOException) {
                    val presented = verifier.presented
                    when {
                        presented == null -> throw e
                        config.hostKeyFingerprint == null -> throw UnknownHostKeyException(presented)
                        presented != config.hostKeyFingerprint ->
                            throw HostKeyMismatchException(config.hostKeyFingerprint, presented)
                        else -> throw e
                    }
                }
                try {
                    ssh.authPassword(config.username, config.password)
                } catch (e: UserAuthException) {
                    throw AuthenticationFailedException("Authentication failed for ${config.username}", e)
                }
                return SftpRemoteFs(ssh, ssh.newSFTPClient())
            } catch (e: RemoteFsException) {
                closeQuietly { ssh.close() }
                throw e
            } catch (e: IOException) {
                closeQuietly { ssh.close() }
                throw RemoteFsException("Could not connect to ${config.host}:${config.port}: ${e.message}", e)
            }
        }

        private fun FileAttributes.toNode(): RemoteNode {
            val kind = when (if (has(FileAttributes.Flag.MODE)) type else FileMode.Type.UNKNOWN) {
                FileMode.Type.REGULAR -> RemoteNodeType.FILE
                FileMode.Type.DIRECTORY -> RemoteNodeType.DIRECTORY
                FileMode.Type.SYMLINK -> RemoteNodeType.SYMLINK
                FileMode.Type.UNKNOWN -> RemoteNodeType.UNKNOWN
                else -> RemoteNodeType.OTHER
            }
            return RemoteNode(
                kind,
                if (has(FileAttributes.Flag.SIZE)) size else null,
                if (has(FileAttributes.Flag.ACMODTIME)) Instant.ofEpochSecond(mtime) else null,
            )
        }

        private fun FileAttributes.toEntry(path: String) = RemoteEntry(
            path = path,
            name = path.substringAfterLast('/'),
            size = size,
            isDirectory = type == FileMode.Type.DIRECTORY,
            modifiedAt = mtime.takeIf { it > 0 }?.let { Instant.ofEpochSecond(it) },
        )
    }
}
