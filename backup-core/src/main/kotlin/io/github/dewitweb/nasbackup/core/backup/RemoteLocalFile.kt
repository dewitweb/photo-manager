// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.ReadOnlyRemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.time.Instant

/**
 * The connection to the NAS a source is read from was lost. It says nothing about the file, so the same upload can be tried
 * again over new connections; a file that is gone or cannot be read is another [LocalFileException].
 */
class SourceLostException(message: String, cause: Throwable? = null) : LocalFileException(message, cause)

/**
 * A file on the NAS as the source of an upload, such as a backup. It is streamed and only read. [remote] must be another
 * connection than the one the upload writes to: a connection is used by one stream at a time.
 *
 * Its errors are never a [io.github.dewitweb.nasbackup.core.remote.RemoteFsException], which the upload passes on as an error
 * of its target. A missing file has a [FileNotFoundException] as cause, one with another size than [size] is an
 * [UnexpectedContentException]. The caller proves the content with [TargetPlan.expectedSha256].
 */
class RemoteLocalFile(
    remote: RemoteFs,
    private val path: String,
    override val size: Long,
    override val capturedAt: Instant,
) : LocalFile {
    private val remote = ReadOnlyRemoteFs(remote)
    override val id: String get() = path
    override val name: String get() = path.substringAfterLast('/')

    override fun open(): InputStream = reading {
        val node = remote.lstat(path) ?: throw LocalFileException("$name is not on the NAS", FileNotFoundException(path))
        // A link could lead to a file outside the backup folder.
        if (node.type != RemoteNodeType.FILE) throw LocalFileException("$name is not a plain file on the NAS")
        if (node.size != size) throw UnexpectedContentException("$name on the NAS has another size than expected")
        Reader(remote.openRead(path))
    }

    private inner class Reader(private var input: InputStream) : InputStream() {
        private var position = 0L

        override fun read(): Int = reading { input.read() }.also { if (it >= 0) position++ }

        override fun read(b: ByteArray, off: Int, len: Int): Int = reading { input.read(b, off, len) }.also { if (it > 0) position += it }

        /** Opens the file again further on, so that a resumed upload does not read what is on the target already. */
        override fun skip(n: Long): Long {
            val target = position + n.coerceIn(0, (size - position).coerceAtLeast(0))
            val skipped = target - position
            if (skipped == 0L) return 0
            reading {
                input.close()
                input = remote.openRead(path, target)
            }
            position = target
            return skipped
        }

        /** Never fails: what was read is proven by its hash, and a lost connection shows at the next read. */
        override fun close() = try {
            input.close()
        } catch (_: IOException) {
            // See above.
        }
    }

    private fun <T> reading(block: () -> T): T = try {
        block()
    } catch (e: LocalFileException) {
        throw e
    } catch (e: IOException) {
        throw if (isAlive()) LocalFileException("Cannot read $name on the NAS: ${e.message}", e) else SourceLostException("Connection lost while reading $name", e)
    }

    private fun isAlive() = try {
        remote.stat("/")
        true
    } catch (_: IOException) {
        false
    }
}
