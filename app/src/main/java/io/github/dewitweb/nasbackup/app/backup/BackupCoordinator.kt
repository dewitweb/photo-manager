// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import io.github.dewitweb.nasbackup.app.data.BackupFileDao
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.data.hasOlderCopy
import io.github.dewitweb.nasbackup.app.data.Move
import io.github.dewitweb.nasbackup.app.data.Settled
import io.github.dewitweb.nasbackup.app.data.settleMoves
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.source.ExclusionCarrier
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.core.backup.BackupItem
import io.github.dewitweb.nasbackup.core.backup.BackupListener
import io.github.dewitweb.nasbackup.core.backup.BackupRunner
import io.github.dewitweb.nasbackup.core.backup.ConflictPolicy
import io.github.dewitweb.nasbackup.core.backup.DateTargetStrategy
import io.github.dewitweb.nasbackup.core.backup.LocalFile
import io.github.dewitweb.nasbackup.core.backup.MirrorTargetStrategy
import io.github.dewitweb.nasbackup.core.backup.OwnCopy
import io.github.dewitweb.nasbackup.core.backup.ProtectedOriginalException
import io.github.dewitweb.nasbackup.core.backup.Relocator
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.RetryPolicy
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.backup.StopReason
import io.github.dewitweb.nasbackup.core.backup.TargetStrategy
import io.github.dewitweb.nasbackup.core.backup.UploadEngine
import io.github.dewitweb.nasbackup.core.backup.UploadIndex
import io.github.dewitweb.nasbackup.core.backup.UploadResult
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.ZoneId

/** Result of one backup run, used to decide what to tell the user and whether to retry. */
sealed interface BackupOutcome {
    data class NotConfigured(val problems: List<NasSettings.Problem>) : BackupOutcome

    /** Media permission missing: nothing could be scanned. */
    data object NoMediaPermission : BackupOutcome

    data class Finished(
        val uploaded: Int,
        val alreadyPresent: Int,
        val failed: Int,
        /** Chosen folders that could not be read (e.g. access revoked); their files were skipped. */
        val unreadableFolders: List<BackupFolder> = emptyList(),
        /** Photos/videos already on the NAS that were moved to the current folder layout. */
        val relocated: Int = 0,
        /** MediaStore did not answer: no photos/videos were backed up and none were found missing. */
        val mediaUnreadable: Boolean = false,
        /** The user's exclusions could not be read or kept up to date: from then on no photo or video was uploaded or marked. */
        val exclusionsUnreadable: Boolean = false,
        /** The part of [failed] that is still backed up in an earlier NAS folder only and could not be copied to the one set now. */
        val notCopied: Int = 0,
    ) : BackupOutcome

    /** NAS not reachable; [remaining] files are still pending and should be retried later. */
    data class Unreachable(val remaining: Int, val uploaded: Int) : BackupOutcome

    sealed interface NeedsUser : BackupOutcome {
        data object WrongPassword : NeedsUser
        data class UnknownHostKey(val fingerprint: String) : NeedsUser
        data class HostKeyChanged(val expected: String, val actual: String) : NeedsUser
    }
}

/** Progress for the notification / UI. */
fun interface BackupProgress {
    fun update(done: Int, total: Int, currentName: String?, bytesSent: Long, bytesTotal: Long)
}

/**
 * One complete backup run: scan sources → record changes → upload pending files → store results.
 * Files on the phone whose backup is in an earlier NAS folder are uploaded to the folder set now too. Until that succeeded
 * their record keeps the earlier copy, also after a failure or a stop, and the files in the earlier folder are never touched.
 * Android specifics (scanning, opening files, connecting) are injected so the whole flow is testable on the JVM.
 * Call from a background dispatcher: uploads and database updates during the run are blocking.
 */
