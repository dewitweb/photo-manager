// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import android.database.SQLException
import io.github.dewitweb.nasbackup.app.backup.BackupOutcome
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.UnmatchedExclusion
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import io.github.dewitweb.nasbackup.app.update.OperationGate
import io.github.dewitweb.nasbackup.app.update.UpdatePendingException
import java.io.IOException

/** One NAS and photo folder, as a hash: the pinned host key (or else the first address) and the normalized folder. */
object NasIdentity {
    fun of(settings: NasSettings): String {
        val host = settings.hostKeyFingerprint ?: settings.addresses.firstOrNull()?.host?.lowercase().orEmpty()
        val dir = runCatching { RemotePaths.normalizeBaseDir(settings.photoBaseDir) }.getOrDefault(settings.photoBaseDir.trim())
        return Sha256.of("$host|$dir".toByteArray(Charsets.UTF_8))
    }
}

/** Whether a restore must be offered before the first upload to a NAS. */
sealed interface RestoreGate {
    /** The user chose (or the NAS had no backups): uploads may start. */
    data object Decided : RestoreGate

    /** Backups were found: no uploads until the user chooses. */
    data class Found(val snapshots: List<SnapshotEntry>) : RestoreGate

    /** The backups could not be listed: unknown, so no uploads until a retry finds out. Never counts as a choice. */
    data class Failed(val error: IOException) : RestoreGate {
        /** Wrong password or host key: the user must fix the settings or confirm the key, as for a backup. Else null. */
        val outcome: BackupOutcome.NeedsUser?
            get() = when (error) {
                is AuthenticationFailedException -> BackupOutcome.NeedsUser.WrongPassword
                is UnknownHostKeyException -> BackupOutcome.NeedsUser.UnknownHostKey(error.fingerprint)
                is HostKeyMismatchException -> BackupOutcome.NeedsUser.HostKeyChanged(error.expected, error.actual)
                else -> null
            }

        val needsUser: Boolean get() = outcome != null
    }
}

sealed interface DbBackupResult {
    data object Published : DbBackupResult

    /** The user has not chosen yet whether to restore a backup from this NAS. */
    data object NotDecided : DbBackupResult
    data class Failed(val error: Exception) : DbBackupResult
}

/**
 * Database backups on the NAS: making them, finding them when connecting, and restoring one. Backups and restores run
 * under [runLock], which the backup worker holds for its whole run, so they never overlap with a backup, a NAS move or
 * each other. Lock order: [runLock], then the media scan lock (in [ImportReconciler]); no lock is held while waiting
 * for [runLock].
 */
