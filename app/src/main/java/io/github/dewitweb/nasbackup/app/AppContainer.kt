// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.net.toUri
import androidx.datastore.preferences.preferencesDataStore
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryViewModel
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryViewModel
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.ConnectionTester
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.SettingsViewModel
import io.github.dewitweb.nasbackup.app.status.StatusViewModel
import io.github.dewitweb.nasbackup.app.delete.DeleteExecutor
import io.github.dewitweb.nasbackup.app.delete.DeletionController
import io.github.dewitweb.nasbackup.app.delete.PhoneTrash
import io.github.dewitweb.nasbackup.core.media.NasBrowser
import io.github.dewitweb.nasbackup.core.media.NasDeleter
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import io.github.dewitweb.nasbackup.app.backup.BackupCoordinator
import io.github.dewitweb.nasbackup.app.backup.NasVerifier
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.gallery.NasImageStore
import io.github.dewitweb.nasbackup.app.gallery.NasNotConfiguredException
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.gallery.NasVideoConnection
import io.github.dewitweb.nasbackup.app.gallery.ThumbnailCache
import io.github.dewitweb.nasbackup.app.data.RoomUploadIndex
import io.github.dewitweb.nasbackup.app.settings.AndroidKeystoreKeyProvider
import io.github.dewitweb.nasbackup.app.restore.AndroidPhoneMediaStore
import io.github.dewitweb.nasbackup.app.restore.PhoneRestorer
import io.github.dewitweb.nasbackup.app.restore.RestoreProgress
import io.github.dewitweb.nasbackup.app.restore.RestoreQueue
import io.github.dewitweb.nasbackup.app.restore.RestoreRunner
import io.github.dewitweb.nasbackup.app.restore.RestoreViewModel
import io.github.dewitweb.nasbackup.app.restore.RestoreWorker
import io.github.dewitweb.nasbackup.app.settings.SecretCipher
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import io.github.dewitweb.nasbackup.app.source.ContentLocalFile
import io.github.dewitweb.nasbackup.app.source.FolderScanner
import io.github.dewitweb.nasbackup.app.source.MediaStoreChanges
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.app.source.SafDocNode
import io.github.dewitweb.nasbackup.app.share.NasShareDownloader
import io.github.dewitweb.nasbackup.app.share.ShareCache
import io.github.dewitweb.nasbackup.app.share.ShareController
import io.github.dewitweb.nasbackup.app.share.Sharer
import io.github.dewitweb.nasbackup.core.remote.FallbackConnector
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import java.io.File

private val Context.settingsStore by preferencesDataStore(name = "settings")

/** Manual dependency container; one instance per process, created in [NasBackupApp]. */
class AppContainer(private val context: Context) {
    val database: BackupDatabase by lazy { BackupDatabase.create(context) }

    val settings: SettingsRepository by lazy {
        SettingsRepository(context.settingsStore, SecretCipher(AndroidKeystoreKeyProvider()))
    }

    /** Held while the media scan is applied and while a restored photo is published and recorded. */
    private val mediaScanLock = Mutex()

