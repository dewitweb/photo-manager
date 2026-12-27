package io.github.dewitweb.nasbackup.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.work.WorkManager
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.gallery.MediaViewer
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryScreen
import io.github.dewitweb.nasbackup.app.gallery.NasImage
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryViewModel
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryScreen
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryViewModel
import io.github.dewitweb.nasbackup.app.gallery.ViewerRequest
import io.github.dewitweb.nasbackup.app.gallery.viewerRequest
import io.github.dewitweb.nasbackup.app.settings.ConnectionTester
import io.github.dewitweb.nasbackup.app.settings.SettingsScreen
import io.github.dewitweb.nasbackup.app.settings.SettingsViewModel
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.app.status.StatusScreen
import io.github.dewitweb.nasbackup.app.status.StatusViewModel
import io.github.dewitweb.nasbackup.core.media.NasBrowser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val container get() = (application as NasBackupApp).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme { App() } }
    }

    @Composable
    private fun App() {
        val scheduler = remember { BackupScheduler(this) }
        var tab by rememberSaveable { mutableIntStateOf(TAB_STATUS) }
        var hasMediaPermission by remember { mutableStateOf(hasMediaPermission()) }
        var viewer by remember { mutableStateOf<ViewerRequest?>(null) }
        val phoneVm: PhoneGalleryViewModel = viewModel(
            factory = viewModelFactory {
                initializer {
                    PhoneGalleryViewModel(
                        scan = { withContext(Dispatchers.IO) { MediaStoreScanner(contentResolver).scan(includeVideos = true) } },
                        statuses = container.database.files().statuses(MediaStoreScanner.SOURCE),
                        locks = container.database.locks().locked(LockScope.PHONE),
                        setLocked = { key, locked -> container.setLocked(LockScope.PHONE, key, locked) },
                        byFolder = container.settings.settings.map { it.phoneByFolder }.distinctUntilChanged(),
                        setByFolder = { v -> container.settings.update { it.copy(phoneByFolder = v) } },
                    )
                }
            },
        )
        val nasVm: NasGalleryViewModel = viewModel(
            factory = viewModelFactory {
                initializer {
                    NasGalleryViewModel(
                        rootDir = { container.settings.current().photoBaseDir },
                        browse = { path -> container.nasSessions.use { NasBrowser().list(it, path) } },
                        continuous = { container.settings.current().nasContinuous },
                        walk = { walker -> container.nasSessions.use { walker.next(it) } },
                        locks = container.database.locks().locked(LockScope.NAS),
                        setLocked = { path, locked -> container.setLocked(LockScope.NAS, path, locked) },
                        setContinuous = { v -> container.settings.update { it.copy(nasContinuous = v) } },
                    )
                }
            },
        )
        val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            hasMediaPermission = hasMediaPermission()
            if (hasMediaPermission) phoneVm.refresh()
        }

        val settingsVm: SettingsViewModel = viewModel(
            factory = viewModelFactory {
                initializer {
                    SettingsViewModel(
                        repository = container.settings,
                        testConnection = ConnectionTester()::test,
                        onSaved = { saved ->
                            scheduler.schedulePeriodic(saved)
                            nasVm.reload()
                        },
                    )
                }
            },
        )
        val statusVm: StatusViewModel = viewModel(
            factory = viewModelFactory {
                initializer {
                    val dao = container.database.files()
                    StatusViewModel(
                        settings = container.settings.settings,
                        counts = dao.statusCounts(),
                        failedFiles = dao.failed(),
                        workInfos = WorkManager.getInstance(this@MainActivity).getWorkInfosByTagFlow(BackupScheduler.TAG),
                        startBackup = scheduler::runNow,
                        retryFailed = dao::retryFailed,
                        verifyNas = container.nasVerifier()::verify,
                    )
                }
            },
        )
        val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            uri?.let { settingsVm.addFolder(takeFolder(it)) }
        }

        Scaffold(
            bottomBar = {
                NavigationBar {
                    NavigationBarItem(
                        selected = tab == TAB_PHONE,
                        onClick = { tab = TAB_PHONE },
                        icon = { Icon(Icons.Default.PhotoLibrary, null) },
                        label = { Text(stringResource(R.string.tab_phone)) },
                    )
                    NavigationBarItem(
                        selected = tab == TAB_NAS,
                        onClick = { tab = TAB_NAS },
                        icon = { Icon(Icons.Default.Storage, null) },
                        label = { Text(stringResource(R.string.tab_nas)) },
                    )
                    NavigationBarItem(
                        selected = tab == TAB_STATUS,
                        onClick = { tab = TAB_STATUS },
                        icon = { Icon(Icons.Default.CloudUpload, null) },
                        label = { Text(stringResource(R.string.tab_status)) },
                    )
                    NavigationBarItem(
                        selected = tab == TAB_SETTINGS,
                        onClick = { tab = TAB_SETTINGS },
                        icon = { Icon(Icons.Default.Settings, null) },
                        label = { Text(stringResource(R.string.tab_settings)) },
                    )
                }
            },
        ) { padding ->
            when (tab) {
                TAB_PHONE -> PhoneGalleryScreen(
                    state = phoneVm.state.collectAsStateWithLifecycle().value,
                    hasMediaPermission = hasMediaPermission,
                    onRequestPermission = { permissionLauncher.launch(requestedPermissions()) },
                    onOpen = { item -> viewer = phoneVm.state.value.viewerRequest(item) },
                    onToggleLock = phoneVm::toggleLock,
                    onViewChange = phoneVm::showByFolder,
                    onOpenFolder = phoneVm::openFolder,
                    onCloseFolder = phoneVm::closeFolder,
                    modifier = Modifier.padding(padding),
                )
                TAB_NAS -> NasGalleryScreen(
                    state = nasVm.state.collectAsStateWithLifecycle().value,
                    onOpenFolder = nasVm::open,
                    onUp = nasVm::up,
                    onRetry = nasVm::retry,
                    onOpenSettings = { tab = TAB_SETTINGS },
                    onOpen = { media -> viewer = nasVm.state.value.viewerRequest(media) },
                    modifier = Modifier.padding(padding),
                    onLoadMore = nasVm::loadMore,
                    onToggleLock = { nasVm.toggleLock(it.path) },
                    onViewChange = nasVm::showContinuous,
                )
                TAB_STATUS -> StatusScreen(
                    state = statusVm.state.collectAsStateWithLifecycle().value,
                    hasMediaPermission = hasMediaPermission,
                    onRequestPermission = { permissionLauncher.launch(requestedPermissions()) },
                    onOpenSettings = { tab = TAB_SETTINGS },
                    onBackupNow = statusVm::backupNow,
                    onRetryFailed = statusVm::retryFailedFiles,
                    onVerifyNas = statusVm::verifyNas,
                    modifier = Modifier.padding(padding),
                )
                TAB_SETTINGS -> SettingsScreen(
                    state = settingsVm.state.collectAsStateWithLifecycle().value,
                    onEdit = settingsVm::edit,
                    onAddFolder = { folderPicker.launch(null) },
                    onRemoveFolder = settingsVm::removeFolder,
                    onSave = settingsVm::save,
                    onTest = settingsVm::test,
                    onConfirmHostKey = settingsVm::confirmHostKey,
                    onDismissTestResult = settingsVm::dismissTestResult,
                    modifier = Modifier.padding(padding),
                )
            }
        }
        viewer?.let { request ->
            MediaViewer(
                request,
                onClose = { viewer = null },
                lookupTakenAt = { item -> (item.image as? NasImage)?.let { container.nasImages.takenAt(it) } },
                locked = when (request.lockScope) {
                    LockScope.PHONE -> phoneVm.state.collectAsStateWithLifecycle().value.items
                        .filter { it.locked }.mapTo(HashSet()) { it.key }
                    LockScope.NAS -> nasVm.state.collectAsStateWithLifecycle().value.locked
                },
                onToggleLock = { item ->
                    when (request.lockScope) {
                        LockScope.PHONE -> phoneVm.state.value.items.firstOrNull { it.key == item.id }?.let(phoneVm::toggleLock)
                        LockScope.NAS -> nasVm.toggleLock(item.id)
                    }
                },
            )
        }
    }

    /** Keeps read access to the chosen folder across reboots and derives its name for the NAS. */
    private fun takeFolder(uri: Uri): BackupFolder {
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return BackupFolder(uri.toString(), folderName(DocumentsContract.getTreeDocumentId(uri)))
    }

    private fun requestedPermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
            add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        add(Manifest.permission.ACCESS_MEDIA_LOCATION)
    }.toTypedArray()

    /** Full access is required; "selected photos only" access would silently skip most of the gallery. */
    private fun hasMediaPermission(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return checkSelfPermission(required) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val TAB_PHONE = 0
        private const val TAB_NAS = 1
        private const val TAB_STATUS = 2
        private const val TAB_SETTINGS = 3

        /** NAS folder name for a SAF tree document id such as `primary:Download/WhatsApp` → `WhatsApp`. */
        fun folderName(treeDocumentId: String): String =
            treeDocumentId.substringAfterLast(':').trimEnd('/').substringAfterLast('/').ifBlank { "Telefoon" }
    }
}
