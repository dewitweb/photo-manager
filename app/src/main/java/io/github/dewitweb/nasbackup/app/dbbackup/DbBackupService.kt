// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import android.database.SQLException
import io.github.dewitweb.nasbackup.app.backup.BackupOutcome
import io.github.dewitweb.nasbackup.app.backup.hasScope
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.UnmatchedExclusion
import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.FolderGrants
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Instant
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

    /** No backups, or only this installation's own, but the choice could not be saved: no uploads, and the question comes back. */
    data class NotSaved(val error: IOException) : RestoreGate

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
    /** The database backup was published, with the settings when [NasSettings.configBackupEnabled]. */
    data object Published : DbBackupResult

    /** The database backup was published, but the settings could not be saved with it. */
    data class PublishedWithoutConfig(val error: Exception) : DbBackupResult

    /** Only the settings were saved: the database backup is off. Never a database backup. */
    data object ConfigPublished : DbBackupResult

    /** Only the settings were to be saved (database backup off), and that failed. */
    data class ConfigFailed(val error: Exception) : DbBackupResult

    /** The user has not chosen yet whether to restore a backup from this NAS. */
    data object NotDecided : DbBackupResult

    /** Database and settings backup are both off: nothing was saved and the NAS was not contacted. */
    data object Disabled : DbBackupResult

    /** The NAS settings are not complete: nothing was saved and the NAS was not contacted. */
    data object NotConfigured : DbBackupResult
    data class Failed(val error: Exception) : DbBackupResult
}

/** What restoring saved settings changed; see [DbBackupService.importConfig]. */
data class ConfigImportResult(
    /** The password or confirmed host key was removed because the NAS account changed. */
    val accountCleared: Boolean,
    /** Folder names that wait for the user to pick a folder on this phone. */
    val pendingFolders: List<String>,
    /** The new app language, or null when it did not change. */
    val language: AppLanguage?,
    /** The new language could not be stored yet; it is tried again at the next start. */
    val languageFailed: Boolean,
)

/** A backup or restore kept running too long; the saved settings were not restored. */
class ConfigImportBusyException : IOException("A backup is running")

/**
 * What a database restore did, and the [settings] it used; see [DbBackupService.restore]. With a [compareError] the database
 * is restored but not (completely) compared with this phone, and [reconciled] says nothing: the next backup compares again.
 */
data class DbRestoreResult(
    val imported: ImportResult,
    val reconciled: ReconcileResult,
    val settings: NasSettings,
    val compareError: Exception? = null,
)

/** The database was restored, but that the user chose for this NAS could not be saved: the choice must be made again. */
class RestoreChoiceNotSavedException(cause: IOException) : IOException(cause.message ?: cause.javaClass.simpleName, cause)

