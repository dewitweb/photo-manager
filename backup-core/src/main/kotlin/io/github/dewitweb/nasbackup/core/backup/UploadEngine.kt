// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import java.io.IOException
import java.io.InputStream
import java.time.Instant

/** The uploaded data on the NAS did not match the local file; the partial upload was discarded. */
class VerificationFailedException(message: String) : RemoteFsException(message)

/**
 * Uploads a single [LocalFile] to the location given by a [TargetPlan]:
 * 1. hash the local file (SHA-256), refuse it when it is not [TargetPlan.expectedSha256], and skip it if identical
 *    content is already on the NAS;
 * 2. write to a hidden `.part` file named after the content hash or [TargetPlan.partId], resuming an earlier
 *    partial upload when consistent;
 * 3. verify size (and the SHA-256 of the remote data, by default or with an expected one), then set [TargetPlan.modifiedAt] if possible;
 * 4. move it into place: as a new name next to different content ([ConflictPolicy.KEEP_BOTH]) or replacing
 *    the proven older version of the same file ([OwnCopy]) via a temporary backup that is recovered if the replace was
 *    interrupted ([ConflictPolicy.REPLACE]).
 *
 * Blocking; run on an I/O thread. Throwing from the progress callback aborts the upload, keeping the `.part` for resume.
 * Checking existing files may read them back from the NAS, so callers should only pass new or changed files.
 */
