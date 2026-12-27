package io.github.dewitweb.nasbackup.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.delete.ManageMediaPrompt
import io.github.dewitweb.nasbackup.app.delete.PhoneTrash
import io.github.dewitweb.nasbackup.app.delete.showDeletionNotices
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryScreen
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryScreen
import io.github.dewitweb.nasbackup.app.gallery.ViewerHost
import io.github.dewitweb.nasbackup.app.gallery.ViewerRequest
import io.github.dewitweb.nasbackup.app.gallery.viewerRequest
import io.github.dewitweb.nasbackup.app.restore.RestoreScreen
import io.github.dewitweb.nasbackup.app.share.ShareEvent
import io.github.dewitweb.nasbackup.app.share.ShareProgressDialog
import io.github.dewitweb.nasbackup.app.settings.SettingsScreen
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.status.StatusScreen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val container get() = (application as NasBackupApp).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme { App() } }
    }

    override fun onDestroy() {
        container.phoneTrash.onActivityDestroyed(finishing = isFinishing && !isChangingConfigurations)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            val declined = container.settings.manageMediaDeclined.first()
            if (ManageMediaPrompt.declinedAfter(declined, container.phoneTrash.manageMediaGranted()) != declined) {
                container.settings.setManageMediaDeclined(false)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /**
     * Continues restores that could not start in the background, now that the app is in the foreground.
     * On a normal start the restore view model does this.
     */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action == ACTION_RESUME_RESTORE) container.resumeRestores()
    }

    @Composable
    private fun App() {
        val scheduler = remember { BackupScheduler(this) }
        var tab by rememberSaveable { mutableStateOf(Tab.STATUS) }
        var hasMediaPermission by remember { mutableStateOf(hasMediaPermission()) }
        var viewer by remember { mutableStateOf<ViewerRequest?>(null) }
        val manageMediaDeclined by container.settings.manageMediaDeclined.collectAsStateWithLifecycle(initialValue = true)
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        val shareFailedText = stringResource(R.string.share_failed)
        val share = container.shares
        LaunchedEffect(Unit) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                share.events.collect { event ->
                    when (event) {
                        is ShareEvent.Ready -> startActivity(event.chooser)
                        ShareEvent.Failed -> scope.launch { snackbar.showSnackbar(shareFailedText) }
                    }
                }
            }
        }

        val phoneVm = viewModel { container.phoneGalleryViewModel() }
        val nasVm = viewModel { container.nasGalleryViewModel() }
        val restoreBrowseVm = viewModel(key = "restoreBrowse") { container.nasGalleryViewModel(browseOnly = true) }
        val restoreVm = viewModel { container.restoreViewModel() }
        val statusVm = viewModel { container.statusViewModel(scheduler) }
        val settingsVm = viewModel {
            container.settingsViewModel(onSaved = { saved ->
                scheduler.schedulePeriodic(saved)
                nasVm.reload()
                restoreBrowseVm.reload()
            })
        }
        val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            hasMediaPermission = hasMediaPermission()
            if (hasMediaPermission) phoneVm.refresh()
        }
        val requestPermission = { permissionLauncher.launch(requestedPermissions()) }
        val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            uri?.let { settingsVm.addFolder(takeFolder(it)) }
        }
        var shownTrashRequest by rememberSaveable { mutableStateOf<Long?>(null) }
        val trashLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            shownTrashRequest?.let { container.phoneTrash.onResult(it, result.resultCode == RESULT_OK) }
            shownTrashRequest = null
        }
        LaunchedEffect(Unit) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.phoneTrash.requests.collect { request ->
                    if (container.phoneTrash.launching(request)) {
                        shownTrashRequest = request.id
                        try {
                            trashLauncher.launch(IntentSenderRequest.Builder(request.sender).build())
                        } catch (e: Exception) {
                            Log.w(PhoneTrash.TAG, "Cannot launch the trash confirmation", e)
                            shownTrashRequest = null
                            container.phoneTrash.onResult(request.id, false)
                        }
                        request.awaitDone()
                    }
                }
            }
        }
        LaunchedEffect(Unit) {
            showDeletionNotices(container.deletions.notices, snackbar, resources) { container.deletions.undo(it) }
        }

        Scaffold(
            bottomBar = { MainNavigationBar(tab, onSelect = { tab = it }) },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { padding ->
            val modifier = Modifier.padding(padding)
            when (tab) {
                Tab.PHONE -> PhoneGalleryScreen(
                    state = phoneVm.state.collectAsStateWithLifecycle().value,
                    hasMediaPermission = hasMediaPermission,
                    onRequestPermission = requestPermission,
                    onOpen = { item -> viewer = phoneVm.state.value.viewerRequest(item) },
                    onToggleLock = phoneVm::toggleLock,
                    onViewChange = phoneVm::showByFolder,
                    onToggleSort = phoneVm::toggleFolderSort,
                    onOpenFolder = phoneVm::openFolder,
                    onCloseFolder = phoneVm::closeFolder,
                    onStartSelection = { phoneVm.startSelection(it.key) },
                    onToggleSelected = { phoneVm.toggleSelected(it.key) },
                    onShareSelected = {
                        share.sharePhone(phoneVm.state.value.selectedItems)
                        phoneVm.clearSelection()
                    },
                    onCancelSelection = phoneVm::clearSelection,
                    modifier = modifier,
                )
                Tab.NAS -> NasGalleryScreen(
                    state = nasVm.state.collectAsStateWithLifecycle().value,
                    onOpenFolder = nasVm::open,
                    onUp = nasVm::up,
                    onRetry = nasVm::retry,
                    onOpenSettings = { tab = Tab.SETTINGS },
                    onOpen = { media -> viewer = nasVm.state.value.viewerRequest(media) },
                    modifier = modifier,
                    onLoadMore = nasVm::loadMore,
                    onToggleLock = { nasVm.toggleLock(it.path) },
                    onViewChange = nasVm::showContinuous,
                    onToggleSort = nasVm::toggleFolderSort,
                    onStartSelection = { nasVm.startSelection(it.path) },
                    onToggleSelected = { nasVm.toggleSelected(it.path) },
                    onShareSelected = {
                        share.shareNas(nasVm.state.value.selectedMedia)
                        nasVm.clearSelection()
                    },
                    onCancelSelection = nasVm::clearSelection,
                )
                Tab.RESTORE -> RestoreScreen(
                    browse = restoreBrowseVm.state.collectAsStateWithLifecycle().value,
                    state = restoreVm.state.collectAsStateWithLifecycle().value,
                    onOpenFolder = restoreBrowseVm::open,
                    onUp = restoreBrowseVm::up,
                    onRetry = restoreBrowseVm::retry,
                    onOpenSettings = { tab = Tab.SETTINGS },
                    onToggle = { restoreVm.toggle(it.path) },
                    onSelectFolder = restoreVm::selectFolder,
                    onClear = restoreVm::clear,
                    onStart = restoreVm::start,
                    modifier = modifier,
                )
                Tab.STATUS -> StatusScreen(
                    state = statusVm.state.collectAsStateWithLifecycle().value,
                    hasMediaPermission = hasMediaPermission,
                    onRequestPermission = requestPermission,
                    onOpenSettings = { tab = Tab.SETTINGS },
                    onBackupNow = statusVm::backupNow,
                    onRetryFailed = statusVm::retryFailedFiles,
                    onVerifyNas = statusVm::verifyNas,
                    modifier = modifier,
                )
                Tab.SETTINGS -> SettingsScreen(
                    state = settingsVm.state.collectAsStateWithLifecycle().value,
                    onEdit = settingsVm::edit,
                    onAddFolder = { folderPicker.launch(null) },
                    onRemoveFolder = settingsVm::removeFolder,
                    onSave = settingsVm::save,
                    onTest = settingsVm::test,
                    onConfirmHostKey = settingsVm::confirmHostKey,
                    onDismissTestResult = settingsVm::dismissTestResult,
                    modifier = modifier,
                )
            }
        }
        viewer?.let { request ->
            ViewerHost(
                request, phoneVm, nasVm, container.nasImages,
                openNasVideo = container::nasVideoConnection,
                deletions = container.deletions,
                deleter = container.deleteExecutor,
                phoneTrash = container.phoneTrash,
                manageMediaDeclined = manageMediaDeclined,
                onSetManageMediaDeclined = { container.settings.setManageMediaDeclined(it) },
                snackbar = snackbar,
                share = share,
                onClose = { viewer = null },
            )
        }
        ShareProgressDialog(share)
    }

    @Composable
    private fun MainNavigationBar(selected: Tab, onSelect: (Tab) -> Unit) {
        NavigationBar {
            Tab.entries.forEach { tab ->
                NavigationBarItem(
                    selected = tab == selected,
                    onClick = { onSelect(tab) },
                    icon = { Icon(tab.icon, null) },
                    label = { Text(stringResource(tab.label)) },
                )
            }
        }
    }

    private enum class Tab(val icon: ImageVector, val label: Int) {
        PHONE(Icons.Default.PhotoLibrary, R.string.tab_phone),
        NAS(Icons.Default.Storage, R.string.tab_nas),
        RESTORE(Icons.Default.CloudDownload, R.string.tab_restore),
        STATUS(Icons.Default.CloudUpload, R.string.tab_status),
        SETTINGS(Icons.Default.Settings, R.string.tab_settings),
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
        const val ACTION_RESUME_RESTORE = "io.github.dewitweb.nasbackup.RESUME_RESTORE"

        /** NAS folder name for a SAF tree document id such as `primary:Download/WhatsApp` → `WhatsApp`. */
        fun folderName(treeDocumentId: String): String =
            treeDocumentId.substringAfterLast(':').trimEnd('/').substringAfterLast('/').ifBlank { "Telefoon" }
    }
}