class DbBackupService(
    private val database: BackupDatabase,
    private val settings: SettingsRepository,
    private val connector: (List<SftpConfig>) -> (() -> RemoteFs),
    private val creator: SnapshotCreator,
    /** Private folder for downloaded backups; a restored backup stays there as evidence. */
    private val importDir: File,
    private val openCopy: (File) -> BackupDatabase,
    val reconciler: ImportReconciler,
    val runLock: Mutex = Mutex(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Keeps an app update from being installed during a restore; see [OperationGate]. */
    private val operations: OperationGate? = null,
) {
    /** Whether the user chose for this NAS and folder (or it had no backups); stored in the settings, per [NasIdentity]. */
    suspend fun isDecided(settings: NasSettings): Boolean = NasIdentity.of(settings) in this.settings.restoreDecided.first()

    suspend fun decide(settings: NasSettings) = this.settings.addRestoreDecided(NasIdentity.of(settings))

    /**
     * Before the first upload to a NAS: looks for backups there. A NAS without backups is remembered as decided, and so
     * is one with a backup this installation made itself ([SnapshotManifest.origin]): it can only have published one
     * after the user chose for that folder, so its database belongs there (e.g. the host key was confirmed again).
     * Rows in the database are no proof: restored and imported files are recorded as backed up too.
     */
    suspend fun gate(settings: NasSettings): RestoreGate {
        if (isDecided(settings)) return RestoreGate.Decided
        val snapshots = try {
            list(settings)
        } catch (e: IOException) {
            return RestoreGate.Failed(e)
        }
        val installId = this.settings.installId()
        if (snapshots.isNotEmpty() && snapshots.none { it.manifest?.origin == installId }) return RestoreGate.Found(snapshots)
        decide(settings)
        return RestoreGate.Decided
    }

    suspend fun list(settings: NasSettings): List<SnapshotEntry> = withContext(io) {
        connector(settings.sftpConfigs())().use { SnapshotStore(settings.photoBaseDir).list(it) }
    }

    suspend fun backupNow(settings: NasSettings): DbBackupResult = runLock.withLock { backupLocked(settings) }

    /** At most once a day; only call with [runLock] held. Null when not due. */
    suspend fun backupIfDueLocked(settings: NasSettings): DbBackupResult? {
        if (!settings.dbBackupEnabled || !isDecided(settings)) return null
        val last = this.settings.dbBackupStatus.first().lastSuccessAt
        if (last != null && clock() - last in 0 until INTERVAL_MS) return null
        return backupLocked(settings)
    }

    private suspend fun backupLocked(settings: NasSettings): DbBackupResult {
        if (!isDecided(settings)) return DbBackupResult.NotDecided
        return try {
            withContext(io) {
                try {
                    val snapshot = creator.create(this@DbBackupService.settings.installId())
                    connector(settings.sftpConfigs())().use { SnapshotStore(settings.photoBaseDir).publish(it, snapshot) }
                } finally {
                    creator.cleanupFiles()
                }
            }
            this.settings.recordDbBackupSuccess(clock())
            DbBackupResult.Published
        } catch (e: IOException) {
            failed(e)
        } catch (e: SQLException) {
            failed(e)
        }
    }

    private suspend fun failed(e: Exception): DbBackupResult {
        settings.recordDbBackupFailure(clock(), e.message ?: e.javaClass.simpleName)
        return DbBackupResult.Failed(e)
    }

    /**
     * Restores [entry]: downloads and checks it, migrates a private copy, adds its rows to the live database (which is
     * never replaced) and compares them with this phone. Nothing is transferred: restores and new backups are offered.
     * Throws on any problem; then the live database is unchanged.
     */
    suspend fun restore(settings: NasSettings, entry: SnapshotEntry): Pair<ImportResult, ReconcileResult> {
        val ticket = operations?.let { it.tryEnter() ?: throw UpdatePendingException() }
        return try {
            runLock.withLock { restoreLocked(settings, entry) }
        } finally {
            ticket?.close()
        }
    }

    private suspend fun restoreLocked(settings: NasSettings, entry: SnapshotEntry): Pair<ImportResult, ReconcileResult> {
        val importer = DbImporter(database)
        val (rows, present) = withContext(io) {
            if (!importDir.isDirectory && !importDir.mkdirs()) throw IOException("Cannot create ${importDir.name}")
            importDir.listFiles()?.filter { it.name.endsWith(".part") && SnapshotNames.LOCAL_FILE.matches(it.name) }?.forEach { it.delete() }
            val target = File(importDir, SnapshotNames.db(entry.base))
            connector(settings.sftpConfigs())().use { remote ->
                SnapshotStore(settings.photoBaseDir).download(remote, entry, target)
                val info = SnapshotValidator.validate(target)
                if (info.version != entry.manifest?.schemaVersion) throw InvalidSnapshotException("Version differs from its manifest")
                val rows = readMigrated(importer, target)
                rows to NasPresence.check(remote, RemotePaths.normalizeBaseDir(settings.photoBaseDir), importer.nasChecks(rows, settings.photoBaseDir))
            }
        }
        val result = importer.merge(rows, settings.photoBaseDir, present)
        decide(settings)
        return result to reconciler.reconcile(settings.includeVideos)
    }

    private suspend fun readMigrated(importer: DbImporter, file: File): ImportedRows {
        val copy = openCopy(file)
        try {
            return importer.read(copy)
        } catch (e: IllegalStateException) {
            throw InvalidSnapshotException("Cannot open the database backup: ${e.message}")
        } catch (e: IllegalArgumentException) {
            throw InvalidSnapshotException("Unexpected value in the database backup")
        } catch (e: SQLException) {
            throw InvalidSnapshotException("Cannot read the database backup: ${e.message}")
        } finally {
            copy.close()
        }
    }

    /** Compares imported rows with this phone again; only call with [runLock] held. */
    suspend fun reconcileLocked(settings: NasSettings): ReconcileResult = reconciler.reconcile(settings.includeVideos)

    suspend fun reconcile(settings: NasSettings): ReconcileResult = runLock.withLock { reconcileLocked(settings) }

    /** After a scan: compares imported rows again unless a backup or restore runs, which does so itself. */
    suspend fun reconcileIfIdle(settings: NasSettings): ReconcileResult? {
        if (!runLock.tryLock()) return null
        try {
            return reconcileLocked(settings)
        } finally {
            runLock.unlock()
        }
    }

    /** The user's choice to compare also files from storage not shown now; see [ImportReconciler.reconcile]. */
    suspend fun compareAnyStorage(settings: NasSettings): ReconcileResult =
        runLock.withLock { reconciler.reconcile(settings.includeVideos, anyStorage = true) }

    fun unmatchedFlow(): Flow<List<UnmatchedExclusion>> = database.imports().unmatchedFlow()

    fun unsettledCount(): Flow<Int> = database.imports().unsettledCount()

    suspend fun held(compared: Set<String>): (BackupFileEntity) -> Boolean = reconciler.held(compared)

    companion object {
        const val INTERVAL_MS = 24L * 60 * 60 * 1000
    }
}