    fun backupCoordinator(): BackupCoordinator {
        val resolver = context.contentResolver
        val hasLocationAccess = context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return BackupCoordinator(
            dao = database.files(),
            index = RoomUploadIndex(database.contentIndex()),
            scanMedia = { includeVideos -> MediaStoreScanner(resolver).scan(includeVideos) },
            scanFolder = { folder -> FolderScanner().scan(folder, SafDocNode.root(resolver, folder.treeUri.toUri())) },
            openFile = { entity -> ContentLocalFile(resolver, entity, requireOriginal = hasLocationAccess) },
            connector = { configs -> FallbackConnector(configs)::connect },
            onMoved = { from, to -> database.locks().move(LockScope.NAS, from, to) },
            mediaScanLock = mediaScanLock,
        )
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Whether a NAS is set up; null until the settings are loaded. [BackupTargetState.NONE] makes the app local-only. */
    val backupTarget: StateFlow<BackupTargetState?> by lazy {
        settings.settings.map { it.targetState }.distinctUntilChanged().stateIn(appScope, SharingStarted.Eagerly, null)
    }

    /** Shared NAS connection for the gallery (browsing and thumbnails). */
    val nasSessions: NasSessionProvider by lazy {
        NasSessionProvider({ settings.current() }, appScope, connector = { configs -> FallbackConnector(configs)::connect })
    }

    val thumbnailCache: ThumbnailCache by lazy { ThumbnailCache(File(context.cacheDir, "nas-thumbnails")) }

    /** Full-size NAS photos opened in the viewer. */
    val nasImages: NasImageStore by lazy {
        NasImageStore(nasSessions, ThumbnailCache(File(context.cacheDir, "nas-images"), maxBytes = 300L * 1024 * 1024))
    }

    val phoneTrash: PhoneTrash by lazy { PhoneTrash(context) }

    val deleteExecutor: DeleteExecutor by lazy {
        DeleteExecutor(
            database,
            deleteOnNas = { path -> nasSessions.use { NasDeleter().delete(it, path) } },
            existsOnNas = { path -> nasSessions.use { it.stat(path) != null } },
            trashPhone = phoneTrash::trash,
            settings = { settings.current() },
        )
    }

    /** Swipe deletes from the gallery viewer, run after an undo window even when the viewer was closed. */
    val deletions: DeletionController by lazy {
        DeletionController(appScope, deleteExecutor::execute, onFailed = { Log.w(PhoneTrash.TAG, "Delete failed", it) })
    }

    /** Temporary copies of NAS files for the share sheet; see the FileProvider in the manifest. */
    val shareCache: ShareCache by lazy { ShareCache(File(context.cacheDir, "share")) }

    val sharer: Sharer by lazy {
        Sharer(context, NasShareDownloader(shareCache, nasSessions, connectVideo = ::connectNas, cachedPhoto = nasImages::cached))
    }

    /** Shares outlive the activity, so a NAS download is not lost when the screen rotates. */
    val shares: ShareController by lazy { ShareController(sharer, appScope) }

    /** Removes shared copies older than a day. */
    fun cleanupShares() {
        appScope.launch(Dispatchers.IO) { runCatching { shareCache.cleanup() }.onFailure { Log.w("NasBackupShare", "Share cleanup failed", it) } }
    }

    /** A separate NAS connection with the current settings, for long transfers. */
    private suspend fun connectNas(): RemoteFs {
        val current = settings.current()
        if (!current.canConnect) throw NasNotConfiguredException()
        return withContext(Dispatchers.IO) { FallbackConnector(current.sftpConfigs()).connect() }
    }

    /** Own NAS connection for one video player; it connects (on the player's loading thread) with the current settings. */
    fun nasVideoConnection() = NasVideoConnection {
        val current = runBlocking { settings.current() }
        if (!current.canConnect) throw NasNotConfiguredException()
        FallbackConnector(current.sftpConfigs()).connect()
    }

    fun nasVerifier() = NasVerifier(database.files(), connector = { configs -> FallbackConnector(configs)::connect })

    suspend fun setLocked(scope: LockScope, id: String, locked: Boolean) {
        val dao = database.locks()
        if (locked) dao.lock(LockEntity(scope, id)) else dao.unlock(scope, id)
    }

    fun phoneGalleryViewModel() = PhoneGalleryViewModel(
        scan = { withContext(Dispatchers.IO) { MediaStoreScanner(context.contentResolver).scan(includeVideos = true) } },
        changes = MediaStoreChanges.of(context.contentResolver),
        statuses = database.files().statuses(MediaStoreScanner.SOURCE),
        locks = database.locks().locked(LockScope.PHONE),
        setLocked = { key, locked -> setLocked(LockScope.PHONE, key, locked) },
        byFolder = settings.settings.map { it.phoneByFolder }.distinctUntilChanged(),
        setByFolder = { v -> settings.update { it.copy(phoneByFolder = v) } },
        folderSortDescending = settings.settings.map { it.folderSortDescending }.distinctUntilChanged(),
        setFolderSortDescending = { v -> settings.update { it.copy(folderSortDescending = v) } },
        hidden = deletions.hidden,
        trashed = deletions.executed.filter { it.phoneTrashed }.map { result -> result.plan.phone.mapTo(HashSet()) { it.key } },
    )

    /** [browseOnly]: always per folder and without changing the remembered view mode (used by the restore tab). */
    fun nasGalleryViewModel(browseOnly: Boolean = false) = NasGalleryViewModel(
        rootDir = { settings.current().photoBaseDir },
        browse = { path -> nasSessions.use { NasBrowser().list(it, path) } },
        continuous = { !browseOnly && settings.current().nasContinuous },
        walk = { walker -> nasSessions.use { walker.next(it) } },
        capturedAt = { paths -> database.contentIndex().capturedAt(paths) },
        locks = database.locks().locked(LockScope.NAS),
        setLocked = { path, locked -> setLocked(LockScope.NAS, path, locked) },
        setContinuous = { v -> if (!browseOnly) settings.update { it.copy(nasContinuous = v) } },
        folderSortDescending = settings.settings.map { it.folderSortDescending }.distinctUntilChanged(),
        setFolderSortDescending = { v -> if (!browseOnly) settings.update { it.copy(folderSortDescending = v) } },
        hidden = deletions.hidden,
        deleted = deletions.executed.filter { it.nasDeleted }.mapNotNull { it.plan.nasPath },
        startRestore = if (browseOnly) null else { paths -> startRestore(paths) },
        onRestoreFailed = { Log.w(RESTORE_TAG, "Cannot queue the restore", it) },
    )

    val restoreQueue: RestoreQueue by lazy { RestoreQueue(File(context.filesDir, "restore")) }

    fun restoreRunner(settings: NasSettings): RestoreRunner {
        val restorer = PhoneRestorer(
            phone = AndroidPhoneMediaStore(context.contentResolver),
            baseDir = settings.photoBaseDir,
            backedUpUris = database.files()::urisFor,
            index = RoomUploadIndex(database.contentIndex()),
            knownCapturedAt = database.contentIndex()::knownCapturedAt,
            recordBackedUp = { entity -> database.files().upsert(listOf(entity)) },
            mediaScanLock = mediaScanLock,
            warn = { Log.w(RESTORE_TAG, it) },
        )
        return RestoreRunner(FallbackConnector(settings.sftpConfigs())::connect, restorer)
    }

    /** Saves [paths] as a restore list and queues it behind any running restore. */
    private suspend fun startRestore(paths: List<String>) {
        withContext(Dispatchers.IO) { RestoreWorker.start(WorkManager.getInstance(context), restoreQueue, paths) }
    }

    fun resumeRestores() {
        appScope.launch(Dispatchers.IO) { runCatching { RestoreWorker.resumeAll(WorkManager.getInstance(context), restoreQueue) } }
    }

    fun restoreViewModel(): RestoreViewModel {
        val workManager = WorkManager.getInstance(context)
        val restores = workManager.getWorkInfosByTagFlow(RestoreWorker.TAG)
        return RestoreViewModel(
            walk = { walker -> nasSessions.use { walker.next(it, minMedia = 500) } },
            startRestore = ::startRestore,
            resumeKept = { withContext(Dispatchers.IO) { runCatching { RestoreWorker.resumeAll(workManager, restoreQueue) } } },
            running = restores.map { infos ->
                infos.firstOrNull { it.state == WorkInfo.State.RUNNING }?.progress?.let { p ->
                    RestoreProgress(p.getInt(RestoreWorker.KEY_DONE, 0), p.getInt(RestoreWorker.KEY_TOTAL, 0))
                }
            },
            finished = restores.map(RestoreWorker::lastSummary).distinctUntilChanged(),
            dismissedAt = settings.restoreResultDismissedAt,
            setDismissedAt = settings::setRestoreResultDismissedAt,
            onStartFailed = { Log.w(RESTORE_TAG, "Cannot queue the restore", it) },
        )
    }

    fun settingsViewModel(onSaved: (NasSettings) -> Unit) =
        SettingsViewModel(repository = settings, testConnection = ConnectionTester()::test, onSaved = onSaved)

    fun statusViewModel(scheduler: BackupScheduler): StatusViewModel {
        val dao = database.files()
        return StatusViewModel(
            settings = settings.settings,
            counts = dao.statusCounts(),
            failedFiles = dao.failed(),
            workInfos = WorkManager.getInstance(context).getWorkInfosByTagFlow(BackupScheduler.TAG),
            startBackup = scheduler::runNow,
            retryFailed = dao::retryFailed,
            verifyNas = nasVerifier()::verify,
        )
    }

    private companion object {
        const val RESTORE_TAG = "NasBackupRestore"
    }
}