class BackupCoordinator(
    private val dao: BackupFileDao,
    private val index: UploadIndex,
    private val scanMedia: (includeVideos: Boolean) -> List<ScannedFile>,
    /** Which known photos/videos a media scan could see ([MediaStoreScanner.scope]); only those can be found missing. */
    private val mediaScope: (includeVideos: Boolean) -> (BackupFileEntity) -> Boolean = { { true } },
    private val scanFolder: (BackupFolder) -> List<ScannedFile>,
    private val openFile: (BackupFileEntity) -> LocalFile,
    private val connector: (List<SftpConfig>) -> (() -> RemoteFs),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val retry: RetryPolicy = RetryPolicy(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Called after a backed-up file was moved on the NAS, so data tied to its path (e.g. locks) can follow. */
    private val onMoved: suspend (from: String, to: String) -> Unit = { _, _ -> },
    /** Shared with restoring, so a scan never drops or re-adds a restored photo while its backup record is written. */
    private val mediaScanLock: Mutex = Mutex(),
    /** Shared with the NAS check and NAS deletes, so they never see a NAS file half moved. */
    private val nasLock: Mutex = Mutex(),
    /** Called after a scan settled moved files (see [settleMoves]), for logging: a stop may skip it, so change no data here. */
    private val onSettled: suspend (Settled) -> Unit = {},
    /** Wraps automatic backup I/O with the current durable original restrictions, under [nasLock]. */
    private val guardRemote: (NasSettings, RemoteFs) -> RemoteFs = { _, remote -> remote },
    private val recordUpload: (NasSettings, String, String, Long, Long) -> Unit = { _, _, _, _, _ -> },
    private val moveUpload: (NasSettings, String, String) -> Unit = { _, _, _ -> },
    /** What the user left out of the backup, read again before each upload attempt; an [IOException] ends the photo uploads. */
    private val exclusions: suspend () -> MediaExclusions = { MediaExclusions() },
    /** Called with a media scan before it is applied; false when it may not be applied and no photo uploaded ([ExclusionCarrier.beforeScan]). */
    private val beforeMediaScan: suspend (List<ScannedFile>, (BackupFileEntity) -> Boolean) -> Boolean = { _, _ -> true },
    /** See [settleMoves]; only for the media scan. False also means that no photo is uploaded ([ExclusionCarrier.beforeMove]). */
    private val beforeMove: suspend (List<Move>) -> Boolean = { true },
    /** A file was put or moved in the photo folder on the NAS; not for content that was there already. */
    private val onPhotoFolderChanged: () -> Unit = {},
) {
    /** [held]: waiting files not to upload in this run (see [io.github.dewitweb.nasbackup.app.dbbackup.ImportReconciler.held]). */
    suspend fun run(
        settings: NasSettings,
        held: (BackupFileEntity) -> Boolean = { false },
        progress: BackupProgress = BackupProgress { _, _, _, _, _ -> },
    ): BackupOutcome {
        settings.problems().takeIf { it.isNotEmpty() }?.let { return BackupOutcome.NotConfigured(it) }

        // Only files this run found and may read are backed up: waiting rows outside the scan stay untouched.
        val seen = HashSet<String>()
        var mediaUnreadable = false
        var exclusionsUnreadable = false
        try {
            mediaScanLock.withLock {
                val scanned = scanMedia(settings.includeVideos)
                val covers = mediaScope(settings.includeVideos)
                if (beforeMediaScan(scanned, covers) && record(settings, MediaStoreScanner.SOURCE, scanned, covers, beforeMove)) {
                    scanned.mapTo(seen) { it.key }
                } else {
                    exclusionsUnreadable = true
                }
            }
        } catch (_: SecurityException) {
            return BackupOutcome.NoMediaPermission
        } catch (_: IOException) {
            mediaUnreadable = true
        }
        val unreadable = mutableListOf<BackupFolder>()
        for (folder in settings.folders) {
            try {
                val scanned = scanFolder(folder)
                record(settings, folder.source, scanned, { true })
                scanned.mapTo(seen) { it.key }
            } catch (_: SecurityException) {
                unreadable += folder
            } catch (_: IOException) {
                unreadable += folder
            }
        }

        val mediaStrategy = mediaStrategy(settings)
        val strategies = buildMap<String, TargetStrategy> {
            put(MediaStoreScanner.SOURCE, mediaStrategy)
            settings.folders.forEach { put(it.source, MirrorTargetStrategy(settings.folderBaseDir, it.name)) }
        }
        // The rows and their evidence stay as they are: an exclusion only keeps a file out of the uploads, also out of the
        // copies to another NAS folder. Exclusions are only about photos and videos, so extra folders are backed up also
        // when they cannot be read.
        suspend fun leftOut(row: BackupFileEntity): Boolean {
            if (row.source != MediaStoreScanner.SOURCE) return false
            if (!exclusionsUnreadable) {
                try {
                    return exclusions().excludes(row)
                } catch (_: IOException) {
                    exclusionsUnreadable = true
                }
            }
            return true
        }
        val unfinished = dao.pending().filter { it.key in seen && it.source in strategies && !held(it) }
        val waiting = unfinished.mapTo(HashSet()) { it.key }
        val elsewhere = strategies.keys.flatMap { dao.done(it) }
            .filter { it.key in seen && it.key !in waiting && !it.isInNasRoot(settings) && !held(it) }
            .sortedByDescending { it.capturedAt }
        val rules = try {
            exclusions()
        } catch (_: IOException) {
            exclusionsUnreadable = true
            MediaExclusions()
        }
        val wanted = { row: BackupFileEntity -> row.source != MediaStoreScanner.SOURCE || !exclusionsUnreadable && !rules.excludes(row) }
        val pending = unfinished.filter(wanted)
        val copies = elsewhere.filter(wanted)
        val rowByKey = (pending + copies).associateBy { it.key }
        fun item(entity: BackupFileEntity): BackupItem {
            val file = openFile(entity)
            return BackupItem(file, strategies.getValue(entity.source).plan(file))
        }
        // The earlier NAS path per key, as it was when this run started.
        val earlier = copies.associate { it.key to it.remotePath!! }
        // A copy never replaces a file: what is at its new path may be another file or edited on the NAS, without a record.
        val items = pending.map { replacingOwnCopy(it, item(it)) } + copies.map(::item)

        var done = 0
        val listener = object : BackupListener {
            override fun onItemStarted(item: BackupItem, index: Int, total: Int) =
                progress.update(index, total, item.file.name, 0, item.file.size)

            override fun onProgress(item: BackupItem, sent: Long, total: Long) =
                progress.update(done, items.size, item.file.name, sent, total)

            override fun onItemFinished(item: BackupItem, result: UploadResult) {
                done++
                if (result is UploadResult.Uploaded && settings.isInNasRoot(MediaStoreScanner.SOURCE, result.remotePath)) onPhotoFolderChanged()
                if (result is UploadResult.Uploaded) result.managedModifiedAt?.let {
                    recordUpload(settings, result.remotePath, result.sha256, item.file.size, it)
                }
                val from = earlier[item.file.id]
                if (from == null) dao.markDone(item.file.id, result.sha256, result.remotePath, clock())
                else dao.markCopied(item.file.id, from, result.sha256, result.remotePath, clock())
                progress.update(done, items.size, null, 0, 0)
            }

            override fun onItemFailed(item: BackupItem, error: Exception, willRetry: Boolean) {
                if (!willRetry) {
                    done++
                    // A failed copy is reported in the outcome: its record still has the earlier copy.
                    if (item.file.id !in earlier) dao.markFailed(item.file.id, error.message ?: error.javaClass.simpleName)
                }
            }

            override fun onItemSkipped(item: BackupItem) {
                done++
                progress.update(done, items.size, null, 0, 0)
            }
        }

        val runner = BackupRunner({ guardedConnect(settings) }, UploadEngine(CurrentFolderIndex(index, settings)), retry)
        val report = nasLock.withLock {
            runner.run(items, listener) { item -> leftOut(rowByKey.getValue(item.file.id)) }
        }

        return when (val stop = report.stopReason) {
            null -> BackupOutcome.Finished(
                report.uploaded.size, report.alreadyPresent.size, report.failed.size, unreadable,
                relocated = relocateMedia(settings, mediaStrategy), mediaUnreadable = mediaUnreadable,
                exclusionsUnreadable = exclusionsUnreadable,
                notCopied = notCopied(report.failed.mapNotNull { (item, _) -> rowByKey[item.file.id]?.takeIf { it.key in earlier } }),
            )
            is StopReason.Unreachable -> BackupOutcome.Unreachable(report.notProcessed.size, report.uploaded.size)
            is StopReason.NeedsUser -> when (val e = stop.error) {
                is UnknownHostKeyException -> BackupOutcome.NeedsUser.UnknownHostKey(e.fingerprint)
                is HostKeyMismatchException -> BackupOutcome.NeedsUser.HostKeyChanged(e.expected, e.actual)
                is AuthenticationFailedException -> BackupOutcome.NeedsUser.WrongPassword
                else -> BackupOutcome.NeedsUser.WrongPassword
            }
        }
    }

    /**
     * A changed file from a chosen folder replaces its own older copy, where that was stored, also as "name (1)". Its record
     * must still fit the name of the file and no other file may have its copy there; else both files are kept.
     */
    private fun replacingOwnCopy(row: BackupFileEntity, item: BackupItem): BackupItem {
        val path = row.remotePath
        val sha = row.sha256
        if (row.source == MediaStoreScanner.SOURCE || !row.hasOlderCopy || path == null || sha == null ||
            !RemotePaths.isConflictVariant(item.plan.path, path)
        ) return item
        val own = OwnCopy(path, sha) { dao.isOnlyAt(path, row.key) }
        return item.copy(plan = item.plan.copy(conflictPolicy = ConflictPolicy.REPLACE, ownCopy = own))
    }

    /**
     * How many of the [failed] copies to another NAS folder the next run tries again: not a file that meanwhile changed on
     * the phone, is gone from it or was excluded. While the exclusions cannot be read none counts as excluded.
     */
    private suspend fun notCopied(failed: List<BackupFileEntity>): Int {
        if (failed.isEmpty()) return 0
        val rules = try {
            exclusions()
        } catch (_: IOException) {
            MediaExclusions()
        }
        return failed.count { row ->
            !rules.excludes(row) && dao.get(row.key)?.let { it.status == BackupStatus.DONE && it.remotePath == row.remotePath } == true
        }
    }

    /** False when [beforeMove] could not do its work: the scan is applied then, but the moved files are not settled. */
    private suspend fun record(
        settings: NasSettings, source: String, scanned: List<ScannedFile>, covers: (BackupFileEntity) -> Boolean,
        beforeMove: suspend (List<Move>) -> Boolean = { true },
    ): Boolean {
        val inNasRoot = { e: BackupFileEntity -> e.isInNasRoot(settings) }
        dao.applyScan(source, scanned, covers, inNasRoot)
        val settled = dao.settleMoves(source, scanned.mapTo(HashSet()) { it.key }, covers, inNasRoot, beforeMove) { e -> openFile(e).open().use { Sha256.of(it).hex } }
        if (settled != Settled()) onSettled(settled)
        return !settled.blocked
    }

    /** Known content counts as present only in the photo folder set now, never in an earlier one. */
    private class CurrentFolderIndex(private val index: UploadIndex, private val settings: NasSettings) : UploadIndex by index {
        override fun findPath(sha256: String): String? = index.findPath(sha256)?.takeIf(::isCurrent)

        override fun candidates(sha256: String): List<String> = index.candidates(sha256).filter(::isCurrent)

        private fun isCurrent(path: String) = settings.isInNasRoot(MediaStoreScanner.SOURCE, path)
    }

    private fun mediaStrategy(settings: NasSettings): TargetStrategy {
        val byDate = DateTargetStrategy(settings.photoBaseDir, zone)
        if (settings.photoFolderPerApp) return byDate
        return TargetStrategy { file -> byDate.plan(object : LocalFile by file { override val category: String? get() = null }) }
    }

    /**
     * Moves photos/videos already on the NAS whose folder no longer matches the current layout (e.g. after turning
     * "folder per app" on), then removes the emptied old folders. Only files under the photo folder are touched and
     * nothing is overwritten. Only the category part of the path changes: a file keeps its year/month folder, and a file
     * without one is not moved (the phone's date may be wrong, e.g. for a restored photo). A file that is not found stays
     * where it was recorded; the NAS check decides whether it is missing.
     * Best effort: on connection problems it stops and continues in the next run. A stop takes effect between two files,
     * so a moved file, its record and its lock always stay together. Returns the number of moved files.
     */
    private suspend fun relocateMedia(settings: NasSettings, strategy: TargetStrategy): Int = nasLock.withLock {
        val base = RemotePaths.normalizeBaseDir(settings.photoBaseDir)
        // Identical photos share one NAS file (content dedupe): decide per NAS file, not per phone file.
        val moves = dao.done(MediaStoreScanner.SOURCE)
            .filter { it.remotePath?.startsWith("$base/") == true }
            .groupBy { it.remotePath!! }
            .mapNotNull { (from, sharing) ->
                val owners = sharing.sortedBy { it.key }
                val targets = owners.map { keepMonth(strategy.plan(openFile(it)).path, from) ?: return@mapNotNull null }
                // Already in a folder that fits one of the phone files: leave it there.
                if (targets.any { RemotePaths.parent(it) == RemotePaths.parent(from) }) null else Triple(owners, from, targets.first())
            }
        if (moves.isEmpty()) return@withLock 0

        val relocator = Relocator()
        val emptied = linkedSetOf<String>()
        var moved = 0
        try {
            guardedConnect(settings).use { remote ->
                for ((owners, from, to) in moves) {
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        val target = try {
                            relocator.move(remote, from, to)
                        } catch (_: ProtectedOriginalException) {
                            null
                        } ?: return@withContext null
                        onPhotoFolderChanged()
                        dao.moveRemotePath(from, target)
                        moveUpload(settings, from, target)
                        onMoved(from, target)
                        // The size the index already has is that of the upload; the phone may report another one.
                        owners.first().sha256?.let { index.record(it, target, dao.indexedSize(it) ?: owners.first().size, owners.first().capturedAt) }
                        target
                    } ?: continue
                    emptied += RemotePaths.parent(from)
                    moved++
                }
                emptied.forEach {
                    try {
                        relocator.removeEmptyDirs(remote, it, base)
                    } catch (_: ProtectedOriginalException) {
                        // A protected descendant prevents automatic removal of this folder.
                    }
                }
            }
        } catch (_: IOException) {
            // NAS unreachable or a move failed: what was moved is recorded; the rest is retried next run.
        }
        moved
    }

    private fun guardedConnect(settings: NasSettings): RemoteFs {
        val remote = connector(settings.sftpConfigs())()
        return try {
            guardRemote(settings, remote)
        } catch (e: Exception) {
            runCatching { remote.close() }
            throw e
        }
    }

    /** [planned] (`.../yyyy/MM/<name>`) with the year/month folder of [current]; null when [current] has none. */
    private fun keepMonth(planned: String, current: String): String? {
        val month = MONTH_FOLDER.find(current)?.groupValues?.get(1) ?: return null
        val categoryDir = RemotePaths.parent(RemotePaths.parent(RemotePaths.parent(planned)))
        return "$categoryDir/$month/${planned.substringAfterLast('/')}"
    }

    private companion object {
        val MONTH_FOLDER = Regex("""/(\d{4}/\d{2})/[^/]+$""")
    }
}
