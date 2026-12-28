// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.core.backup.UploadIndex
import io.github.dewitweb.nasbackup.core.media.FileNameDates
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.restore.RemoteFileNotFoundException
import io.github.dewitweb.nasbackup.core.restore.RestoreEngine
import io.github.dewitweb.nasbackup.core.restore.RestoreResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException

enum class RestoreOutcome { RESTORED, ALREADY_ON_PHONE }

/**
 * Restores one NAS photo/video into its original phone folder ([PhoneFolders]) unless the phone already has it.
 * The file stays invisible until it is complete and verified; on failure the unfinished item is removed.
 * A restored file is recorded in the backup's content [index] before it becomes visible, so the next backup recognizes it
 * instead of uploading it again, and is recorded as backed up ([recordBackedUp]). When the phone has no DATE_TAKEN for it,
 * the known capture date (or else the date in its name or NAS folder) is set, so it keeps its place in the timeline.
 * Blocking; run on an I/O thread.
 */
class PhoneRestorer(
    private val phone: PhoneMediaStore,
    private val baseDir: String,
    /** Content URIs of phone files whose backup is at the given NAS path. */
    private val backedUpUris: suspend (remotePath: String) -> List<String>,
    private val index: UploadIndex,
    private val engine: RestoreEngine = RestoreEngine(),
    /** Capture date known for the content (by SHA-256) or else for the NAS file at the path; never a guess. */
    private val knownCapturedAt: suspend (sha256: String, remotePath: String) -> Long? = { _, _ -> null },
    private val recordBackedUp: suspend (BackupFileEntity) -> Unit = {},
    /** Shared with the backup scan, so a scan never sees the restored file without its backup record. */
    private val mediaScanLock: Mutex = Mutex(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val warn: (String) -> Unit = {},
) {
    suspend fun restore(remote: RemoteFs, path: String, progress: (received: Long, total: Long) -> Unit = { _, _ -> }): RestoreOutcome {
        val entry = remote.stat(path)?.takeUnless { it.isDirectory } ?: throw RemoteFileNotFoundException(path)
        val kind = MediaTypes.kindOf(entry.name) ?: throw IllegalArgumentException("Not a photo or video: $path")
        val folder = PhoneFolders.forNasPath(baseDir, path, kind)
        if (isOnPhone(path, folder, entry.name, entry.size)) return RestoreOutcome.ALREADY_ON_PHONE

        val target = phone.pending(folder, entry.name, kind)
        val result = try {
            engine.restore(remote, path, target, commit = false, progress = progress)
        } catch (e: CancellationException) {
            // Stopped on purpose: keep the pending data so the next run resumes it.
            throw e
        } catch (e: Exception) {
            runCatching { target.discard() }
            throw e
        }
        val known = knownCapturedAt(result.sha256, path)
        // Recorded before the file becomes visible: after a crash the next backup still finds it and does not upload it again.
        index.record(result.sha256, path, entry.size, known)
        mediaScanLock.withLock {
            try {
                target.commit()
            } catch (e: Exception) {
                runCatching { target.discard() }
                throw e
            }
            try {
                fillDateTaken(target.contentUri, known ?: FileNameDates.parse(entry.name, zone) ?: FileNameDates.parseMonthFolder(path, zone))
                recordRestored(target.id, path, entry.size, result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The file is restored; without its record the next backup recognizes it by content and marks it done.
                warn("Cannot record restored $path: $e")
            }
        }
        return RestoreOutcome.RESTORED
    }

    /** Sets [date] as DATE_TAKEN only when the phone has none (it never replaces a date from the file itself). */
    private fun fillDateTaken(uri: String, date: Long?) {
        if (date == null || (phone.dateTaken(uri) ?: 0) > 0) return
        phone.setDateTaken(uri, date)
        if (phone.dateTaken(uri) != date) warn("DATE_TAKEN of $uri was not kept")
    }

    /** Records the restored item as a backed-up copy of [path], with the same values the next scan reports for it. */
    private suspend fun recordRestored(id: Long, path: String, size: Long, result: RestoreResult) {
        val scanned = phone.scanOne(id)
        if (scanned == null || scanned.size != size) {
            warn("Restored $path is not on the phone as expected (${scanned?.size} of $size bytes)")
            return
        }
        recordBackedUp(
            BackupFileEntity(
                key = scanned.key, source = scanned.source, uri = scanned.uri, name = scanned.name, relativePath = scanned.relativePath,
                size = scanned.size, modifiedAt = scanned.modifiedAt, capturedAt = scanned.capturedAt,
                status = BackupStatus.DONE, sha256 = result.sha256, remotePath = path, attempts = 0, backedUpAt = clock(),
            ),
        )
    }

    /** The backed-up original still exists with this size, or the target folder already has a file with this name and size. */
    private suspend fun isOnPhone(path: String, folder: String, name: String, size: Long): Boolean =
        backedUpUris(path).any { phone.exists(it, size) } || phone.hasFile(folder, name, size)
}
