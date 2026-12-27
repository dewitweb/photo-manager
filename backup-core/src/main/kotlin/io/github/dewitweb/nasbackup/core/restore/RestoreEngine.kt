// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.restore

import io.github.dewitweb.nasbackup.core.backup.LocalFileException
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.backup.VerificationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

class RemoteFileNotFoundException(path: String) : RemoteFsException("Not found on the NAS: $path")

data class RestoreResult(val sha256: String, val bytesReceived: Long, val resumedFrom: Long)

/**
 * Restores one file from the NAS to a [RestoreTarget]:
 * resumes an interrupted restore when the already-written data is consistent, verifies the result
 * (against [expectedSha256] when known, otherwise against the data read from the NAS) and only then commits it.
 * With [commit] false the verified data stays pending, so the caller can record it first and then call [RestoreTarget.commit].
 *
 * Blocking; run on an I/O thread. Throwing from the progress callback aborts and keeps partial data for resume.
 */
class RestoreEngine {
    fun restore(
        remote: RemoteFs,
        remotePath: String,
        target: RestoreTarget,
        expectedSha256: String? = null,
        commit: Boolean = true,
        progress: (received: Long, total: Long) -> Unit = { _, _ -> },
    ): RestoreResult {
        val entry = remote.stat(remotePath)?.takeUnless { it.isDirectory } ?: throw RemoteFileNotFoundException(remotePath)
        val size = entry.size
        val offset = resumableOffset(remote, remotePath, target, size)

        // Hash the received stream when downloading from the start, so verification needs no second read of the NAS.
        val digest = if (offset == 0L) MessageDigest.getInstance("SHA-256") else null
        var position = offset
        progress(position, size)
        remote.openRead(remotePath, offset).use { input ->
            local { target.openWrite(offset) }.use { out ->
                val buffer = ByteArray(Sha256.BUFFER_SIZE)
                while (position < size) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), size - position).toInt())
                    if (n < 0) break
                    digest?.update(buffer, 0, n)
                    local { out.write(buffer, 0, n) }
                    position += n
                    progress(position, size)
                }
            }
        }
        if (position != size) throw RemoteFsException("$remotePath ended early ($position of $size bytes)")

        val written = local { target.openRead().use { Sha256.of(it) } }
        val expected = expectedSha256
            ?: digest?.digest()?.toHex()
            ?: remote.openRead(remotePath).use { Sha256.of(it).hex }
        if (written.bytes != size || written.hex != expected) {
            local { target.discard() }
            throw VerificationFailedException("Restored data for $remotePath does not match the NAS copy")
        }
        if (commit) local { target.commit() }
        return RestoreResult(written.hex, position - offset, offset)
    }

    private fun resumableOffset(remote: RemoteFs, path: String, target: RestoreTarget, size: Long): Long {
        val partial = local { target.partialSize() }
        if (partial <= 0 || partial > size) return 0
        val window = minOf(partial, RESUME_CHECK_BYTES).toInt()
        val start = partial - window
        val remoteTail = remote.openRead(path, start).use { it.readExactly(window) }
        val localTail = local { target.openRead().use { it.skipNBytes(start); it.readExactly(window) } }
        return if (remoteTail != null && localTail != null && remoteTail.contentEquals(localTail)) partial else 0
    }

    private inline fun <T> local(block: () -> T): T = try {
        block()
    } catch (e: RemoteFsException) {
        throw e
    } catch (e: LocalFileException) {
        throw e
    } catch (e: IOException) {
        throw LocalFileException("Cannot write restored file: ${e.message}", e)
    }

    private fun InputStream.readExactly(count: Int): ByteArray? = readNBytes(count).takeIf { it.size == count }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    private companion object {
        const val RESUME_CHECK_BYTES = 64L * 1024
    }
}
