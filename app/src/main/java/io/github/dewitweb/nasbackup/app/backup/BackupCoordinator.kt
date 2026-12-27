package io.github.dewitweb.nasbackup.app.backup

import io.github.dewitweb.nasbackup.app.data.BackupFileDao
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.core.backup.BackupItem
import io.github.dewitweb.nasbackup.core.backup.BackupListener
import io.github.dewitweb.nasbackup.core.backup.BackupRunner
import io.github.dewitweb.nasbackup.core.backup.DateTargetStrategy
import io.github.dewitweb.nasbackup.core.backup.LocalFile
import io.github.dewitweb.nasbackup.core.backup.MirrorTargetStrategy
import io.github.dewitweb.nasbackup.core.backup.RetryPolicy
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
 * Android specifics (scanning, opening files, connecting) are injected so the whole flow is testable on the JVM.
 * Call from a background dispatcher: uploads and database updates during the run are blocking.
 */
class BackupCoordinator(
    private val dao: BackupFileDao,
    private val index: UploadIndex,
    private val scanMedia: (includeVideos: Boolean) -> List<ScannedFile>,
    private val scanFolder: (BackupFolder) -> List<ScannedFile>,
    private val openFile: (BackupFileEntity) -> LocalFile,
    private val connector: (List<SftpConfig>) -> (() -> RemoteFs),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val retry: RetryPolicy = RetryPolicy(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun run(settings: NasSettings, progress: BackupProgress = BackupProgress { _, _, _, _, _ -> }): BackupOutcome {
        settings.problems().takeIf { it.isNotEmpty() }?.let { return BackupOutcome.NotConfigured(it) }

        try {
            dao.applyScan(MediaStoreScanner.SOURCE, scanMedia(settings.includeVideos))
        } catch (_: SecurityException) {
            return BackupOutcome.NoMediaPermission
        }
        val unreadable = mutableListOf<BackupFolder>()
        for (folder in settings.folders) {
            try {
                dao.applyScan(folder.source, scanFolder(folder))
            } catch (_: SecurityException) {
                unreadable += folder
            }
        }

        val strategies = buildMap<String, TargetStrategy> {
            put(MediaStoreScanner.SOURCE, DateTargetStrategy(settings.photoBaseDir, zone))
            settings.folders.forEach { put(it.source, MirrorTargetStrategy(settings.folderBaseDir, it.name)) }
        }
        val pending = dao.pending().filter { it.source in strategies && settings.folders.none { f -> f.source == it.source && f in unreadable } }
        val items = pending.map { entity ->
            val file = openFile(entity)
            BackupItem(file, strategies.getValue(entity.source).plan(file))
        }

        var done = 0
        val listener = object : BackupListener {
            override fun onItemStarted(item: BackupItem, index: Int, total: Int) =
                progress.update(index, total, item.file.name, 0, item.file.size)

            override fun onProgress(item: BackupItem, sent: Long, total: Long) =
                progress.update(done, items.size, item.file.name, sent, total)

            override fun onItemFinished(item: BackupItem, result: UploadResult) {
                done++
                dao.markDone(item.file.id, result.sha256, result.remotePath, clock())
                progress.update(done, items.size, null, 0, 0)
            }

            override fun onItemFailed(item: BackupItem, error: Exception, willRetry: Boolean) {
                if (!willRetry) {
                    done++
                    dao.markFailed(item.file.id, error.message ?: error.javaClass.simpleName)
                }
            }
        }

        val runner = BackupRunner(connector(settings.sftpConfigs()), UploadEngine(index), retry)
        val report = runner.run(items, listener)

        return when (val stop = report.stopReason) {
            null -> BackupOutcome.Finished(report.uploaded.size, report.alreadyPresent.size, report.failed.size, unreadable)
            is StopReason.Unreachable -> BackupOutcome.Unreachable(report.notProcessed.size, report.uploaded.size)
            is StopReason.NeedsUser -> when (val e = stop.error) {
                is UnknownHostKeyException -> BackupOutcome.NeedsUser.UnknownHostKey(e.fingerprint)
                is HostKeyMismatchException -> BackupOutcome.NeedsUser.HostKeyChanged(e.expected, e.actual)
                is AuthenticationFailedException -> BackupOutcome.NeedsUser.WrongPassword
                else -> BackupOutcome.NeedsUser.WrongPassword
            }
        }
    }
}
