package io.github.dewitweb.nasbackup.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.net.toUri
import androidx.datastore.preferences.preferencesDataStore
import io.github.dewitweb.nasbackup.app.backup.BackupCoordinator
import io.github.dewitweb.nasbackup.app.backup.NasVerifier
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.gallery.NasImageStore
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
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

    fun nasVerifier() = NasVerifier(database.files(), connector = { configs -> FallbackConnector(configs)::connect })

    suspend fun setLocked(scope: LockScope, id: String, locked: Boolean) {
        val dao = database.locks()
        if (locked) dao.lock(LockEntity(scope, id)) else dao.unlock(scope, id)
    }
}
