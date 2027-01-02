// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.Manifest
import android.database.SQLException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.net.toUri
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.withTransaction
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryViewModel
import io.github.dewitweb.nasbackup.app.gallery.PhonePresence
import io.github.dewitweb.nasbackup.app.gallery.PhonePresenceIndex
import io.github.dewitweb.nasbackup.app.gallery.FoundMatch
import io.github.dewitweb.nasbackup.app.gallery.PhoneAccess
import io.github.dewitweb.nasbackup.app.gallery.PhoneSearch
import io.github.dewitweb.nasbackup.app.gallery.SaveResult
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryViewModel
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.ConnectionTester
import io.github.dewitweb.nasbackup.app.settings.ExclusionStore
import io.github.dewitweb.nasbackup.app.settings.ExclusionsViewModel
import io.github.dewitweb.nasbackup.app.settings.FolderGrants
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.orNoneWhileUnreadable
import io.github.dewitweb.nasbackup.app.settings.orNullWhileUnreadable
import io.github.dewitweb.nasbackup.app.settings.SettingsViewModel
import io.github.dewitweb.nasbackup.app.status.DiffRefresh
import io.github.dewitweb.nasbackup.app.status.DiffSnapshot
import io.github.dewitweb.nasbackup.app.status.DifferencesIndex
import io.github.dewitweb.nasbackup.app.status.DifferencesCache
import io.github.dewitweb.nasbackup.app.status.DeviceConditionsMonitor
import io.github.dewitweb.nasbackup.app.status.DifferencesCacheState
import io.github.dewitweb.nasbackup.app.status.DiffSide
import io.github.dewitweb.nasbackup.app.status.DifferenceProof
import io.github.dewitweb.nasbackup.app.status.marked
import io.github.dewitweb.nasbackup.app.status.MissingBlock
import io.github.dewitweb.nasbackup.app.status.GoneFiles
import io.github.dewitweb.nasbackup.app.status.MissingGroupActions
import io.github.dewitweb.nasbackup.app.status.NasEvidence
import io.github.dewitweb.nasbackup.app.status.PhoneEvidence
import io.github.dewitweb.nasbackup.app.status.RowFingerprint
import io.github.dewitweb.nasbackup.app.status.afterNasCheck
import io.github.dewitweb.nasbackup.app.status.MissingGroupViewModel
import io.github.dewitweb.nasbackup.app.status.MissingRestore
import io.github.dewitweb.nasbackup.app.status.NasPreview
import io.github.dewitweb.nasbackup.app.status.StatusViewModel
import io.github.dewitweb.nasbackup.app.delete.BatchPlan
import io.github.dewitweb.nasbackup.app.delete.DeleteExecutor
import io.github.dewitweb.nasbackup.app.delete.DeletionController
import io.github.dewitweb.nasbackup.app.delete.DeleteOutcome
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.EnqueueResult
import io.github.dewitweb.nasbackup.app.delete.NasOnlyItem
import io.github.dewitweb.nasbackup.app.delete.ManageMediaPrompt
import io.github.dewitweb.nasbackup.app.delete.NasPin
import io.github.dewitweb.nasbackup.app.delete.nasBaseFolderThere
import io.github.dewitweb.nasbackup.app.delete.OriginalReader
import io.github.dewitweb.nasbackup.app.delete.RecycleBinLookup
import io.github.dewitweb.nasbackup.app.delete.PhoneTrash
import io.github.dewitweb.nasbackup.app.delete.InstallIdentity
import io.github.dewitweb.nasbackup.app.delete.NasDeleteQueue
import io.github.dewitweb.nasbackup.app.delete.NasDeleteQueueApi
import io.github.dewitweb.nasbackup.app.delete.NasDeleteRunner
import io.github.dewitweb.nasbackup.app.delete.NasDeleteWorker
import io.github.dewitweb.nasbackup.app.delete.WaitReason
import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.delete.removeSoleCopy
import io.github.dewitweb.nasbackup.app.delete.statOnOwn
import io.github.dewitweb.nasbackup.app.update.AndroidUpdatePlatform
import io.github.dewitweb.nasbackup.app.update.ApkDownloader
import io.github.dewitweb.nasbackup.app.update.HttpsTransport
import io.github.dewitweb.nasbackup.app.update.OperationGate
import io.github.dewitweb.nasbackup.app.update.TrustedFetcher
import io.github.dewitweb.nasbackup.app.update.UpdateChecker
import io.github.dewitweb.nasbackup.app.update.UpdateController
import io.github.dewitweb.nasbackup.app.update.UpdatePendingException
import io.github.dewitweb.nasbackup.app.update.UpdatePlatform
import io.github.dewitweb.nasbackup.app.update.UpdatePrefs
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import io.github.dewitweb.nasbackup.core.media.NasBrowser
import io.github.dewitweb.nasbackup.core.media.NasDeleter
import io.github.dewitweb.nasbackup.core.media.NasTreeWalker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import io.github.dewitweb.nasbackup.app.backup.BackupCoordinator
import io.github.dewitweb.nasbackup.app.backup.ConflatedRuns
import io.github.dewitweb.nasbackup.app.backup.NasCheck
import io.github.dewitweb.nasbackup.app.backup.NasCheckRuns
import io.github.dewitweb.nasbackup.app.backup.NasCheckTrigger
import io.github.dewitweb.nasbackup.app.backup.checkScope
import io.github.dewitweb.nasbackup.app.backup.NasVerifier
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.Settled
import io.github.dewitweb.nasbackup.app.data.settleMoves
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.runDurableTransaction
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.gallery.NasImageStore
import io.github.dewitweb.nasbackup.app.gallery.NasNotConfiguredException
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.gallery.NasVideoConnection
import io.github.dewitweb.nasbackup.app.gallery.ThumbnailCache
import io.github.dewitweb.nasbackup.app.gallery.phoneBackups
import io.github.dewitweb.nasbackup.app.data.RoomUploadIndex
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupService
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupViewModel
import io.github.dewitweb.nasbackup.app.dbbackup.ImportReconciler
import io.github.dewitweb.nasbackup.app.dbbackup.SnapshotCreator
import io.github.dewitweb.nasbackup.app.settings.AndroidKeystoreKeyProvider
import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.LanguageStore
import io.github.dewitweb.nasbackup.app.restore.AndroidPhoneMediaStore
import io.github.dewitweb.nasbackup.app.restore.PhoneRestorer
import io.github.dewitweb.nasbackup.app.restore.RestoreProgress
import io.github.dewitweb.nasbackup.app.restore.RestoreQueue
import io.github.dewitweb.nasbackup.app.restore.RestoreQueued
import io.github.dewitweb.nasbackup.app.restore.RestoreRunner
import io.github.dewitweb.nasbackup.app.restore.RestoreViewModel
import io.github.dewitweb.nasbackup.app.restore.RestoreWorker
import io.github.dewitweb.nasbackup.app.settings.RiskNotAcceptedException
import io.github.dewitweb.nasbackup.app.settings.SecretCipher
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.app.source.ContentLocalFile
import io.github.dewitweb.nasbackup.app.source.AndroidPhoneMedia
import io.github.dewitweb.nasbackup.app.source.ExclusionCarrier
import io.github.dewitweb.nasbackup.app.source.FolderScanner
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.app.source.MediaStoreChanges
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.app.source.SafDocNode
import io.github.dewitweb.nasbackup.app.share.NasShareDownloader
import io.github.dewitweb.nasbackup.app.share.ShareCache
import io.github.dewitweb.nasbackup.app.share.ShareController
import io.github.dewitweb.nasbackup.app.share.Sharer
import io.github.dewitweb.nasbackup.app.status.BackupQuestion
import io.github.dewitweb.nasbackup.app.status.backupBlock
import io.github.dewitweb.nasbackup.core.remote.FallbackConnector
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.remote.SftpRemoteFs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Optional
import java.util.UUID

private val Context.settingsStore by preferencesDataStore(name = "settings")

/** Manual dependency container; one instance per process, created in [NasBackupApp]. */
class AppContainer(private val context: Context) {
    val database: BackupDatabase by lazy { BackupDatabase.create(context) }

    val settings: SettingsRepository by lazy {
        SettingsRepository(context.settingsStore, SecretCipher(AndroidKeystoreKeyProvider()))
    }

    /** What the user left out of the backup; see [ExclusionStore]. */
    val exclusionStore: ExclusionStore by lazy { ExclusionStore(context.settingsStore) }

    private val exclusionCarrier: ExclusionCarrier by lazy {
        ExclusionCarrier(exclusionStore, known = { database.files().bySource(MediaStoreScanner.SOURCE) }, warn = { Log.w(MISSING_TAG, it) })
    }

    /** The exclusions for the screens; see [orNoneWhileUnreadable]. */
    private val shownExclusions: Flow<MediaExclusions>
        get() = exclusionStore.exclusions.orNoneWhileUnreadable { e -> Log.w(MISSING_TAG, "Exclusions not read: ${e.javaClass.simpleName}") }

    /** For actions that end in an upload: the exclusions now, or null when they cannot be read; nothing is uploaded then. */
    private suspend fun exclusionsNow(): MediaExclusions? = try {
        exclusionStore.exclusions.first()
    } catch (e: IOException) {
        Log.w(MISSING_TAG, "Exclusions not read: ${e.javaClass.simpleName}")
        null
    }

    /** Why no backup of [row] may be asked now; null when it may. */
    private suspend fun exclusionBlock(row: BackupFileEntity): MissingBlock? {
        val rules = exclusionsNow() ?: return MissingBlock.FAILED
        return if (rules.excludes(row)) MissingBlock.EXCLUDED else row.backupBlock(settings.current(), canReadImages(), canReadVideos())
    }

    /** Held while the media scan is applied and while a restored photo is published and recorded. */
    private val mediaScanLock = Mutex()

    /** Held while NAS files are moved, deleted or checked, so the NAS check never sees a half-done change. */
    private val nasLock = Mutex()

    /** Backup runs that changed the photo folder, so the NAS tab can show the new files. */
    val nasPhotoChanges = io.github.dewitweb.nasbackup.app.backup.NasPhotoChanges()

    private fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun canReadImages() = granted(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE,
    )

    private fun canReadVideos() = granted(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE,
    )

    /** Which known photos/videos a media scan can see right now; see [MediaStoreScanner.scope]. */
    private fun mediaScope(includeVideos: Boolean): (BackupFileEntity) -> Boolean =
        MediaStoreScanner.scope(canReadImages(), canReadVideos(), includeVideos, MediaStore.getExternalVolumeNames(context))

