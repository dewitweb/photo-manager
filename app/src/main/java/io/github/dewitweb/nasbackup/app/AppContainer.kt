package io.github.dewitweb.nasbackup.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.net.toUri
import androidx.datastore.preferences.preferencesDataStore
import androidx.work.WorkManager
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryViewModel
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryViewModel
import io.github.dewitweb.nasbackup.app.settings.ConnectionTester
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.SettingsViewModel
import io.github.dewitweb.nasbackup.app.status.StatusViewModel
import io.github.dewitweb.nasbackup.app.delete.DeleteExecutor
import io.github.dewitweb.nasbackup.app.delete.DeletionController
import io.github.dewitweb.nasbackup.app.delete.PhoneTrash
import io.github.dewitweb.nasbackup.core.media.NasBrowser
import io.github.dewitweb.nasbackup.core.media.NasDeleter
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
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
import io.github.dewitweb.nasbackup.app.settings.SecretCipher
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import io.github.dewitweb.nasbackup.app.source.ContentLocalFile
import io.github.dewitweb.nasbackup.app.source.FolderScanner
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.app.source.SafDocNode
import io.github.dewitweb.nasbackup.core.remote.FallbackConnector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.io.File

private val Context.settingsStore by preferencesDataStore(name = "settings")

/** Manual dependency container; one instance per process, created in [NasBackupApp]. */
class AppContainer(private val context: Context) {
    val database: BackupDatabase by lazy { BackupDatabase.create(context) }

    val settings: SettingsRepository by lazy {
        SettingsRepository(context.settingsStore, SecretCipher(AndroidKeystoreKeyProvider()))
    }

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
        )
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
            phoneMode = { settings.current().phoneSwipeDelete },
        )
    }

    /** Swipe deletes from the gallery viewer, run after an undo window even when the viewer was closed. */
    val deletions: DeletionController by lazy { DeletionController(appScope, deleteExecutor::execute) }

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
        statuses = database.files().statuses(MediaStoreScanner.SOURCE),
        locks = database.locks().locked(LockScope.PHONE),
        setLocked = { key, locked -> setLocked(LockScope.PHONE, key, locked) },
        byFolder = settings.settings.map { it.phoneByFolder }.distinctUntilChanged(),
        setByFolder = { v -> settings.update { it.copy(phoneByFolder = v) } },
        hidden = deletions.hidden,
        trashed = deletions.executed.filter { it.phoneTrashed }.map { result -> result.plan.phone.mapTo(HashSet()) { it.key } },
    )

    fun nasGalleryViewModel() = NasGalleryViewModel(
        rootDir = { settings.current().photoBaseDir },
        browse = { path -> nasSessions.use { NasBrowser().list(it, path) } },
        continuous = { settings.current().nasContinuous },
        walk = { walker -> nasSessions.use { walker.next(it) } },
        locks = database.locks().locked(LockScope.NAS),
        setLocked = { path, locked -> setLocked(LockScope.NAS, path, locked) },
        setContinuous = { v -> settings.update { it.copy(nasContinuous = v) } },
        hidden = deletions.hidden,
        deleted = deletions.executed.filter { it.nasDeleted }.mapNotNull { it.plan.nasPath },
    )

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
}