class UploadEngine(
    private val index: UploadIndex = InMemoryUploadIndex(),
    private val verifyRemoteHash: Boolean = true,
) {
    fun upload(
        remote: RemoteFs,
        file: LocalFile,
        plan: TargetPlan,
        progress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): UploadResult {
        val local = hashLocal(file)
        if (plan.expectedSha256 != null && !plan.expectedSha256.equals(local.hex, ignoreCase = true)) {
            val unexpected = UnexpectedContentException("${file.name} no longer has the expected content")
            try {
                removeOwnPart(remote, plan)
            } catch (e: Exception) {
                unexpected.addSuppressed(e)
            }
            throw unexpected
        }

        if (plan.dedupeByContent) {
            for (known in index.candidates(local.hex).distinct()) {
                try {
                    if (!index.verifyCandidate(remote, known, local.hex, local.bytes)) continue
                    val entry = remote.stat(known)
                    if (entry != null && isSameContent(remote, known, entry.isDirectory, entry.size, local)) {
                        return alreadyPresent(remote, plan, file, known, local)
                    }
                } catch (_: IOException) {
                    // A stale or unreadable candidate must not hide another matching physical path.
                }
            }
        }

        val dir = RemotePaths.parent(plan.path)
        remote.mkdirs(dir)

        return when (plan.conflictPolicy) {
            ConflictPolicy.KEEP_BOTH -> {
                // Photos are never replaced, so they have nothing to recover.
                if (!plan.dedupeByContent && plan.recoverReplace) recoverInterruptedReplace(remote, plan.path, null)
                uploadKeepingBoth(remote, file, plan, dir, local, progress)
            }
            ConflictPolicy.REPLACE -> uploadReplacing(remote, file, plan, requireNotNull(plan.ownCopy), dir, local, progress)
        }
    }

    private fun uploadKeepingBoth(
        remote: RemoteFs,
        file: LocalFile,
        plan: TargetPlan,
        dir: String,
        local: Sha256.Result,
        progress: (Long, Long) -> Unit,
        uploaded: PartUpload? = null,
    ): UploadResult {
        var identical: String? = null
        val target = RemotePaths.resolveConflict(plan.path) { candidate ->
            val entry = remote.stat(candidate) ?: return@resolveConflict false
            if (identical == null && isSameContent(remote, candidate, entry.isDirectory, entry.size, local)) {
                identical = candidate
            }
            true
        }
        identical?.let {
            if (uploaded != null) remote.delete(uploaded.path)
            return alreadyPresent(remote, plan, file, it, local)
        }

        val (part, offset, sent, timeProblem) = uploaded ?: uploadPart(remote, file, plan, dir, local, progress)
        remote.rename(part, target)
        recordIfDeduplicated(plan, file, local, target)
        return UploadResult.Uploaded(
            target, local.hex, sent, offset,
            managedModifiedAt = managedModifiedAt(remote, target, local.bytes), modifiedAtProblem = timeProblem,
        )
    }

    private fun uploadReplacing(
        remote: RemoteFs,
        file: LocalFile,
        plan: TargetPlan,
        own: OwnCopy,
        dir: String,
        local: Sha256.Result,
        progress: (Long, Long) -> Unit,
    ): UploadResult {
        val target = own.path
        val previous = previousPath(target)
        // An own older copy left behind stays until the new version is in place: it may be the only copy.
        val leftover = recoverInterruptedReplace(remote, target, own)

        val existing = remote.stat(target)
        if (existing != null && isSameContent(remote, target, existing.isDirectory, existing.size, local)) {
            if (leftover) remote.delete(previous)
            return alreadyPresent(remote, plan, file, target, local)
        }

        val uploaded = uploadPart(remote, file, plan, dir, local, progress)
        // Checked right before the replace: the upload may have taken long.
        if (!isOwnOlderCopy(remote, target, own)) {
            val result = uploadKeepingBoth(remote, file, plan, dir, local, progress, uploaded)
            if (leftover) remote.delete(previous)
            return result
        }
        val (part, offset, sent, timeProblem) = uploaded
        if (leftover) remote.delete(previous)
        remote.rename(target, previous)
        try {
            remote.rename(part, target)
        } catch (e: RemoteFsException) {
            runCatching { remote.rename(previous, target) }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
        remote.delete(previous)
        recordIfDeduplicated(plan, file, local, target)
        return UploadResult.Uploaded(
            target, local.hex, sent, offset, replacedPrevious = true,
            managedModifiedAt = managedModifiedAt(remote, target, local.bytes), modifiedAtProblem = timeProblem,
        )
    }

    private fun managedModifiedAt(remote: RemoteFs, path: String, size: Long): Long? = try {
        remote.lstat(path)?.takeIf { it.type == RemoteNodeType.FILE && it.size == size }?.modifiedAt?.toEpochMilli()
    } catch (_: IOException) {
        null
    } catch (_: UnsupportedOperationException) {
        null
    }

    /**
     * Puts back the temporary copy left behind when a replace of [target] was interrupted. When there is a file at [target]
     * again, returns true if the temporary copy is the older version [own], which the caller deletes once the new version is
     * safe. Any other content, or any at all without a known [own], gets a free name: it may be the last copy of a file.
     */
    private fun recoverInterruptedReplace(remote: RemoteFs, target: String, own: OwnCopy?): Boolean {
        val previous = previousPath(target)
        if (remote.stat(previous) == null) return false
        if (remote.stat(target) != null && own != null && isOwnOlderCopy(remote, previous, own)) return true
        remote.rename(previous, RemotePaths.resolveConflict(target) { remote.stat(it) != null })
        return false
    }

    private fun previousPath(target: String) =
        "${RemotePaths.parent(target)}/.nas-backup-old-${Sha256.of(target.toByteArray()).take(PART_HASH_CHARS)}"

    /** Whether the NAS file at [path] is proven to be the older version [own] and no other local file has its copy there. */
    private fun isOwnOlderCopy(remote: RemoteFs, path: String, own: OwnCopy): Boolean =
        own.isOnlyUser() && remote.stat(path)?.isDirectory == false && remoteHash(remote, path) == own.sha256

    private data class PartUpload(val path: String, val resumedFrom: Long, val sent: Long, val modifiedAtProblem: String?)

    private fun partPath(dir: String, id: String) = "$dir/.nas-backup-$id.part"

    private fun uploadPart(
        remote: RemoteFs,
        file: LocalFile,
        plan: TargetPlan,
        dir: String,
        local: Sha256.Result,
        progress: (Long, Long) -> Unit,
    ): PartUpload {
        val part = partPath(dir, plan.partId ?: local.hex.take(PART_HASH_CHARS))
        val offset = resumableOffset(remote, part, file, local.bytes)
        val sent = transfer(remote, file, part, offset, local.bytes, progress)
        verify(remote, part, local, checkHash = verifyRemoteHash || plan.expectedSha256 != null)
        return PartUpload(part, offset, sent, plan.modifiedAt?.let { setModifiedAt(remote, part, it) })
    }

    /** Returns why the time could not be set, or null. A refusal by [ProtectedRemoteFs] passes through and stops the upload. */
    private fun setModifiedAt(remote: RemoteFs, part: String, instant: Instant): String? = try {
        remote.setModifiedAt(part, instant)
        null
    } catch (e: RemoteFsException) {
        e.message ?: e.toString()
    } catch (e: UnsupportedOperationException) {
        e.message ?: e.toString()
    }

    private fun isSameContent(remote: RemoteFs, path: String, isDirectory: Boolean, size: Long, local: Sha256.Result) =
        !isDirectory && size == local.bytes && remoteHash(remote, path) == local.hex

    private fun alreadyPresent(remote: RemoteFs, plan: TargetPlan, file: LocalFile, path: String, local: Sha256.Result): UploadResult {
        recordIfDeduplicated(plan, file, local, path)
        try {
            removeOwnPart(remote, plan)
        } catch (_: IOException) {
            // The content is safe already; only a hidden leftover stays behind.
        }
        return UploadResult.AlreadyPresent(path, local.hex)
    }

    /** Removes what an earlier attempt left behind. Without a [TargetPlan.partId] a part is not known to be our own. */
    private fun removeOwnPart(remote: RemoteFs, plan: TargetPlan) {
        val part = partPath(RemotePaths.parent(plan.path), plan.partId ?: return)
        if (remote.stat(part)?.isDirectory == false) remote.delete(part)
    }

    private fun recordIfDeduplicated(plan: TargetPlan, file: LocalFile, local: Sha256.Result, path: String) {
        // Mirrored folders may later be replaced with other content, so only immutable photo/video paths are indexed.
        if (plan.dedupeByContent) index.record(local.hex, path, local.bytes, file.capturedAt.toEpochMilli())
    }

    private fun hashLocal(file: LocalFile): Sha256.Result = localIo(file) { file.open().use { Sha256.of(it) } }

    private fun remoteHash(remote: RemoteFs, path: String): String = remote.openRead(path).use { Sha256.of(it).hex }

    /** Returns the offset to resume from, or 0 when there is no consistent `.part` file (it is then overwritten). */
    private fun resumableOffset(remote: RemoteFs, part: String, file: LocalFile, size: Long): Long {
        val existing = remote.stat(part) ?: return 0
        val partSize = existing.size
        if (existing.isDirectory || partSize <= 0 || partSize > size) return 0
        // Compare the tail of the partial file with the local data; full content is verified after upload anyway.
        val window = minOf(partSize, RESUME_CHECK_BYTES).toInt()
        val start = partSize - window
        val remoteTail = remote.openRead(part, start).use { it.readExactly(window) }
        val localTail = localIo(file) { file.open().use { it.skipExactly(start); it.readExactly(window) } }
        return if (remoteTail != null && localTail != null && remoteTail.contentEquals(localTail)) partSize else 0
    }

    private fun transfer(
        remote: RemoteFs,
        file: LocalFile,
        part: String,
        offset: Long,
        size: Long,
        progress: (Long, Long) -> Unit,
    ): Long {
        var position = offset
        progress(position, size)
        // Wrapping the whole block also maps errors from closing the local stream; NAS errors pass through unchanged.
        localIo(file) {
            file.open().use { input ->
                input.skipExactly(offset)
                remote.openWrite(part, offset).use { out ->
                    val buffer = ByteArray(Sha256.BUFFER_SIZE)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (position + n > size) throw LocalFileException("${file.name} grew while uploading")
                        out.write(buffer, 0, n)
                        position += n
                        progress(position, size)
                    }
                }
            }
        }
        if (position != size) throw LocalFileException("${file.name} changed while uploading ($position of $size bytes)")
        return position - offset
    }

    private fun verify(remote: RemoteFs, part: String, local: Sha256.Result, checkHash: Boolean) {
        val remoteSize = remote.stat(part)?.size
        val ok = remoteSize == local.bytes && (!checkHash || remoteHash(remote, part) == local.hex)
        if (!ok) {
            remote.delete(part)
            throw VerificationFailedException("Uploaded data for $part does not match the local file")
        }
    }

    private inline fun <T> localIo(file: LocalFile, block: () -> T): T = try {
        block()
    } catch (e: LocalFileException) {
        throw e
    } catch (e: RemoteFsException) {
        throw e
    } catch (e: IOException) {
        throw LocalFileException("Cannot read ${file.name}: ${e.message}", e)
    } catch (e: SecurityException) {
        // Android: read permission revoked or the file is no longer accessible.
        throw LocalFileException("No access to ${file.name}: ${e.message}", e)
    }

    companion object {
        private const val PART_HASH_CHARS = 16
        private const val RESUME_CHECK_BYTES = 64L * 1024

        private fun InputStream.skipExactly(count: Long) {
            var remaining = count
            while (remaining > 0) {
                val skipped = skip(remaining)
                if (skipped > 0) {
                    remaining -= skipped
                } else if (read() >= 0) {
                    remaining--
                } else {
                    throw IOException("Unexpected end of stream while skipping")
                }
            }
        }

        /** Reads exactly [count] bytes, or returns null if the stream ends early. */
        private fun InputStream.readExactly(count: Int): ByteArray? {
            val buffer = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = read(buffer, read, count - read)
                if (n < 0) return null
                read += n
            }
            return buffer
        }
    }
}