    /** Database backups on the NAS and restoring one; see [DbBackupService]. */
    val dbBackup: DbBackupService by lazy {
        val open = { e: BackupFileEntity -> openLocal()(e).open().use { Sha256.of(it).hex } }
        DbBackupService(
            database = database,
            settings = settings,
            connector = ::nasConnector,
            creator = SnapshotCreator(database, File(context.filesDir, "dbbackup")),
            importDir = File(context.filesDir, "dbimport"),
            openCopy = { file -> BackupDatabase.openCopy(context, file) },
            reconciler = ImportReconciler(
                database,
                scan = { includeVideos -> MediaStoreScanner(context.contentResolver).scan(includeVideos) },
                covers = ::mediaScope,
                readable = { includeVideos -> MediaStoreScanner.readable(canReadImages(), canReadVideos(), includeVideos) },
                hash = open,
                mountedVolumes = { MediaStore.getExternalVolumeNames(context) },
                onSettled = ::onSettled,
                mediaScanLock = mediaScanLock,
                beforeScan = { scanned, covers -> exclusionCarrier.beforeScan(scanned, covers) },
                beforeMove = { moves -> exclusionCarrier.beforeMove(moves) },
            ),
            operations = operations,
            language = { LanguageStore.load(context) },
            saveLanguage = { (context as NasBackupApp).commitAppLanguage(it) },
            grants = folderGrants,
        )
    }