/** The NAS, account or a NAS folder changed after the database backups were listed; nothing was restored. */
class RestoreTargetChangedException : IOException("The NAS settings were changed meanwhile")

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
    /** The app language, saved with the settings. */
    private val language: () -> AppLanguage = { AppLanguage.NL },
    /** Stores a restored app language at once (blocking); false when that failed. Null: it stays pending until the next start. */
    private val saveLanguage: ((AppLanguage) -> Boolean)? = null,
    /** This app's read access to phone folders: what restored settings replace is given back once unused. */
    private val grants: FolderGrants = FolderGrants(settings),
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
        try {
            val installId = this.settings.installId()
            if (snapshots.isNotEmpty() && snapshots.none { it.manifest?.origin == installId }) return RestoreGate.Found(snapshots)
            decide(settings)
        } catch (e: IOException) {
            return RestoreGate.NotSaved(e)
        }
        return RestoreGate.Decided
    }

    suspend fun list(settings: NasSettings): List<SnapshotEntry> = withContext(io) {
        connector(settings.sftpConfigs())().use { SnapshotStore(settings.photoBaseDir).list(it) }
    }

    /** Waits for a running backup, then uses the settings as they are at that time; returns them with the result. */
    suspend fun backupNow(): Pair<DbBackupResult, NasSettings> = runLock.withLock {
        val current = settings.current()
        val result = if (current.problems().isEmpty()) backupLocked(current) else DbBackupResult.NotConfigured
        result to current
    }

    /**
     * At most once a day; only call with [runLock] held. Null when not due. With the database backup on, the settings go
     * with it; with only the settings backup on, they are saved alone, due by their own last success.
     */
    suspend fun backupIfDueLocked(settings: NasSettings): DbBackupResult? {
        val status = when {
            settings.dbBackupEnabled -> this.settings.dbBackupStatus
            settings.configBackupEnabled -> this.settings.configBackupStatus
            else -> return null
        }
        if (!isDecided(settings)) return null
        val last = status.first().lastSuccessAt
        if (last != null && clock() - last in 0 until INTERVAL_MS) return null
        return backupLocked(settings)
    }

    /**
     * The database backup, with the settings when they are backed up too. With the database backup off but the settings
     * backup on, only the settings ([configOnlyLocked]). With both off nothing: [DbBackupResult.Disabled], no connection.
     */
    private suspend fun backupLocked(settings: NasSettings): DbBackupResult {
        if (!settings.dbBackupEnabled && !settings.configBackupEnabled) return DbBackupResult.Disabled
        if (!isDecided(settings)) return DbBackupResult.NotDecided
        if (!settings.dbBackupEnabled && settings.configBackupEnabled) return configOnlyLocked(settings)
        var configError: Exception? = null
        val config = if (!settings.configBackupEnabled) null else try {
            buildConfig(settings)
        } catch (e: IOException) {
            configError = e
            null
        } catch (e: IllegalArgumentException) {
            configError = e
            null
        }
        return try {
            withContext(io) {
                try {
                    val snapshot = creator.create(this@DbBackupService.settings.installId())
                    connector(settings.sftpConfigs())().use { SnapshotStore(settings.photoBaseDir).publish(it, snapshot, config) }
                } finally {
                    creator.cleanupFiles()
                }
            }
            val at = clock()
            this.settings.recordDbBackupSuccess(at)
            when {
                config != null -> {
                    this.settings.recordConfigBackupSuccess(at)
                    DbBackupResult.Published
                }
                configError != null -> {
                    this.settings.recordConfigBackupFailure(at, configError.message ?: configError.javaClass.simpleName)
                    DbBackupResult.PublishedWithoutConfig(configError)
                }
                else -> DbBackupResult.Published
            }
        } catch (e: IOException) {
            failed(e, settings.configBackupEnabled)
        } catch (e: SQLException) {
            failed(e, settings.configBackupEnabled)
        }
    }

    /** Only the settings, as a separate file next to the database backups; never counts as a database backup. */
    private suspend fun configOnlyLocked(settings: NasSettings): DbBackupResult = try {
        val config = buildConfig(settings)
        val at = clock()
        withContext(io) {
            connector(settings.sftpConfigs())().use { SnapshotStore(settings.photoBaseDir).publishConfig(it, config, Instant.ofEpochMilli(at)) }
        }
        this.settings.recordConfigBackupSuccess(at)
        DbBackupResult.ConfigPublished
    } catch (e: IOException) {
        configFailed(e)
    } catch (e: IllegalArgumentException) {
        configFailed(e)
    }

    /** This phone's portable settings; checked in full (also the size) before anything is uploaded. */
    private suspend fun buildConfig(settings: NasSettings): ConfigSnapshot =
        ConfigRestore.snapshotOf(settings, language(), this.settings.dailyUpdateCheck()).also { it.toJson() }

    private suspend fun failed(e: Exception, withConfig: Boolean): DbBackupResult {
        val at = clock()
        val error = e.message ?: e.javaClass.simpleName
        settings.recordDbBackupFailure(at, error)
        if (withConfig) settings.recordConfigBackupFailure(at, error)
        return DbBackupResult.Failed(e)
    }

    private suspend fun configFailed(e: Exception): DbBackupResult {
        settings.recordConfigBackupFailure(clock(), e.message ?: e.javaClass.simpleName)
        return DbBackupResult.ConfigFailed(e)
    }

    /** The saved settings on the NAS: with a database backup or alone, newest first per [SnapshotStore.listConfigs]. */
    suspend fun listConfigs(settings: NasSettings): List<ConfigBackupEntry> = withContext(io) {
        connector(settings.sftpConfigs())().use { SnapshotStore(settings.photoBaseDir).listConfigs(it) }
    }

    /** Downloads and checks saved settings; changes nothing. Throws [InvalidConfigSnapshotException] when unusable. */
    suspend fun readConfig(settings: NasSettings, entry: ConfigBackupEntry): ParsedConfigSnapshot = withContext(io) {
        connector(settings.sftpConfigs())().use { SnapshotStore(settings.photoBaseDir).readConfig(it, entry) }
    }

    /** How [saved] differs from this phone's settings now, and the settings generation it was compared with. */
    suspend fun configChanges(saved: ConfigSnapshot): Pair<List<ConfigChange>, Long> {
        val current = settings.versioned.first()
        val changes = ConfigRestore.changes(current.settings, withContext(io) { language() }, settings.dailyUpdateCheck(), saved)
        return changes to current.generation
    }

    /**
     * Takes over the [groups] of [saved], read before with [readConfig], unless the settings changed after
     * [expectedGeneration] ([SettingsConflictException]). Waits at most [IMPORT_WAIT_MS] for a running backup (then
     * [ConfigImportBusyException]); [onWaiting] is called when it must wait. Never connects to the NAS, schedules a
     * backup or counts as a choice for the database restore: a new NAS or folder asks for that choice as usual.
     */
    suspend fun importConfig(
        saved: ConfigSnapshot,
        groups: Set<ConfigGroup>,
        expectedGeneration: Long,
        onWaiting: () -> Unit = {},
    ): ConfigImportResult {
        val ticket = operations?.let { it.tryEnter() ?: throw UpdatePendingException() }
        try {
            var locked = runLock.tryLock()
            try {
                if (!locked) {
                    onWaiting()
                    // Set inside the time limit, which can end right after the lock was obtained.
                    withTimeoutOrNull(IMPORT_WAIT_MS) {
                        runLock.lock()
                        locked = true
                    }
                    if (!locked) throw ConfigImportBusyException()
                }
                val before = settings.current()
                val oldLanguage = language()
                val applied = settings.applyConfig(saved, groups, expectedGeneration)
                // Restored already; a grant not given back now is given back at the next start.
                try {
                    grants.releaseUnused()
                } catch (_: IOException) {
                }
                val newLanguage = saved.language.takeIf { ConfigGroup.LANGUAGE in groups && it != oldLanguage }
                var languageFailed = false
                if (ConfigGroup.LANGUAGE in groups) {
                    val save = saveLanguage
                    if (save == null) {
                        languageFailed = newLanguage != null
                    } else {
                        try {
                            withContext(io) { settings.replayPendingLanguage(save) }
                        } catch (e: IOException) {
                            languageFailed = true
                        }
                    }
                }
                return ConfigImportResult(
                    accountCleared = (before.password.isNotEmpty() && applied.password.isEmpty()) ||
                        (before.hostKeyFingerprint != null && applied.hostKeyFingerprint == null),
                    pendingFolders = applied.pendingFolders,
                    language = newLanguage,
                    languageFailed = languageFailed,
                )
            } finally {
                if (locked) runLock.unlock()
            }
        } finally {
            ticket?.close()
        }
    }

    /**
     * Gives back folder access no settings or open form use ([FolderGrants.releaseUnused]). Waits for a running backup,
     * which reads those folders.
     */
    suspend fun releaseUnusedGrants() = runLock.withLock { grants.releaseUnused() }

    /**
     * Restores [entry]: downloads and checks it, migrates a private copy, adds its rows to the live database (which is
     * never replaced) and compares them with this phone. Nothing is transferred: restores and new backups are offered.
     * Throws on any problem; then the live database is unchanged, except with [RestoreChoiceNotSavedException]. A failed
     * compare is no failed restore: see [DbRestoreResult.compareError].
     *
     * Waits for a running backup as long as it takes: [onWaiting] tells when the wait starts and ends. Cancelling stops
     * only that wait; once it runs, a restore always finishes. [listedFor] is the scope ([hasScope]) [entry] was listed
     * for: when the settings after the wait have another one, it fails with [RestoreTargetChangedException].
     */
    suspend fun restore(listedFor: String, entry: SnapshotEntry, onWaiting: (Boolean) -> Unit = {}): DbRestoreResult {
        val ticket = operations?.let { it.tryEnter() ?: throw UpdatePendingException() }
        return try {
            if (!runLock.tryLock()) {
                onWaiting(true)
                try {
                    runLock.lock()
                } finally {
                    onWaiting(false)
                }
            }
            try {
                val current = settings.current()
                if (!current.hasScope(listedFor)) throw RestoreTargetChangedException()
                withContext(NonCancellable) {
                    restoreLocked(current, entry)
                }
            } finally {
                runLock.unlock()
            }
        } finally {
            ticket?.close()
        }
    }

    private suspend fun restoreLocked(settings: NasSettings, entry: SnapshotEntry): DbRestoreResult {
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
        // Its durable transaction blocks the calling thread. Once it returns, the database is restored.
        val result = withContext(io) {
            try {
                importer.merge(rows, settings.photoBaseDir, present)
            } catch (_: IllegalArgumentException) {
                throw InvalidSnapshotException("Unexpected value in the database backup")
            }
        }
        try {
            decide(settings)
        } catch (e: IOException) {
            throw RestoreChoiceNotSavedException(e)
        }
        return try {
            DbRestoreResult(result, reconcileLocked(settings), settings)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DbRestoreResult(result, ReconcileResult(), settings, compareError = e)
        }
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
    suspend fun reconcileLocked(settings: NasSettings): ReconcileResult = reconciler.reconcile(settings.includeVideos) { it.isInNasRoot(settings) }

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
        runLock.withLock { reconciler.reconcile(settings.includeVideos, anyStorage = true) { it.isInNasRoot(settings) } }

    fun unmatchedFlow(): Flow<List<UnmatchedExclusion>> = database.imports().unmatchedFlow()

    fun unsettledCount(): Flow<Int> = database.imports().unsettledCount()

    suspend fun held(compared: Set<String>): (BackupFileEntity) -> Boolean = reconciler.held(compared)

    companion object {
        const val INTERVAL_MS = 24L * 60 * 60 * 1000

        /** How long restoring saved settings waits for a running backup. */
        const val IMPORT_WAIT_MS = 60_000L
    }
}
