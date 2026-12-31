// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.util.Log
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.core.remote.ReadOnlyRemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import java.io.IOException
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException

/**
 * The backup that these records, all of one NAS path, prove to be there; null when none does or when they are of different
 * contents. The same conditions as in [io.github.dewitweb.nasbackup.app.data.BackupFileDao.backedUp].
 */
internal fun List<BackupFileEntity>.provenBackup(): BackupFileEntity? =
    filter { (it.status == BackupStatus.DONE || it.status == BackupStatus.PHONE_GONE) && it.lastError != IMPORT_UNSETTLED && it.remotePath != null }
        .takeIf { rows -> rows.distinctBy { it.sha256?.lowercase() }.size == 1 }?.first()?.takeIf { it.sha256 != null }

/** What the NAS tells about a file. */
sealed interface NasLookup {
    /** [embedded] is the capture date in the file; null when it has none. */
    data class Found(val size: Long, val modifiedAt: Long, val embedded: EmbeddedDate?) : NasLookup

    data class Missing(val obstacle: ShareObstacle) : NasLookup
}

/** Looks at files on the NAS for a proposal. */
fun interface ShareNasFiles {
    /**
     * An answer for each path of [files], which has the backup folder of each; a problem is an answer too. [progress] gets
     * the number of files that are done.
     */
    suspend fun read(files: Map<String, String?>, zone: ZoneId, progress: (done: Int) -> Unit): Map<String, NasLookup>
}

/**
 * [ShareNasFiles] over one own connection, read only. As for the gallery the NAS lock is not taken: a backup can hold it for
 * hours, and [ShareRunner] checks the content again. Can be cancelled, also while a file is read. A lost connection is made
 * again at most [MAX_LOSSES] times; one that cannot be made is not tried again, as a NAS can block the phone after a few
 * failed logins.
 */
class SftpShareNasFiles(private val sessions: NasSessionProvider, private val dates: NasEmbeddedDates = NasEmbeddedDates()) : ShareNasFiles {
    override suspend fun read(files: Map<String, String?>, zone: ZoneId, progress: (done: Int) -> Unit): Map<String, NasLookup> {
        val found = LinkedHashMap<String, NasLookup>()
        val left = ArrayDeque(files.keys)
        var lostAt: String? = null
        var losses = 0
        while (left.isNotEmpty()) {
            var connected = false
            try {
                sessions.useOwn { nas ->
                    connected = true
                    while (left.isNotEmpty()) {
                        currentCoroutineContext().ensureActive()
                        progress(found.size)
                        found[left.first()] = lookup(ReadOnlyRemoteFs(nas), left.first(), files[left.first()], zone)
                        left.removeFirst()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(ShareRunner.TAG, "Photos on the NAS not read: ${e.javaClass.simpleName}")
                if (!connected || ++losses > MAX_LOSSES) {
                    val problem = if (e.needsNasUser()) ShareObstacle.NAS_LOGIN else ShareObstacle.NAS_UNREACHABLE
                    left.associateWithTo(found) { NasLookup.Missing(problem) }
                    return found
                }
                // One file can be the reason; it does not stop the others.
                val at = left.firstOrNull()
                if (at != null && at == lostAt) found[left.removeFirst()] = NasLookup.Missing(ShareObstacle.UNREADABLE)
                lostAt = at.takeIf { it != lostAt }
            }
        }
        return found
    }

    /** Throws an [IOException] only when the connection was lost. */
    private suspend fun lookup(nas: RemoteFs, path: String, root: String?, zone: ZoneId): NasLookup {
        val job = currentCoroutineContext().job
        return try {
            val node = nas.lstat(path)
            if (node == null) {
                // Without its backup folder, e.g. on a disk that is not mounted, a file is not known to be gone.
                val mounted = root != null && nas.stat(root)?.isDirectory == true
                return NasLookup.Missing(if (mounted) ShareObstacle.NAS_GONE else ShareObstacle.UNREADABLE)
            }
            val size = node.size
            // A link could lead to a file outside the backup folder.
            if (node.type != RemoteNodeType.FILE || size == null) return NasLookup.Missing(ShareObstacle.UNREADABLE)
            NasLookup.Found(size, node.modifiedAt?.toEpochMilli() ?: 0, dates.read(nas, path, size, zone, StopCheck { job.isActive }))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is IOException && !isAlive(nas)) throw e
            Log.w(ShareRunner.TAG, "A photo on the NAS cannot be read: ${e.javaClass.simpleName}")
            NasLookup.Missing(ShareObstacle.UNREADABLE)
        }
    }

    private companion object {
        const val MAX_LOSSES = 3
    }
}