    /** This app's read access to phone folders; see [FolderGrants]. Cleanups wait for a running backup. */
    val folderGrants: FolderGrants by lazy {
        FolderGrants(
            settings,
            release = { uri ->
                try {
                    context.contentResolver.releasePersistableUriPermission(uri.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                    // Not held (any more): nothing to give back.
                }
            },
            held = { uri -> context.contentResolver.persistedUriPermissions.any { it.uri.toString() == uri && it.isReadPermission } },
            queueCleanup = { releaseUnusedGrants() },
        )
    }

    /** True while a restored language could not be stored ([replayPendingLanguage]); it stays pending until it is. */
    val languageReplayFailed = MutableStateFlow(false)

    /** A restored language stored by [replayPendingLanguage]: an open screen shows it once it differs. */
    val replayedLanguage = MutableStateFlow<AppLanguage?>(null)

    /**
     * Stores a restored language that was not stored yet (the app stopped in between); see
     * [SettingsRepository.replayPendingLanguage]. Called once per start, and again when the user retries.
     */
    fun replayPendingLanguage() {
        languageReplayFailed.value = false
        appScope.launch(Dispatchers.IO) {
            try {
                settings.replayPendingLanguage { (context as NasBackupApp).commitAppLanguage(it) }?.let { replayedLanguage.value = it }
            } catch (e: IOException) {
                Log.w("NasBackupSettings", "Restored language not stored yet", e)
                languageReplayFailed.value = true
            }
        }
    }

    /** Gives back folder grants no settings use any more, e.g. after a stop right after restoring settings. */
    fun releaseUnusedGrants() {
        appScope.launch(Dispatchers.IO) {
            runCatching { dbBackup.releaseUnusedGrants() }.onFailure { Log.w("NasBackupSettings", "Folder grants not given back yet", it) }
        }
    }

    fun dbBackupViewModel(onDecided: (NasSettings) -> Unit) = DbBackupViewModel(dbBackup, settings, onDecided)

    fun backupCoordinator(): BackupCoordinator {
        val resolver = context.contentResolver
        val hasLocationAccess = context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return BackupCoordinator(
            dao = database.files(),
            index = io.github.dewitweb.nasbackup.app.indexing.NasIndexUploadIndex(
                RoomUploadIndex(database.contentIndex()), database.nasIndex(), { runBlocking { settings.current() } },
            ),
            scanMedia = { includeVideos -> MediaStoreScanner(resolver).scan(includeVideos) },
            mediaScope = ::mediaScope,
            scanFolder = { folder -> FolderScanner().scan(folder, SafDocNode.root(resolver, folder.treeUri.toUri())) },
            openFile = { entity -> ContentLocalFile(resolver, entity, requireOriginal = hasLocationAccess) },
            connector = ::nasConnector,
            onMoved = { from, to -> database.locks().move(LockScope.NAS, from, to) },
            mediaScanLock = mediaScanLock,
            nasLock = nasLock,
            onSettled = ::onSettled,
            exclusions = { exclusionStore.exclusions.first() },
            beforeMediaScan = { scanned, covers -> exclusionCarrier.beforeScan(scanned, covers) },
            beforeMove = { moves -> exclusionCarrier.beforeMove(moves) },
            onPhotoFolderChanged = nasPhotoChanges::onFile,
            guardRemote = { _, remote ->
                if (database.nasOriginals().hasRestrictions()) {
                    io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs(remote) { path, descendants ->
                        database.nasOriginals().blocks(path, descendants)
                    }
                } else remote
            },
            recordUpload = { value, path, sha, size, modifiedAt ->
                val root = io.github.dewitweb.nasbackup.core.backup.RemotePaths.normalizeBaseDir(value.photoBaseDir)
                if (!value.hostKeyFingerprint.isNullOrBlank() &&
                    io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs.plainAbsolutePath(path) &&
                    io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs.atOrUnder(path, root) && path != root
                ) database.runDurableTransaction {
                    database.nasOriginals().recordManaged(
                        io.github.dewitweb.nasbackup.app.indexing.NasManagedUpload(value.deleteScope(), path, sha, size, modifiedAt),
                    )
                }
            },
            moveUpload = { value, from, to ->
                database.runDurableTransaction {
                    val ledger = database.nasOriginals()
                    val scope = value.deleteScope()
                    ledger.managed(scope, from)?.let { old ->
                        ledger.recordManaged(old.copy(path = to))
                        ledger.forgetManaged(scope, from)
                    }
                }
            },
        )
    }

    private fun openLocal(): (BackupFileEntity) -> ContentLocalFile {
        val requireOriginal = granted(Manifest.permission.ACCESS_MEDIA_LOCATION)
        return { entity -> ContentLocalFile(context.contentResolver, entity, requireOriginal) }
    }

    /** Unreadable new files are logged; they stay held, see [settleMoves], which also moves the locks. */
    private fun onSettled(settled: Settled) {
        if (settled.unreadable > 0) Log.w(MISSING_TAG, "Cannot compare ${settled.unreadable} new file(s) with missing backups")
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Whether a NAS is set up; null until the settings are loaded. [BackupTargetState.NONE] makes the app local-only. */
    val backupTarget: StateFlow<BackupTargetState?> by lazy {
        settings.settings.map { it.targetState }.distinctUntilChanged().stateIn(appScope, SharingStarted.Eagerly, null)
    }

    /** Whether the user accepted the risk warning; null until it is loaded. Until it is true nothing connects to the NAS. */
    val riskAccepted: StateFlow<Boolean?> by lazy {
        settings.riskAccepted.distinctUntilChanged().stateIn(appScope, SharingStarted.Eagerly, null)
    }

    /** Waits until [riskAccepted] is loaded; for background work, before it does anything. */
    suspend fun awaitRiskAccepted(): Boolean = riskAccepted.filterNotNull().first()

    private fun requireRiskAccepted() {
        if (riskAccepted.value != true) throw RiskNotAcceptedException()
    }

    /** Every NAS connection of the app is made here, so none is made before the risk warning is accepted. */
    private fun nasConnector(configs: List<SftpConfig>): () -> RemoteFs = {
        requireRiskAccepted()
        openNas(configs)
    }

    internal var openNas: (List<SftpConfig>) -> RemoteFs = { FallbackConnector(it).connect() }

    fun nasIndexWorkerDependencies(): io.github.dewitweb.nasbackup.app.indexing.NasIndexWorker.Dependencies =
        object : io.github.dewitweb.nasbackup.app.indexing.NasIndexWorker.Dependencies {
            override val dao get() = database.nasIndex()

            private fun matches(value: NasSettings, binding: io.github.dewitweb.nasbackup.app.indexing.NasIndexBinding): Boolean = try {
                !value.hostKeyFingerprint.isNullOrBlank() &&
                    value.deleteScope() == binding.scope &&
                    io.github.dewitweb.nasbackup.core.backup.RemotePaths.normalizeBaseDir(value.photoBaseDir) == binding.photoRoot
            } catch (_: Exception) {
                false
            }

            override fun current(binding: io.github.dewitweb.nasbackup.app.indexing.NasIndexBinding): Boolean =
                matches(runBlocking { settings.current() }, binding)

            override fun conditionsMet(): Boolean {
                val value = runBlocking { settings.current() }
                return runBlocking { awaitRiskAccepted() } &&
                    BackupScheduler.conditionsMet(context, value.copy(chargingOnly = false))
            }

            override suspend fun connect(binding: io.github.dewitweb.nasbackup.app.indexing.NasIndexBinding): RemoteFs {
                val value = settings.current()
                check(matches(value, binding) && conditionsMet())
                return nasConnector(value.sftpConfigs())()
            }

            override fun tryEnterWork() = operations.tryEnter()

            override suspend fun <T> underNasLock(block: suspend () -> T): T = nasLock.withLock { block() }

            override fun foreground() = androidx.work.ForegroundInfo(
                9,
                io.github.dewitweb.nasbackup.app.backup.BackupNotifications.progress(
                    context, 0, 0, context.getString(R.string.nas_index_running),
                    R.string.nas_index_running, android.R.drawable.ic_menu_search,
                ),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )

            override suspend fun saveFolder(
                id: String, binding: io.github.dewitweb.nasbackup.app.indexing.NasIndexBinding, attempt: String,
                folder: io.github.dewitweb.nasbackup.app.indexing.NasIndexFolder,
            ): Boolean {
                val host = settings.current().hostKeyFingerprint ?: return false
                if (!current(binding) || !conditionsMet() || !dao.active(id, binding, attempt)) return false
                return database.runDurableTransaction {
                    val ledger = database.nasOriginals()
                    ledger.protect(host, binding.photoRoot, folder.files.filter { ledger.managed(binding.scope, it) == null })
                    check(current(binding) && conditionsMet() && dao.saveFolder(id, binding, attempt, folder))
                    true
                }
            }

            override suspend fun saveFile(
                id: String, binding: io.github.dewitweb.nasbackup.app.indexing.NasIndexBinding, attempt: String,
                file: io.github.dewitweb.nasbackup.app.indexing.NasIndexFile,
            ): Boolean = nasLock.withLock {
                if (!current(binding) || !conditionsMet() || !database.nasOriginals().blocks(file.path, false)) return@withLock false
                val host = settings.current().hostKeyFingerprint ?: return@withLock false
                database.runDurableTransaction {
                    val ledger = database.nasOriginals()
                    val managed = ledger.managed(binding.scope, file.path)
                    if (managed == null || managed.sha256 != file.sha256 || managed.size != file.node.size ||
                        managed.modifiedAt != file.node.modifiedAt?.toEpochMilli()
                    ) {
                        ledger.protect(host, binding.photoRoot, listOf(file.path))
                        ledger.forgetManaged(binding.scope, file.path)
                    }
                    check(current(binding) && conditionsMet() && dao.saveFile(id, binding, attempt, file))
                    true
                }
            }
        }

    /** Shared NAS connection for the gallery (browsing and thumbnails). */
    val nasSessions: NasSessionProvider by lazy {
        NasSessionProvider({ settings.current() }, appScope, connector = ::nasConnector)
    }

    val thumbnailCache: ThumbnailCache by lazy { ThumbnailCache(File(context.cacheDir, "nas-thumbnails")) }

    /** Full-size NAS photos opened in the viewer. */
    val nasImages: NasImageStore by lazy {
        NasImageStore(nasSessions, ThumbnailCache(File(context.cacheDir, "nas-images"), maxBytes = 300L * 1024 * 1024))
    }

    /** Tells the NAS delete dialogs whether a recycle bin folder is there. */
    val recycleBins: RecycleBinLookup by lazy { RecycleBinLookup(nasSessions, appScope) }

    val phoneTrash: PhoneTrash by lazy { PhoneTrash(context) }

    val deleteExecutor: DeleteExecutor by lazy {
        DeleteExecutor(
            database,
            // Own connections: the shared one sends a request again after a reconnect, and may have to be waited for.
            deleteOnNas = { path, beforeRemove -> nasSessions.useOwn { NasDeleter().delete(it, path, beforeRemove) } },
            existsOnNas = { path -> nasSessions.useOwn { it.stat(path) != null } },
            trashPhone = phoneTrash::trash,
            settings = { settings.current() },
            mediaScanLock = mediaScanLock,
            nasLock = nasLock,
            phoneState = phoneTrash::state,
            statOnNas = { path -> statOnOwn(nasSessions, path) },
            requestTrash = phoneTrash::request,
            runLock = dbBackup.runLock,
            restoring = { restoreQueue.allPaths() },
            deleteSoleOnNas = { path, beforeRemove ->
                removeSoleCopy(nasSessions, path, beforeRemove) { e -> Log.w(MISSING_TAG, "NAS thumbnails not deleted: ${e.javaClass.simpleName}") }
            },
            queue = nasDeletes,
            originalContent = ::readOriginalForApproval,
            excluded = { row -> exclusionsNow()?.excludes(row) },
            soleCopyEnded = { soleCopyQueueStarts.request() },
        )
    }

    /**
     * Starts the queued NAS deletes after a delete of a last NAS copy, once no other delete is pending or runs: a run of
     * the queue holds the locks such a delete does not wait for.
     */
    private val soleCopyQueueStarts: ConflatedRuns by lazy {
        ConflatedRuns(appScope, onFailed = { Log.w(NasDeleteRunner.TAG, "Queued NAS deletes not started", it) }) {
            deletions.hidden.first { it.isEmpty() }
            kickNasDeletes()
        }
    }

    private suspend fun readOriginalForApproval(path: String): io.github.dewitweb.nasbackup.app.delete.OriginalContent? {
        val value = settings.current()
        val binding = try {
            val root = io.github.dewitweb.nasbackup.core.backup.RemotePaths.normalizeBaseDir(value.photoBaseDir)
            io.github.dewitweb.nasbackup.app.indexing.NasIndexBinding(value.deleteScope(), root, root, 0)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val deps = nasIndexWorkerDependencies()
        if (!deps.current(binding)) return null
        return OriginalReader(nasSessions, deps::current).read(binding, path)
    }

    /** This installation's own id for queued NAS deletes; not in backups, so a restored database never runs them. */
    private val installIdentity: InstallIdentity by lazy { InstallIdentity(File(context.noBackupFilesDir, "nas-delete")) }

    /** NAS files the user chose to delete with their phone files, deleted when the NAS can be reached; see [NasDeleteQueue]. */
    internal val nasDeletes: NasDeleteQueue by lazy {
        NasDeleteQueue(
            database,
            installIdentity,
            scope = { settings.current().deleteScope() },
            phoneStates = phoneTrash::state,
            recordTrashed = { deleteExecutor.recordTrashed(it) },
            restoring = { restoreQueue.allPaths() },
            kickWorker = ::kickNasDeletes,
        )
    }

    /** The queued NAS deletes for the screens. */
    val nasDeleteQueue: NasDeleteQueueApi get() = nasDeletes

    /** The proof of the last refresh in this process: its phone scan (with the rows taken with it) and its NAS check. */
    private class DiffEvidence(
        val phone: PhoneEvidence?, val nas: NasEvidence?, val rows: Map<String, RowFingerprint> = emptyMap(),
    )

    private val diffEvidence = MutableStateFlow(DiffEvidence(null, null))
    private val diffRefreshState = MutableStateFlow(DiffRefresh())
    private val diffRefreshing = java.util.concurrent.atomic.AtomicBoolean(false)
    private val diffCache by lazy { DifferencesCache(File(context.noBackupFilesDir, "differences.json")) }
    private val savedDiff by lazy { DifferencesCacheState(appScope, diffCache::read, diffCache::write) }

    private fun NasSettings.diffScope(): String? = try {
        if (targetState == BackupTargetState.READY) deleteScope() else null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** The scope and photo folder of the indexed NAS files of these settings; null when there can be none. */
    private fun NasSettings.diffIndexBinding(): Pair<String, String>? = try {
        if (hostKeyFingerprint.isNullOrBlank()) null
        else deleteScope() to io.github.dewitweb.nasbackup.core.backup.RemotePaths.normalizeBaseDir(photoBaseDir)
    } catch (_: IllegalArgumentException) {
        null
    }

    /** A refresh running, or why the last one did not check the NAS. */
    val diffRefresh: StateFlow<DiffRefresh> = diffRefreshState.asStateFlow()

    /**
     * The differences between phone and NAS, built again when the rows, the queued NAS deletes or the settings change.
     * Saved results are display only. Only a refresh in this process proves a side. Files without a known backup follow
     * every phone scan ([seenOnPhone]).
     */
    val differences: StateFlow<DiffSnapshot> by lazy {
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val indexed = settings.settings.flatMapLatest { current ->
            val binding = current.diffIndexBinding()
            if (binding == null) flowOf(null to emptyList()) else database.nasIndex().observeFiles(binding.first, binding.second)
                .map { binding to it }
        }
        val imports = database.imports()
        val rows = combine(imports.observeFiles(), imports.observeIndex(), indexed, seenOnPhone) { _, _, physical, seen -> physical to seen }
        combine(diffEvidence, savedDiff.state, nasDeleteQueue.intents, rows, settings.settings) { evidence, saved, intents, (physical, seen), current ->
            val scope = current.diffScope()
            val (binding, indexedFiles) = physical
            val physicalPaths = if (binding?.first == scope) indexedFiles.map { it.path } else emptyList()
            val physicalSizes = indexedFiles.mapTo(HashSet()) { it.size }
            // The indexed files of the NAS set up now are not read yet: a file may be one of them.
            val seenNow = if (binding == current.diffIndexBinding()) seen else emptyMap()
            val (files, index) = withContext(Dispatchers.IO) {
                database.withTransaction { imports.allFiles() to imports.allIndex() }
            }
            val valid = evidence.nas != null && evidence.phone != null && scope == evidence.nas.scope &&
                evidence.rows == files.associate { it.key to RowFingerprint.of(it) }
            if (evidence.nas != null && !valid) mediaScanLock.withLock {
                diffEvidence.compareAndSet(evidence, DiffEvidence(null, null))
            }
            if (valid) {
                DifferencesIndex.build(files, index, evidence.phone, evidence.nas, scope, intents, physicalPaths, seenNow, physicalSizes).copy(cacheProblem = saved.problem)
            } else if (saved.saved != null) {
                DifferencesIndex.saved(files, index, scope, intents, saved.saved, physicalPaths, seenNow, physicalSizes).let {
                    if (it.cacheProblem == null) it.copy(cacheProblem = saved.problem) else it
                }
            } else {
                DifferencesIndex.build(files, index, null, null, scope, intents, physicalPaths, seenNow, physicalSizes).copy(cacheProblem = saved.problem)
            }
        }.combine(shownExclusions) { snapshot, rules -> snapshot.marked(rules) }.catch { e ->
            Log.w(MISSING_TAG, "Differences not built: ${e.javaClass.simpleName}")
        }.stateIn(appScope, SharingStarted.Eagerly, DiffSnapshot(null, null, emptyList()))
    }

    /**
     * Scans the phone and checks the NAS copies of the backup records (sizes, no hashes), as the proof for [differences].
     * A failed scan or check keeps the last saved comparison as historical display, not proof.
     */
    fun refreshDiffs() {
        if (!diffRefreshing.compareAndSet(false, true)) return
        diffRefreshState.value = DiffRefresh(running = true)
        appScope.launch(Dispatchers.IO) {
            var error: VerifyResult? = null
            var phoneFailed = false
            try {
                savedDiff.ready()
                val current = settings.current()
                val scanned = scanPhone(current)
                var phone = scanned?.evidence
                phoneFailed = phone == null
                var nas: NasEvidence? = null
                val scope = current.diffScope()
                if (current.targetState != BackupTargetState.NONE && current.canConnect && scope != null) {
                    val (result, facts, outside) = checkNas(current)
                    if (result is VerifyResult.Checked) {
                        val checked = NasEvidence(scope, System.currentTimeMillis(), facts.associateBy { it.key }, outside)
                        nas = checked
                        // The check itself moved rows between DONE and NAS_GONE: the scan still proves their phone side.
                        phone = phone?.let { evidence ->
                            evidence.afterNasCheck(requireNotNull(scanned).rows, database.files().bySource(MediaStoreScanner.SOURCE), checked)
                        }
                        kickNasDeletes()
                    } else {
                        error = result
                    }
                } else {
                    error = VerifyResult.NeedsUser
                }
                val phoneEvidence = phone
                val nasEvidence = nas
                if (phoneEvidence != null && nasEvidence != null && settings.current().diffScope() == scope) {
                    val imports = database.imports()
                    val files = mediaScanLock.withLock {
                        if (lastScan !== scanned) return@withLock null
                        database.withTransaction {
                            val files = imports.allFiles()
                            if (settings.current().diffScope() == scope &&
                                savedDiff.saveIfComplete(files, imports.allIndex(), phoneEvidence, nasEvidence, scope)
                            ) {
                                if (settings.current().diffScope() == scope) {
                                    diffEvidence.value = DiffEvidence(phoneEvidence, nasEvidence, files.associate { it.key to RowFingerprint.of(it) })
                                    files
                                } else null
                            } else null
                        }
                    }
                    if (files == null) {
                        error = VerifyResult.Unreachable
                        mediaScanLock.withLock { diffEvidence.value = DiffEvidence(null, null) }
                    }
                } else {
                    if (!phoneFailed && error == null) error = VerifyResult.NeedsUser
                    mediaScanLock.withLock { diffEvidence.value = DiffEvidence(null, null) }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) { mediaScanLock.withLock { diffEvidence.value = DiffEvidence(null, null) } }
                throw e
            } catch (e: Exception) {
                Log.w(MISSING_TAG, "Differences not refreshed: ${e.javaClass.simpleName}")
                mediaScanLock.withLock { diffEvidence.value = DiffEvidence(null, null) }
                error = VerifyResult.Unreachable
            } finally {
                diffRefreshState.value = DiffRefresh(running = false, error = error, phoneFailed = phoneFailed)
                diffRefreshing.set(false)
            }
        }
    }

    /** Checks process-local proof and the current database directly, without waiting for the display flow. */
    suspend fun checkDifference(
        scope: String?, checkedAt: Long?, scannedAt: Long?, side: DiffSide, row: BackupFileEntity,
    ): Boolean = withContext(Dispatchers.IO) {
        mediaScanLock.withLock {
            database.withTransaction { checkDifferenceLocked(DifferenceProof(scope, checkedAt, scannedAt, side, row)) }
        }
    }

    private suspend fun checkDifferenceLocked(proof: DifferenceProof): Boolean {
        if (diffRefreshing.get()) return false
        val evidence = diffEvidence.value
        val scan = lastScan
        if (settings.current().diffScope() != proof.scope) return false
        val rows = database.imports().allFiles()
        return DifferencesIndex.currentProof(
            proof.scope, proof.checkedAt, proof.scannedAt, proof.side, proof.row,
            evidence.phone, evidence.nas, evidence.rows, rows, scan?.evidence,
        ) && !diffRefreshing.get() && diffEvidence.value === evidence && lastScan === scan &&
            settings.current().diffScope() == proof.scope
    }

    suspend fun scheduleDifferencePhone(proof: DifferenceProof, plan: BatchPlan): Boolean? = withContext(Dispatchers.IO) {
        mediaScanLock.withLock {
            database.withTransaction {
                if (!checkDifferenceLocked(proof)) null else deletions.scheduleBatch(plan) != null
            }
        }
    }

    suspend fun backupDifference(proof: DifferenceProof): MissingBlock? = withContext(Dispatchers.IO) {
        exclusionBlock(proof.row)?.let { return@withContext it }
        val queued = mediaScanLock.withLock {
            database.withTransaction {
                checkDifferenceLocked(proof) && database.files().rebackup(listOf(proof.row.key)) == 1
            }
        }
        if (!queued) MissingBlock.CHANGED else {
            BackupScheduler(WorkManager.getInstance(context)).runNow(settings.current())
            null
        }
    }

    suspend fun enqueueDifference(proof: DifferenceProof, items: List<NasOnlyItem>): EnqueueResult? = withContext(Dispatchers.IO) {
        val result = mediaScanLock.withLock {
            database.withTransaction {
                if (!checkDifferenceLocked(proof)) null else nasDeletes.enqueueNasOnlyWithoutKick(items)
            }
        }
        if (result is EnqueueResult.Queued) kickNasDeletes()
        result
    }

    suspend fun restoreDifference(proof: DifferenceProof): MissingRestore = withContext(Dispatchers.IO) {
        val path = proof.row.remotePath ?: return@withContext MissingRestore(block = MissingBlock.CHANGED)
        pausingNasDeletes(listOf(path)) {
            val queued = RestoreWorker.startGuarded(WorkManager.getInstance(context), restoreQueue, path) {
                mediaScanLock.withLock {
                    database.withTransaction {
                        if (checkDifferenceLocked(proof)) restoreQueue.add(listOf(path)) else null
                    }
                }
            }
            when {
                queued == null -> MissingRestore(block = MissingBlock.CHANGED)
                queued.workId == null -> MissingRestore(block = MissingBlock.BUSY)
                else -> MissingRestore(workId = queued.workId)
            }
        }
    }

    /** A read-only preview on the captured NAS, independent of whether the displayed comparison is saved. */
    suspend fun previewDifference(scope: String?, row: BackupFileEntity): NasPreview = withContext(Dispatchers.IO) {
        val current = settings.current()
        val path = row.remotePath ?: return@withContext NasPreview(block = MissingBlock.CHANGED)
        if (scope == null || current.diffScope() != scope ||
            database.files().get(row.key)?.let { RowFingerprint.of(it) } != RowFingerprint.of(row)
        ) return@withContext NasPreview(block = MissingBlock.CHANGED)
        val preview = try {
            nasConnector(current.sftpConfigs())().use { remote ->
                if (!nasBaseFolderThere(current, path) { remote.stat(it) }) return@use NasPreview(block = MissingBlock.UNKNOWN)
                val found = remote.stat(path) ?: return@use NasPreview(block = MissingBlock.SURVIVOR_GONE)
                val time = found.modifiedAt
                if (found.isDirectory || time == null) NasPreview(block = MissingBlock.CHANGED)
                else NasPreview(NasPin(found.size, time.toEpochMilli()))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            NasPreview(block = MissingBlock.UNKNOWN)
        }
        if (settings.current().diffScope() != scope ||
            database.files().get(row.key)?.let { RowFingerprint.of(it) } != RowFingerprint.of(row)
        ) NasPreview(block = MissingBlock.CHANGED) else preview
    }

    /** Why the queued NAS deletes wait now, as the last run found; null while none waits. Set by [NasDeleteWorker]. */
    val nasDeleteWait = MutableStateFlow<WaitReason?>(null)

    /** NAS paths the NAS acknowledged removing in a queued delete; app-wide, so runs of any age report to the open gallery. No replay. */
    private val nasRemovedPaths = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /** One run over the queued NAS deletes, each on its own new NAS connection. */
    fun nasDeleteRunner() = NasDeleteRunner(
        queue = nasDeletes,
        identity = installIdentity,
        settings = { settings.current() },
        connect = { current -> withContext(Dispatchers.IO) { nasConnector(current.sftpConfigs())() } },
        forget = deleteExecutor::forgetSent,
        gate = { operations.tryEnter() },
        runLock = dbBackup.runLock,
        mediaScanLock = mediaScanLock,
        nasLock = nasLock,
        phoneStates = phoneTrash::state,
        nasRemoved = { path ->
            nasRemovedPaths.tryEmit(path)
            nasCheckTrigger.request()
        },
    )

    /**
     * Starts a run of the queued NAS deletes when any can run (claims of a process that died are given back first);
     * [attempt] counts the waits in a row. It never polls the NAS while nothing is queued. Never throws.
     */
    fun queueNasDeletes(attempt: Int = 0) {
        appScope.launch(Dispatchers.IO) {
            try {
                if (!awaitRiskAccepted() || !nasDeletes.recover()) return@launch
                NasDeleteWorker.enqueue(WorkManager.getInstance(context), settings.current().wifiOnly, attempt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(NasDeleteRunner.TAG, "Queued NAS deletes not started", e)
            }
        }
    }

    /** The NAS was reached or a delete may run now; see [queueNasDeletes]. */
    fun kickNasDeletes() = queueNasDeletes(0)

    /** After the app started: queued NAS deletes of an earlier process go on. */
    fun resumeNasDeletes() = queueNasDeletes(0)

    /** Plans the next run after the [attempt]th wait in a row. */
    fun nasDeletesLater(attempt: Int) {
        try {
            NasDeleteWorker.later(WorkManager.getInstance(context), attempt)
        } catch (e: Exception) {
            Log.w(NasDeleteRunner.TAG, "No later run of the queued NAS deletes planned", e)
        }
    }

    /**
     * Android's answer [ok] to trash request [id] that no live delete waits for (the process died while Android asked).
     * Only the actual MediaStore trash state of the phone items its queued NAS deletes wait for can prove them; the
     * answer alone never does. While an app update holds the gate they stay as they are, for the user to decide.
     */
    fun trashResult(id: String, ok: Boolean) {
        appScope.launch(Dispatchers.IO) {
            try {
                val uris = nasDeletes.armedUris(id)
                if (uris.isEmpty()) return@launch
                val states = phoneTrash.state(uris)
                val ticket = operations.tryEnter()
                if (ticket == null) {
                    Log.w(NasDeleteRunner.TAG, "A late trash answer is not applied while an app update is installed")
                    return@launch
                }
                ticket.use { mediaScanLock.withLock { nasDeletes.onTrashResult(id, ok, states) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(NasDeleteRunner.TAG, "A late trash answer was not applied", e)
            }
        }
    }

    /**
     * Pauses the queued NAS deletes of [paths] before their restore is queued by [start], also one a worker is checking
     * (it sends nothing then). When the pause fails, the error goes to the caller and no restore starts. Paused deletes
     * stay paused, also when the restore is not queued or fails: only a restored file ends them (cancelled), or the user.
     * A remove already sent cannot be stopped.
     */
    private suspend fun <T> pausingNasDeletes(paths: Collection<String>, start: suspend () -> T): T {
        nasDeletes.pauseForRestore(paths)
        return start()
    }

    /** Swipe deletes from the gallery viewer and grouped deletes from the Phone tab, run after an undo window even when the screen was closed. */
    val deletions: DeletionController by lazy {
        DeletionController(
            appScope,
            ::executeDelete,
            onFailed = { Log.w(PhoneTrash.TAG, "Delete failed", it) },
            executeBatch = { plan -> deleteExecutor.executeBatch(plan) { operations.tryEnter() } },
            visible = phoneTrash.visible,
            phoneState = phoneTrash::state,
        ).also { controller ->
            appScope.launch(start = CoroutineStart.UNDISPATCHED) {
                controller.executed.collect { if (it.phoneTrashed || it.nasDeleted) nasCheckTrigger.request() }
            }
        }
    }

    /** A delete does not start while an app update is being installed; the items show again and the user can retry. */
    private suspend fun executeDelete(plan: DeletePlan): DeleteOutcome {
        val ticket = operations.tryEnter() ?: return DeleteOutcome.Failed(phoneTrashed = false, cause = UpdatePendingException())
        return ticket.use { deleteExecutor.execute(plan) }
    }

    private val updatePlatform: UpdatePlatform by lazy { AndroidUpdatePlatform(context) }

    private val updateDownloader: ApkDownloader by lazy {
        ApkDownloader(TrustedFetcher(HttpsTransport()), File(context.noBackupFilesDir, "update"))
    }

    /**
     * Keeps app updates and backup, restore, delete and database import apart; see [OperationGate]. An install hold ends
     * only when Android reports no install session of this app; when Android cannot be asked, it stays.
     */
    val operations: OperationGate by lazy {
        OperationGate(
            File(context.noBackupFilesDir, "update-hold"),
            ownedSessions = {
                try {
                    updatePlatform.ownedSessions()
                } catch (e: RuntimeException) {
                    Log.w(AndroidUpdatePlatform.TAG, "Cannot list the install sessions", e)
                    null
                }
            },
            busyElsewhere = { deletions.reserved },
        )
    }

    /** Store-free app updates from the project's GitHub releases; see [UpdateController]. */
    val updates: UpdateController by lazy {
        UpdateController(
            prefs = UpdatePrefs(context.settingsStore),
            checker = UpdateChecker(TrustedFetcher(HttpsTransport())) { updatePlatform.installed().versionCode },
            downloader = updateDownloader,
            platform = updatePlatform,
            gate = operations,
            scope = appScope,
            io = Dispatchers.IO,
        )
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
        return withContext(Dispatchers.IO) { nasConnector(current.sftpConfigs())() }
    }

    /** Own NAS connection for one video player; it connects (on the player's loading thread) with the current settings. */
    fun nasVideoConnection() = NasVideoConnection {
        val current = runBlocking { settings.current() }
        if (!current.canConnect) throw NasNotConfiguredException()
        nasConnector(current.sftpConfigs())()
    }

    fun nasVerifier() = NasVerifier(database.files(), connector = ::nasConnector, nasLock = nasLock)

    /** All NAS checks of the app, with the newest complete one for the Status tab. */
    val nasChecks: NasCheckRuns by lazy { NasCheckRuns(settings.settings, appScope) { nasVerifier().verifyWithFacts(it) } }

    suspend fun checkNas(current: NasSettings): NasCheck = nasChecks.run(current)

    /**
     * Checks the NAS after deletes. It waits for deletes that can still be undone or run, for the queued NAS deletes and
     * for a backup, which checks the NAS at its end. It goes on when the activity closes, but not after the process ended.
     */
    private val nasCheckTrigger: NasCheckTrigger by lazy {
        val works = WorkManager.getInstance(context)
        NasCheckTrigger(
            appScope,
            busy = combine(
                deletions.hidden, NasDeleteWorker.active(works), works.getWorkInfosByTagFlow(BackupScheduler.TAG),
            ) { deleting, queueRuns, backups -> deleting.isNotEmpty() || queueRuns || BackupScheduler.busy(backups) },
            started = { nasChecks.started },
            completeAfter = nasChecks::completeAfter,
            allowed = ::mayCheckNas,
            check = {
                val result = checkNas(settings.current()).result
                // A queued delete may have waited for this check.
                if (result is VerifyResult.Checked) kickNasDeletes() else Log.w(MISSING_TAG, "NAS check skipped: ${result.javaClass.simpleName}")
            },
            onFailed = { Log.w(MISSING_TAG, "NAS check after a delete failed", it) },
        )
    }

    /** Whether the app may check the NAS by itself: the Wi-Fi rule also holds here, charging is only for backups. */
    internal suspend fun mayCheckNas(): Boolean = withContext(Dispatchers.IO) {
        val current = settings.current()
        awaitRiskAccepted() && current.checkScope() != null && operations.current() == null &&
            BackupScheduler.conditionsMet(context, current.copy(chargingOnly = false))
    }

    /** Files missing on the phone, the NAS or both, for the grouped warning; see [BackupStatus] and [GoneFiles]. */
    val goneFiles: Flow<GoneFiles> by lazy { listedGone { it.lastError != IMPORT_UNSETTLED } }

    private fun listedGone(shown: (BackupFileEntity) -> Boolean): Flow<GoneFiles> {
        val exclusions = exclusionStore.exclusions.orNullWhileUnreadable { e -> Log.w(MISSING_TAG, "Exclusions not read: ${e.javaClass.simpleName}") }
        return combine(database.files().gone(), exclusions) { rows, rules ->
            GoneFiles.of(rows.filter(shown), rules)
        }.flowOn(Dispatchers.Default)
    }

    /**
     * Looks for photos/videos that another app removed from the phone and, with [nas] or when the phone misses files
     * that were not shown yet, checks the NAS copies (so a restore is only offered for a copy that is there).
     * Nothing is transferred. A failed scan or NAS check changes nothing.
     */
    suspend fun checkMissing(nas: Boolean) = withContext(Dispatchers.IO) {
        val current = settings.current()
        if (current.targetState == BackupTargetState.NONE) return@withContext
        val dao = database.files()
        val scanned = scanPhone(current)
        // Rows from a restored database backup: compared again now that access or storage may have changed.
        if (dbBackup.reconcileIfIdle(current) != null && scanned != null) updatePresence(scanned.keys, current.includeVideos)
        if ((nas || dao.countNewPhoneGone() > 0) && current.canConnect) {
            val result = checkNas(current).result
            if (result is VerifyResult.Checked) kickNasDeletes() else Log.w(MISSING_TAG, "NAS check skipped: ${result.javaClass.simpleName}")
        }
    }

    private val nasTabChecks: ConflatedRuns by lazy {
        ConflatedRuns(appScope, onFailed = { Log.w(MISSING_TAG, "NAS check of the NAS tab failed", it) }) { checkMissing(nas = true) }
    }

    /** The NAS tab was opened: [checkMissing] with the NAS, which goes on when the user leaves the tab or the activity closes. */
    fun nasTabOpened() = nasTabChecks.request()

    /** Phone presence of NAS files after the last phone scan, for the NAS tab; null when that scan failed (all unknown). */
    val phonePresence = MutableStateFlow<PhonePresenceIndex?>(null)

    /** Counts the phone scans applied by [scanPhone]; changed under [mediaScanLock]. */
    @Volatile
    private var scanEpoch = 0L

    /** The last applied phone scan with the rows taken together with it, under [mediaScanLock]; null after a failed scan. */
    @Volatile
    private var lastScan: PhoneScan? = null

    /**
     * The rows whose files the last phone scan really saw, as they were then; empty after a failed scan. A row can stay
     * after its file left the phone, so a row alone does not tell that. For display only, never proof.
     */
    private val seenOnPhone = MutableStateFlow<Map<String, RowFingerprint>>(emptyMap())

    private data class PhoneScan(val keys: Set<String>, val evidence: PhoneEvidence, val rows: List<BackupFileEntity>)

    internal var afterPhoneScan: (suspend () -> Unit)? = null

    private val phoneMedia by lazy { AndroidPhoneMedia(context) }

    /** "Search on phone" in the NAS viewer, over its own NAS connection; see [PhoneSearch]. */
    val phoneSearch: PhoneSearch by lazy {
        PhoneSearch(
            access = {
                PhoneAccess(
                    canReadImages = canReadImages(),
                    canReadVideos = canReadVideos(),
                    includeVideos = settings.current().includeVideos,
                    canReadOriginals = granted(Manifest.permission.ACCESS_MEDIA_LOCATION),
                    storageMounted = AndroidPhoneMedia.storageMounted(context),
                )
            },
            phone = phoneMedia,
            connect = ::connectNas,
            scanEpoch = { scanEpoch },
            save = ::saveFound,
            unseenStorage = { seen ->
                withContext(Dispatchers.IO) {
                    try {
                        MediaStoreScanner.onUnseenStorage(
                            database.files().bySource(MediaStoreScanner.SOURCE),
                            seen,
                            MediaStore.getExternalVolumeNames(context),
                        )
                    } catch (e: SQLException) {
                        Log.w(MISSING_TAG, "Phone records not read: ${e.javaClass.simpleName}")
                        true
                    }
                }
            },
        )
    }

    /** A display-only comparison. It never saves a phone row or uses the indexed hash as proof. */
    suspend fun checkIndexedOnPhone(path: String): io.github.dewitweb.nasbackup.app.indexing.IndexedPhoneCheck = kotlinx.coroutines.supervisorScope {
        fun unknown() = io.github.dewitweb.nasbackup.app.indexing.IndexedPhoneCheck(PhonePresence.UNKNOWN)
        val value = settings.current()
        val binding = try {
            val root = io.github.dewitweb.nasbackup.core.backup.RemotePaths.normalizeBaseDir(value.photoBaseDir)
            io.github.dewitweb.nasbackup.app.indexing.NasIndexBinding(value.deleteScope(), root, root, 0)
        } catch (_: IllegalArgumentException) {
            return@supervisorScope unknown()
        }
        val deps = nasIndexWorkerDependencies()
        if (!deps.current(binding) || !deps.conditionsMet()) return@supervisorScope unknown()
        val remote = try {
            deps.connect(binding)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@supervisorScope unknown()
        }
        val last = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
        val work = async(Dispatchers.IO) {
            val access = {
                PhoneAccess(
                    canReadImages = canReadImages(), canReadVideos = canReadVideos(), includeVideos = true,
                    canReadOriginals = granted(Manifest.permission.ACCESS_MEDIA_LOCATION),
                    storageMounted = AndroidPhoneMedia.storageMounted(context),
                )
            }
            var matches = emptyList<io.github.dewitweb.nasbackup.app.data.ScannedFile>()
            val search = PhoneSearch(
                access = access, phone = phoneMedia, connect = ::connectNas, scanEpoch = { scanEpoch },
                save = { SaveResult.NOT_SAVED },
                unseenStorage = { seen ->
                    try {
                        MediaStoreScanner.onUnseenStorage(
                            database.files().bySource(MediaStoreScanner.SOURCE), seen, MediaStore.getExternalVolumeNames(context),
                        )
                    } catch (_: Exception) {
                        true
                    }
                },
                onMatches = { matches = it },
            )
            val scan = io.github.dewitweb.nasbackup.app.indexing.NasIndexScan(
                remote, binding, current = { deps.current(it) && deps.conditionsMet() },
                checkCancelled = {
                    if (!isActive) throw CancellationException("Phone check cancelled")
                    last.set(System.nanoTime())
                },
            )
            val matcher = io.github.dewitweb.nasbackup.app.indexing.NasIndexPhoneMatch(
                scan,
                completeAccess = {
                    val a = access()
                    a.canReadImages && a.canReadVideos && a.canReadOriginals && a.storageMounted
                },
                phoneEpoch = {
                    try { phoneMedia.epoch() to scanEpoch } catch (_: Exception) { null }
                },
                search = { media -> search.search(media) { last.set(System.nanoTime()) } },
            )
            val presence = matcher.check(path)
            io.github.dewitweb.nasbackup.app.indexing.IndexedPhoneCheck(
                presence, if (presence == PhonePresence.PRESENT) matches else emptyList(),
            )
        }
        val watchdog = launch(Dispatchers.Default) {
            while (isActive) {
                delay(1_000)
                if ((System.nanoTime() - last.get()) / 1_000_000 > 60_000) {
                    runCatching { remote.close() }
                    break
                }
            }
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            runCatching { remote.close() }
            throw e
        } catch (_: Exception) {
            unknown()
        } finally {
            watchdog.cancelAndJoin()
            runCatching { remote.close() }
        }
    }

    /**
     * Saves a match found by "Search on phone" (compare-and-set under [mediaScanLock]): CHANGED when a scan, MediaStore or
     * the file changed since it was hashed; NOT_SAVED while other work runs or when the record is not free.
     */
    private suspend fun saveFound(found: FoundMatch): SaveResult = withContext(Dispatchers.IO) {
        // Connected before the lock; the NAS file is read again under it, as a last-copy NAS delete holds the same lock.
        val remote = try {
            connectNas()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(MISSING_TAG, "Search result not saved, NAS not reached: ${e.javaClass.simpleName}")
            return@withContext SaveResult.NAS_ERROR
        }
        try {
            mediaScanLock.withLock {
                val unchanged = try {
                    scanEpoch == found.scanEpoch && phoneMedia.epoch() == found.phoneEpoch && phoneMedia.current(found.file) == found.file
                } catch (_: SecurityException) {
                    false
                }
                if (!unchanged) return@withLock SaveResult.CHANGED
                nasNow(remote, found)?.let { return@withLock it }
                if (operations.busy) return@withLock SaveResult.NOT_SAVED
                try {
                    if (database.files().saveFound(found.file, found.sha256, found.remotePath)) SaveResult.SAVED else SaveResult.NOT_SAVED
                } catch (e: SQLException) {
                    Log.w(MISSING_TAG, "Search result not saved: ${e.javaClass.simpleName}")
                    SaveResult.NOT_SAVED
                }
            }
        } finally {
            try {
                remote.close()
            } catch (e: Exception) {
                Log.w(MISSING_TAG, "NAS connection not closed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Null when the NAS file of [found] is still the one hashed, else why not. Bounded by the SFTP socket timeout. */
    private fun nasNow(remote: RemoteFs, found: FoundMatch): SaveResult? {
        val entry = try {
            remote.stat(found.remotePath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(MISSING_TAG, "Search result not saved, NAS file not read: ${e.javaClass.simpleName}")
            return SaveResult.NAS_ERROR
        }
        val hashed = found.nasEntry
        return if (entry == null || entry.isDirectory || entry.size != hashed.size || hashed.modifiedAt == null || entry.modifiedAt != hashed.modifiedAt) {
            SaveResult.NAS_CHANGED
        } else {
            null
        }
    }

    /**
     * Scans the phone media and applies the scan (missing files, moved files) and updates [phonePresence].
     * Returns this scan's keys, presence and rows, or null when the scan failed and the presence is unknown.
     */
    private suspend fun scanPhone(current: NasSettings): PhoneScan? = withContext(Dispatchers.IO) {
        val dao = database.files()
        val result = mediaScanLock.withLock {
            try {
                val scanned = MediaStoreScanner(context.contentResolver).scan(current.includeVideos)
                val keys = scanned.mapTo(HashSet()) { it.key }
                val covers = mediaScope(current.includeVideos)
                if (!exclusionCarrier.beforeScan(scanned, covers)) throw IOException("Photo exclusions not updated")
                dao.applyScan(MediaStoreScanner.SOURCE, scanned, covers) { it.isInNasRoot(current) }
                scanEpoch++
                val open = openLocal()
                val settled = dao.settleMoves(
                    MediaStoreScanner.SOURCE, keys, covers, { it.isInNasRoot(current) }, exclusionCarrier::beforeMove,
                ) { e -> open(e).open().use { Sha256.of(it).hex } }
                onSettled(settled)
                if (settled.blocked) throw IOException("Photo exclusions not updated")
                val rows = dao.bySource(MediaStoreScanner.SOURCE)
                val presence = updatePresence(keys, current.includeVideos, rows)
                PhoneScan(
                    keys.toSet(), PhoneEvidence(scanEpoch, System.currentTimeMillis(), presence, rows.associate { it.key to RowFingerprint.of(it) }),
                    rows.toList(),
                ).also { scan ->
                    lastScan = scan
                    seenOnPhone.value = scan.evidence.rows.filterKeys { it in keys }
                }
            } catch (e: Exception) {
                phonePresence.value = null
                lastScan = null
                seenOnPhone.value = emptyMap()
                diffEvidence.value = DiffEvidence(null, null)
                when (e) {
                    is SecurityException -> null
                    is IOException -> {
                        Log.w(MISSING_TAG, "Phone check failed: ${e.javaClass.simpleName}")
                        null
                    }
                    else -> throw e
                }
            }
        }
        afterPhoneScan?.invoke()
        result
    }

    private suspend fun updatePresence(
        scanned: Set<String>, includeVideos: Boolean, rows: List<BackupFileEntity>? = null,
    ): PhonePresenceIndex =
        PhonePresenceIndex.of(
            rows ?: database.files().bySource(MediaStoreScanner.SOURCE),
            scanned,
            mediaScope(includeVideos),
            MediaStoreScanner.readable(canReadImages(), canReadVideos(), includeVideos),
        ).also { phonePresence.value = it }

    /** Re-runs [checkMissing] whenever MediaStore changes; collect while the app is in the foreground. */
    @OptIn(FlowPreview::class)
    suspend fun watchMissing() {
        checkMissing(nas = false)
        MediaStoreChanges.of(context.contentResolver).debounce(MISSING_DEBOUNCE_MS).collect { checkMissing(nas = false) }
    }

    /** The user saw the warning about [rows], as they were shown; their evidence stays. */
    suspend fun acknowledgeMissing(rows: List<BackupFileEntity>) = withContext(Dispatchers.IO) {
        rows.groupBy({ it.status }, { it.key }).forEach { (status, keys) ->
            keys.chunked(MAX_KEYS).forEach { database.files().acknowledgeGone(it, status) }
        }
    }

    /** The user saw that the NAS copies of the excluded files [keys] are gone; the normal warning still comes once they are included again. */
    suspend fun acknowledgeExcludedMissing(keys: List<String>) = withContext(Dispatchers.IO) {
        keys.chunked(MAX_KEYS).forEach { database.files().acknowledgeExcludedGone(it) }
    }

    /**
     * With the user's consent: back up again phone files whose NAS copy is missing. Returns how many were queued, or
     * null when the exclusions cannot be read: then nothing is queued. Files the user excluded and files no backup would
     * copy now ([backupBlock]) are left alone: queuing drops their NAS path, and no upload would follow.
     */
    suspend fun backUpMissingAgain(keys: List<String>): Int? = withContext(Dispatchers.IO) {
        val rules = exclusionsNow() ?: return@withContext null
        val current = settings.current()
        keys.chunked(MAX_KEYS).sumOf { chunk ->
            val allowed = database.files().observe(chunk).first()
                .filter { it.backupBlock(current, canReadImages(), canReadVideos()) == null && !rules.excludes(it) }
            database.files().rebackup(allowed.map { it.key })
        }
    }

    /** After [backUpMissingAgain] of [keys]: why files that are still missing on the NAS were not queued ([backupBlock]). */
    suspend fun backUpSkipped(keys: List<String>): Set<MissingBlock> = withContext(Dispatchers.IO) {
        val current = settings.current()
        keys.chunked(MAX_KEYS).flatMap { database.files().observe(it).first() }.filter { it.status == BackupStatus.NAS_GONE }
            .mapNotNullTo(HashSet()) { it.backupBlock(current, canReadImages(), canReadVideos()) }
    }

    /** Videos waiting for a backup, or failed, while videos are off in the settings; not the excluded ones. The rows are only read then. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val videosNotTaken: Flow<List<BackupFileEntity>>
        get() = settings.settings.map { it.includeVideos }.distinctUntilChanged().flatMapLatest { include ->
            if (include) flowOf(emptyList())
            else combine(database.files().withoutBackup(MediaStoreScanner.SOURCE), shownExclusions) { rows, rules ->
                rows.filter { it.status != BackupStatus.NAS_GONE && MediaTypes.kindOf(it.name) == MediaKind.VIDEO && !rules.excludes(it) }
            }
        }.flowOn(Dispatchers.Default)

    /** What to ask before a backup the user starts; null when no phone file it handles misses its NAS copy. */
    internal suspend fun backupQuestion(current: NasSettings): BackupQuestion? = withContext(Dispatchers.IO) {
        val rows = database.files().missingOnNas()
        if (rows.isEmpty()) null else BackupQuestion.of(rows, exclusionsNow()) { it.backupBlock(current, canReadImages(), canReadVideos()) }
    }

    /**
     * With the user's consent: restores to the phone the NAS copies of photos/videos removed from the phone. The rows stay
     * as evidence until a restore succeeds ([PhoneRestorer] then records the restored file).
     */
    suspend fun restoreMissing(rows: List<BackupFileEntity>) {
        val paths = rows.filter { it.status == BackupStatus.PHONE_GONE && it.source == MediaStoreScanner.SOURCE }.mapNotNull { it.remotePath }.distinct()
        if (paths.isNotEmpty()) startRestore(paths)
    }

    /**
     * One group of the missing-file warning, paged through in a viewer; see [MissingGroupViewModel]. [startBackup] runs
     * the backup after an item was queued to be backed up again.
     */
    fun missingGroupViewModel(startBackup: (NasSettings) -> Unit) = MissingGroupViewModel(
        rows = ::observeRows,
        check = missingGroupActions::check,
        restore = missingGroupActions::restore,
        backUpBlock = ::exclusionBlock,
        backUpAgain = { row -> backUpAgain(row, startBackup) },
        decideDelete = { row -> withContext(Dispatchers.IO) { deleteExecutor.decideSurvivor(row) } },
        approveOriginal = deleteExecutor::approveOriginal,
        // A phone file goes as a grouped delete, which checks it again right before Android asks and acts only on the actual trash state.
        scheduleDelete = { plan ->
            if (plan.nasPath == null) {
                deletions.scheduleBatch(BatchPlan(listOf(plan))) != null
            } else {
                deletions.schedule(plan)
                true
            }
        },
        executed = deletions.executed,
        hidden = deletions.hidden,
        restoreEnded = { id, path ->
            WorkManager.getInstance(context).getWorkInfoByIdFlow(id).map { info ->
                when {
                    // No record: still waiting while its list is kept, otherwise it cannot be confirmed.
                    info == null -> if (withContext(Dispatchers.IO) { path in restoreQueue.allPaths() }) null else false
                    !info.state.isFinished -> null
                    else -> info.state == WorkInfo.State.SUCCEEDED && info.outputData.getInt(RestoreWorker.KEY_RESTORED, -1) == 1
                }
            }
        },
        restoredCopy = { row ->
            val sha = row.sha256
            val path = row.remotePath
            sha != null && path != null &&
                withContext(Dispatchers.IO) { database.files().get(row.key) == null && database.files().hasDoneAt(sha, path) }
        },
        previewNas = missingGroupActions::previewNas,
        recordSeen = ::acknowledgeExcludedMissing,
    )

    /**
     * The explicit actions on one missing or different file, for the missing-file viewer and the differences list. Each
     * checks the file again first; a NAS delete goes through [deletions] like the viewer's.
     */
    val missingGroupActions: MissingGroupActions by lazy {
        object : MissingGroupActions {
            override suspend fun check(row: BackupFileEntity): MissingBlock? = checkMissingCopy(row)

            override suspend fun restore(row: BackupFileEntity): MissingRestore = withContext(Dispatchers.IO) {
                val path = row.remotePath ?: return@withContext MissingRestore(block = MissingBlock.CHANGED)
                pausingNasDeletes(listOf(path)) {
                    val queued = RestoreWorker.startGuarded(WorkManager.getInstance(context), restoreQueue, path) {
                        mediaScanLock.withLock {
                            if (unchanged(row)) restoreQueue.add(listOf(path)) else null
                        }
                    }
                    when {
                        queued == null -> MissingRestore(block = MissingBlock.CHANGED)
                        queued.workId == null -> MissingRestore(block = MissingBlock.BUSY)
                        else -> MissingRestore(workId = queued.workId)
                    }
                }
            }

            override suspend fun backUpAgain(row: BackupFileEntity): MissingBlock? =
                backUpAgain(row) { BackupScheduler(WorkManager.getInstance(context)).runNow(it) }

            override suspend fun previewNas(row: BackupFileEntity): NasPreview = this@AppContainer.previewNas(row)
        }
    }

    /** Queues the phone file of [row] for a new backup and starts it with [startBackup]; null when queued. */
    private suspend fun backUpAgain(row: BackupFileEntity, startBackup: (NasSettings) -> Unit): MissingBlock? {
        exclusionBlock(row)?.let { return it }
        val queued = backUpMissingAgain(listOf(row.key)) ?: return MissingBlock.FAILED
        if (queued == 0) return MissingBlock.CHANGED
        startBackup(settings.current())
        return null
    }

    private fun observeRows(keys: List<String>): Flow<List<BackupFileEntity>> {
        val parts = keys.chunked(MAX_KEYS).map { database.files().observe(it) }
        return if (parts.isEmpty()) flowOf(emptyList()) else combine(parts) { lists -> lists.flatMap { it } }
    }

    /**
     * Checks right before an explicit action on [snapshot], a file another app removed: the operation gate is open, no
     * delete or restore of it runs, its backup row is unchanged, the missing copy is still missing and the surviving copy
     * is still there unchanged. Null when the action may start; otherwise why not. Anything not known blocks.
     */
    private suspend fun checkMissingCopy(snapshot: BackupFileEntity): MissingBlock? = withContext(Dispatchers.IO) {
        val ticket = operations.tryEnter() ?: return@withContext MissingBlock.BUSY
        ticket.use {
            val path = snapshot.remotePath
            val hidden = deletions.hidden.value
            if (snapshot.key in hidden || (path != null && (path in hidden || path in restoreQueue.allPaths()))) return@use MissingBlock.BUSY
            when (snapshot.status) {
                BackupStatus.PHONE_GONE -> {
                    if (path == null) return@use MissingBlock.CHANGED
                    val scan = scanPhone(settings.current()) ?: return@use MissingBlock.UNKNOWN
                    if (!unchanged(snapshot)) return@use MissingBlock.CHANGED
                    when (scan.evidence.presence.of(path)) {
                        PhonePresence.ABSENT -> {}
                        PhonePresence.PRESENT -> return@use MissingBlock.REAPPEARED
                        else -> return@use MissingBlock.UNKNOWN
                    }
                    if (!baseThere(path)) return@use MissingBlock.UNKNOWN
                    val entry = statNas(path) ?: return@use MissingBlock.UNKNOWN
                    when {
                        entry.isEmpty -> MissingBlock.SURVIVOR_GONE
                        entry.get().isDirectory || entry.get().size != snapshot.size -> MissingBlock.CHANGED
                        else -> null
                    }
                }
                BackupStatus.NAS_GONE -> {
                    if (!unchanged(snapshot)) return@use MissingBlock.CHANGED
                    val phone = phoneFile(snapshot) ?: return@use MissingBlock.UNKNOWN
                    when {
                        phone.isEmpty -> return@use MissingBlock.SURVIVOR_GONE
                        phone.get() != (snapshot.size to snapshot.modifiedAt) -> return@use MissingBlock.CHANGED
                    }
                    // Without a known content the NAS path is of an older version: a file there is no copy of this one.
                    if (path == null || snapshot.sha256 == null) return@use null
                    if (!baseThere(path)) return@use MissingBlock.UNKNOWN
                    val entry = statNas(path) ?: return@use MissingBlock.UNKNOWN
                    // A NAS file of another size is no copy of this one either (see NasVerifier); a new backup never overwrites it.
                    if (entry.isPresent && (snapshot.size <= 0 || entry.get().size == snapshot.size)) MissingBlock.REAPPEARED else null
                }
                else -> MissingBlock.CHANGED
            }
        }
    }

    private suspend fun unchanged(snapshot: BackupFileEntity): Boolean {
        val row = database.files().get(snapshot.key) ?: return false
        return row.status == snapshot.status && row.remotePath == snapshot.remotePath && row.sha256 == snapshot.sha256 && row.uri == snapshot.uri &&
            row.size == snapshot.size && row.modifiedAt == snapshot.modifiedAt
    }

    /** Whether the NAS base folder of [path] is there now; false when it is not (e.g. not mounted) or cannot be read. */
    private suspend fun baseThere(path: String): Boolean = try {
        nasBaseFolderThere(settings.current(), path) { p -> nasSessions.use { it.stat(p) } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(MISSING_TAG, "NAS folder not checked: ${e.javaClass.simpleName}")
        false
    }

    /** The NAS copy of [row] as it is now, read when the group viewer first shows it; see [NasPreview]. */
    private suspend fun previewNas(row: BackupFileEntity): NasPreview = withContext(Dispatchers.IO) {
        val path = row.remotePath ?: return@withContext NasPreview(block = MissingBlock.CHANGED)
        if (!baseThere(path)) return@withContext NasPreview(block = MissingBlock.UNKNOWN)
        val entry = statNas(path) ?: return@withContext NasPreview(block = MissingBlock.UNKNOWN)
        val found = entry.orElse(null) ?: return@withContext NasPreview(block = MissingBlock.SURVIVOR_GONE)
        val time = found.modifiedAt
        if (found.isDirectory || time == null) NasPreview(block = MissingBlock.CHANGED) else NasPreview(NasPin(found.size, time.toEpochMilli()))
    }

    /** The NAS entry at [path] (empty when there is none), or null when the NAS cannot be read now. */
    private suspend fun statNas(path: String): Optional<RemoteEntry>? = try {
        Optional.ofNullable(nasSessions.use { it.stat(path) })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(MISSING_TAG, "NAS copy not checked: ${e.javaClass.simpleName}")
        null
    }

    /** Size and modification time of the phone file of [row] now (empty when it is gone), or null when not readable. */
    private fun phoneFile(row: BackupFileEntity): Optional<Pair<Long, Long>>? = try {
        if (row.source == MediaStoreScanner.SOURCE) {
            val id = row.key.removePrefix("${MediaStoreScanner.SOURCE}:").toLongOrNull() ?: return null
            Optional.ofNullable(MediaStoreScanner(context.contentResolver).scanOne(id)?.let { it.size to it.modifiedAt })
        } else {
            val columns = arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            context.contentResolver.query(row.uri.toUri(), columns, null, null, null)?.use { c ->
                Optional.ofNullable(if (c.moveToFirst()) c.getLong(0) to c.getLong(1) else null)
            }
        }
    } catch (_: FileNotFoundException) {
        Optional.empty()
    } catch (e: RuntimeException) {
        Log.w(MISSING_TAG, "Phone copy not checked: ${e.javaClass.simpleName}")
        null
    }

    /** All photos/videos in the NAS folder [path] and its subfolders, for restoring a whole folder. */
    private suspend fun collectFolder(path: String): List<String> {
        val found = mutableListOf<String>()
        val walker = NasTreeWalker(path)
        while (!walker.isDone) nasSessions.use { walker.next(it, minMedia = 500) }.forEach { f -> f.media.mapTo(found) { it.path } }
        return found
    }

    suspend fun setLocked(scope: LockScope, id: String, locked: Boolean) {
        val dao = database.locks()
        if (locked) dao.lock(LockEntity(scope, id)) else dao.unlock(scope, id)
    }

    /** The phone scan of the Phone tab; the exclusions screen uses the same one. */
    private suspend fun scanPhoneMedia(): List<io.github.dewitweb.nasbackup.app.data.ScannedFile> = withContext(Dispatchers.IO) { MediaStoreScanner(context.contentResolver).scan(includeVideos = true) }

    fun phoneGalleryViewModel() = PhoneGalleryViewModel(
        scan = { scanPhoneMedia() },
        changes = MediaStoreChanges.of(context.contentResolver),
        statuses = phoneBackups(MediaStoreScanner.SOURCE, database.files().statuses(MediaStoreScanner.SOURCE), settings.settings)
            .flowOn(Dispatchers.Default),
        locks = database.locks().locked(LockScope.PHONE),
        setLocked = { key, locked -> setLocked(LockScope.PHONE, key, locked) },
        byFolder = settings.settings.map { it.phoneByFolder }.distinctUntilChanged(),
        setByFolder = { v -> settings.update { it.copy(phoneByFolder = v) } },
        folderSortDescending = settings.settings.map { it.folderSortDescending }.distinctUntilChanged(),
        setFolderSortDescending = { v -> settings.update { it.copy(folderSortDescending = v) } },
        hidden = deletions.hidden,
        trashed = deletions.executed.filter { it.phoneTrashed }.map { result -> result.plan.phone.mapTo(HashSet()) { it.key } },
        decideDelete = { targets, choice, shownOnNas ->
            try {
                deleteExecutor.decide(targets, choice, shownOnNas)
            } catch (e: Exception) {
                if (e !is CancellationException) Log.w(PhoneTrash.TAG, "Cannot decide the grouped delete", e)
                throw e
            }
        },
        askManageMedia = ::askManageMedia,
        declineManageMedia = { settings.setManageMediaDeclined(true) },
        scheduleDelete = { plan -> deletions.scheduleBatch(plan) != null },
        hasOriginals = { plan ->
            withContext(Dispatchers.IO) { plan.plans.any { it.nasPath?.let { path -> database.nasOriginals().blocks(path, false) } == true } }
        },
        approveOriginal = deleteExecutor::approveOriginal,
        exclusions = shownExclusions,
        excludePhotos = { files -> exclusionStore.excludePhotos(files) },
        includePhotos = { keys -> exclusionStore.includePhotos(keys) },
        warn = { message, cause -> Log.w(PHONE_GALLERY_TAG, message, cause) },
    )

    fun exclusionsViewModel() = ExclusionsViewModel(
        scan = { scanPhoneMedia() },
        exclusions = exclusionStore.exclusions,
        damaged = exclusionStore.damaged,
        setFolderExcluded = { path, excluded -> exclusionStore.setFolderExcluded(path, excluded) },
        setAppExcluded = { name, excluded -> exclusionStore.setAppExcluded(name, excluded) },
        includePhotos = { keys -> exclusionStore.includePhotos(keys) },
        removeDamaged = { exclusionStore.removeDamaged() },
    )

    /** As before a swipe delete: a grant clears a remembered decline; true when "Media beheren" should be asked about first. */
    private suspend fun askManageMedia(): Boolean {
        val granted = phoneTrash.manageMediaGranted()
        val stored = settings.manageMediaDeclined.first()
        val declined = ManageMediaPrompt.declinedAfter(stored, granted)
        if (declined != stored) settings.setManageMediaDeclined(declined)
        return ManageMediaPrompt.shouldAsk(declined, granted)
    }

    fun nasGalleryViewModel() = NasGalleryViewModel(
        rootDir = { settings.current().photoBaseDir },
        browse = { path -> nasSessions.use { NasBrowser().list(it, path) } },
        continuous = { settings.current().nasContinuous },
        walk = { walker -> nasSessions.use { walker.next(it) } },
        capturedAt = { paths -> database.contentIndex().capturedAt(paths) },
        locks = database.locks().locked(LockScope.NAS),
        setLocked = { path, locked -> setLocked(LockScope.NAS, path, locked) },
        setContinuous = { v -> settings.update { it.copy(nasContinuous = v) } },
        folderSortDescending = settings.settings.map { it.folderSortDescending }.distinctUntilChanged(),
        setFolderSortDescending = { v -> settings.update { it.copy(folderSortDescending = v) } },
        hidden = deletions.hidden,
        deleted = merge(
            deletions.executed.filter { it.nasDeleted }.mapNotNull { it.plan.nasPath },
            nasRemovedPaths,
        ),
        startRestore = ::startRestore,
        onRestoreFailed = { Log.w(RESTORE_TAG, "Cannot queue the restore", it) },
        presence = phonePresence,
        restoring = restoringPaths,
        finishedRestores = finishedRestores,
        collectFolder = ::collectFolder,
        searchPhone = phoneSearch::search,
        backupRuns = nasPhotoChanges.runs,
    )

    /**
     * NAS paths in restore lists whose restore is running or waiting to run; a kept list without such work (it gave up)
     * is not shown as restoring. Updated whenever a restore changes state.
     */
    private val restoringPaths: Flow<Set<String>>
        get() = WorkManager.getInstance(context).getWorkInfosByTagFlow(RestoreWorker.TAG)
            .map { infos -> withContext(Dispatchers.IO) { restoreQueue.pathsOf(RestoreWorker.activeRequests(infos)) } }
            .distinctUntilChanged()

    /** Ids of the restores that ended (done, given up or cancelled). */
    private val finishedRestores: Flow<Set<UUID>>
        get() = WorkManager.getInstance(context).getWorkInfosByTagFlow(RestoreWorker.TAG)
            .map { infos -> infos.filter { it.state.isFinished }.mapTo(HashSet()) { it.id } }
            .distinctUntilChanged()

    val restoreQueue: RestoreQueue by lazy { RestoreQueue(File(context.filesDir, "restore")) }

    fun restoreRunner(settings: NasSettings): RestoreRunner {
        val restorer = PhoneRestorer(
            phone = AndroidPhoneMediaStore(context.contentResolver),
            baseDir = settings.photoBaseDir,
            // Rows from a restored database backup have no phone URI.
            backedUpUris = { path -> database.files().urisFor(path).filter { it.startsWith("content://") } },
            index = RoomUploadIndex(database.contentIndex()),
            knownCapturedAt = database.contentIndex()::knownCapturedAt,
            recordBackedUp = database.files()::recordRestored,
            mediaScanLock = mediaScanLock,
            warn = { Log.w(RESTORE_TAG, it) },
        )
        return RestoreRunner(nasConnector(settings.sftpConfigs()), restorer, onRestored = { path ->
            // The user wants the file on the phone: a NAS delete queued for it that sent nothing is cancelled.
            try {
                nasDeletes.onRestored(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(RESTORE_TAG, "A queued NAS delete of a restored file was not cancelled", e)
            }
        })
    }

    /**
     * Saves [paths] as a restore list and queues it behind any running restore. The phone is scanned first: files it has
     * now are left out (the restorer checks each file again). When the scan fails nothing is left out here.
     */
    private suspend fun startRestore(paths: List<String>): RestoreQueued = withContext(Dispatchers.IO) {
        val current = settings.current()
        val index = scanPhone(current)?.evidence?.presence
        val (onPhone, rest) = paths.distinct().partition { index?.of(it) == PhonePresence.PRESENT }
        val queued = if (rest.isEmpty()) {
            RestoreQueued(queued = 0)
        } else {
            pausingNasDeletes(rest) { RestoreWorker.start(WorkManager.getInstance(context), restoreQueue, rest) }
        }
        queued.copy(onPhone = onPhone.size)
    }

    fun resumeRestores() {
        appScope.launch(Dispatchers.IO) {
            if (awaitRiskAccepted()) runCatching { RestoreWorker.resumeAll(WorkManager.getInstance(context), restoreQueue) }
        }
    }

    fun restoreViewModel(): RestoreViewModel {
        val workManager = WorkManager.getInstance(context)
        val restores = workManager.getWorkInfosByTagFlow(RestoreWorker.TAG)
        return RestoreViewModel(
            resumeKept = { withContext(Dispatchers.IO) { runCatching { RestoreWorker.resumeAll(workManager, restoreQueue) } } },
            running = restores.map { infos ->
                infos.firstOrNull { it.state == WorkInfo.State.RUNNING }?.progress?.let { p ->
                    RestoreProgress(p.getInt(RestoreWorker.KEY_DONE, 0), p.getInt(RestoreWorker.KEY_TOTAL, 0))
                }
            },
            finished = restores.map(RestoreWorker::lastSummary).distinctUntilChanged(),
            dismissedAt = settings.restoreResultDismissedAt,
            setDismissedAt = settings::setRestoreResultDismissedAt,
        )
    }

    fun settingsViewModel(onSaved: (NasSettings) -> Unit) =
        SettingsViewModel(
            repository = settings,
            testConnection = ConnectionTester(connect = { config -> requireRiskAccepted(); SftpRemoteFs.connect(config) })::test,
            onSaved = onSaved,
            grants = folderGrants,
        )

    fun statusViewModel(
        scheduler: BackupScheduler,
        verifyNas: suspend (NasSettings) -> NasCheck = ::checkNas,
    ): StatusViewModel {
        val dao = database.files()
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val inventory = settings.settings.flatMapLatest { value ->
            val binding = try {
                if (value.hostKeyFingerprint.isNullOrBlank()) null
                else value.deleteScope() to io.github.dewitweb.nasbackup.core.backup.RemotePaths.normalizeBaseDir(value.photoBaseDir)
            } catch (_: IllegalArgumentException) {
                null
            }
            if (binding == null) flowOf(null) else combine(
                database.nasIndex().observeLatest(binding.first, binding.second),
                database.nasIndex().observeCount(binding.first, binding.second),
            ) { run, count -> if (run == null) null else binding.first to count }
        }
        // The rows are only read while something is excluded.
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val excluded = shownExclusions.flatMapLatest { rules ->
            if (rules.isEmpty) flowOf(emptyList())
            else combine(dao.withoutBackup(MediaStoreScanner.SOURCE), dao.backedUp(MediaStoreScanner.SOURCE)) { without, backedUp ->
                (without + backedUp).filter(rules::excludes)
            }
        }.flowOn(Dispatchers.Default)
        return StatusViewModel(
            settings = settings.settings,
            counts = dao.statusCounts(),
            failedFiles = dao.failed(),
            workInfos = WorkManager.getInstance(context).getWorkInfosByTagFlow(BackupScheduler.TAG),
            startBackup = scheduler::runNow,
            retryFailed = dao::retryFailed,
            verifyNas = verifyNas,
            checks = nasChecks.latest,
            inventory = inventory,
            excluded = excluded,
            conditions = DeviceConditionsMonitor(context).observe(),
            askFirst = ::backupQuestion,
            backUpAgain = ::backUpMissingAgain,
            notTaken = videosNotTaken,
            gone = listedGone { true },
        )
    }

    private companion object {
        const val RESTORE_TAG = "NasBackupRestore"
        const val MISSING_TAG = "NasBackupMissing"
        const val PHONE_GALLERY_TAG = "NasBackupPhoneGallery"

        const val MISSING_DEBOUNCE_MS = 1_000L
        const val MAX_KEYS = 500
    }
}
