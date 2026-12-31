// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.provider.DocumentsContract
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.delete.ManageMediaPrompt
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.delete.PhoneTrash
import io.github.dewitweb.nasbackup.app.delete.showBatchNotices
import io.github.dewitweb.nasbackup.app.delete.showDeletionNotices
import io.github.dewitweb.nasbackup.app.gallery.ExoVideoPlayer
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryScreen
import io.github.dewitweb.nasbackup.app.gallery.NasImage
import io.github.dewitweb.nasbackup.app.gallery.PhoneDeleteDialogs
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryScreen
import io.github.dewitweb.nasbackup.app.gallery.ViewerHost
import io.github.dewitweb.nasbackup.app.gallery.ViewerRequest
import io.github.dewitweb.nasbackup.app.gallery.viewerRequest
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.app.share.ShareEvent
import io.github.dewitweb.nasbackup.app.share.ShareProgressDialog
import io.github.dewitweb.nasbackup.app.sharedcopy.ProposalWaits
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareProposalScreen
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareScreenState
import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.RiskConsentGate
import io.github.dewitweb.nasbackup.app.settings.SettingsScreen
import io.github.dewitweb.nasbackup.app.settings.SettingsViewModel
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.status.DifferenceGroupViewer
import io.github.dewitweb.nasbackup.app.status.DifferencesScreen
import io.github.dewitweb.nasbackup.app.status.DifferencesViewModel
import io.github.dewitweb.nasbackup.app.status.MissingFilesDialog
import io.github.dewitweb.nasbackup.app.status.MissingGroupViewer
import io.github.dewitweb.nasbackup.app.status.MissingPhotoGroupKind
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupDialogs
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupMessage
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupNow
import io.github.dewitweb.nasbackup.app.dbbackup.DbConfigStatus
import io.github.dewitweb.nasbackup.app.dbbackup.DbDatabaseStatus
import io.github.dewitweb.nasbackup.app.status.MissingGroups
import io.github.dewitweb.nasbackup.app.status.StatusScreen
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.update.UpdateCheckWorker
import io.github.dewitweb.nasbackup.app.update.UpdateDialog
import io.github.dewitweb.nasbackup.app.update.UpdateSettings
import androidx.core.net.toUri
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class MainActivity : ComponentActivity() {
    private val container get() = (application as NasBackupApp).container
    private val blockScreenCapture = MutableStateFlow<Boolean?>(null)

    /** Every screen, the risk warning included, uses the app language chosen in the settings (Dutch by default). */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        val language = (newBase.applicationContext as NasBackupApp).appLanguage
        shownLanguage = language
        LocaleList.setDefault(LocaleList(language.locale))
        applyOverrideConfiguration(language.configuration())
    }

    /** The language this screen was made in; see [recreateIfLanguageChanged]. */
    private var shownLanguage: AppLanguage? = null

    /** Shows the screen in the app language once that was changed elsewhere (e.g. restored settings); else nothing. */
    private fun recreateIfLanguageChanged() {
        if ((application as NasBackupApp).appLanguage != shownLanguage) recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    container.settings.blockScreenCapture.collect { block ->
                        if (block) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        blockScreenCapture.value = block
                    }
                } catch (e: IOException) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    blockScreenCapture.value = null
                    Log.w(FOLDER_TAG, "Cannot read the screen capture choice", e)
                }
            }
        }
        if (savedInstanceState == null) handleIntent(intent)
        // Queued NAS deletes of a process that died go on (after the risk warning was accepted).
        container.resumeNasDeletes()
        enableEdgeToEdge()
        // Each time the screen is in front with the risk warning accepted (also when the acceptance is only read after
        // a cold start): a pending install is shown, and after Android's "install unknown apps" screen the update goes on.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                container.riskAccepted.collect { accepted ->
                    if (accepted == true) {
                        container.updates.onResumed()
                        container.resumeSharedCopies()
                    }
                }
            }
        }
        setContent {
            MaterialTheme {
                // Nothing of the app (and no NAS connection) starts before the risk warning is accepted.
                val riskAccepted by container.riskAccepted.collectAsStateWithLifecycle()
                RiskConsentGate(
                    accepted = riskAccepted,
                    onAccept = {
                        lifecycleScope.launch {
                            runCatching { container.settings.acceptRisk() }.onFailure { Log.w(CONSENT_TAG, "Cannot save the acceptance", it) }
                        }
                    },
                    onDecline = ::finishAndRemoveTask,
                ) { App() }
            }
        }
    }

    override fun onDestroy() {
        container.phoneTrash.onActivityDestroyed(finishing = isFinishing && !isChangingConfigurations)
        super.onDestroy()
    }

    override fun onStop() {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        blockScreenCapture.value = null
        super.onStop()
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

    /** Saves the language and recreates the screen in it; view models, the open tab and unsaved edits are kept. */
    private fun changeLanguage(language: AppLanguage) {
        val app = application as NasBackupApp
        if (language == app.appLanguage) return
        app.setAppLanguage(language)
        recreate()
    }

    /** Set by the "restore waiting" notification: the NAS tab shows the restore progress and result. */
    private var openNasTab by mutableStateOf(false)

    /**
     * Continues restores that could not start in the background, now that the app is in the foreground, and opens the
     * NAS tab. Each start of the screen also does this through the restore view model; a second call queues nothing twice.
     */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != ACTION_RESUME_RESTORE) return
        container.resumeRestores()
        openNasTab = true
    }

    @Composable
    private fun App() {
        val scheduler = remember { BackupScheduler(this) }
        // Null until the backup target is known; then the start tab is chosen once.
        // Saved by name: a tab removed in an update (e.g. the old restore tab) must not break restoring the screen.
        var savedTabName by rememberSaveable { mutableStateOf<String?>(null) }
        val tab = savedTab(savedTabName)
        val selectTab = { t: Tab -> savedTabName = t.name }
        val target by container.backupTarget.collectAsStateWithLifecycle()
        val shownTab = target?.let { tabFor(tab, it) }
        LaunchedEffect(shownTab) { if (shownTab != null) selectTab(shownTab) }
        // The user went from the proposal for shared copies to the settings; it is shown again on every other tab.
        var proposalAside by rememberSaveable { mutableStateOf(false) }
        // Where the photos of the proposal were chosen.
        var proposalFromNas by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(shownTab) { if (shownTab != Tab.SETTINGS) proposalAside = false }
        LaunchedEffect(openNasTab, target) {
            if (openNasTab && target != null) {
                if (target != BackupTargetState.NONE) selectTab(Tab.NAS)
                openNasTab = false
            }
        }
        LaunchedEffect(target) { if (target == BackupTargetState.NONE) scheduler.cancelAll() }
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
        // The first start is scanned by the view model already; each later start rescans, as the phone's media may have changed meanwhile.
        LaunchedEffect(Unit) {
            var firstStart = true
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (firstStart) firstStart = false else phoneVm.onShown()
            }
        }
        val nasVm = viewModel { container.nasGalleryViewModel() }
        val nasIndexVm = viewModel {
            io.github.dewitweb.nasbackup.app.indexing.NasIndexViewModel(
                container.settings.settings, container.database, WorkManager.getInstance(applicationContext),
            )
        }
        val restoreVm = viewModel { container.restoreViewModel() }
        // Kept restore lists continue when the app opens and each time it returns to the foreground (also without notifications).
        LaunchedEffect(Unit) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { restoreVm.resume() } }
        val statusVm = viewModel { container.statusViewModel(scheduler) }
        val sharedCopyVm = viewModel { container.shareProposalViewModel(startBackup = scheduler::runNow) }
        val sharedCopyState by sharedCopyVm.state.collectAsStateWithLifecycle()
        val proposalWaits = proposalAside && shownTab == Tab.SETTINGS && sharedCopyState != null
        val returnToProposal = { selectTab(if (proposalFromNas) Tab.NAS else Tab.PHONE) }
        val startSharedCopies = { ids: List<String>, nas: Boolean ->
            if (sharedCopyVm.state.value == null) proposalFromNas = nas
            if (nas) sharedCopyVm.startFromNas(ids) else sharedCopyVm.start(ids)
        }
        val dbVm = viewModel { container.dbBackupViewModel(onDecided = scheduler::runNow) }
        val missingGroupVm = viewModel { container.missingGroupViewModel(startBackup = scheduler::runNow) }
        val missingGroup by missingGroupVm.state.collectAsStateWithLifecycle()
        val diffVm = viewModel {
            val queue = container.nasDeleteQueue
            val actions = container.missingGroupActions
            DifferencesViewModel(
                snapshots = container.differences,
                refreshes = container.diffRefresh,
                startRefresh = container::refreshDiffs,
                intents = queue.intents,
                waits = container.nasDeleteWait,
                enqueueNas = { items -> queue.enqueueNasOnly(items) },
                cancelIntent = { id -> queue.cancel(id) },
                closeReview = { id, decision -> queue.closeReview(id, decision) },
                confirmArm = { id -> queue.confirmStaleArm(id) },
                authoritative = container::checkDifference,
                check = actions::check,
                restore = actions::restore,
                backUpAgain = actions::backUpAgain,
                previewNas = container::previewDifference,
                // The usual phone delete with its settings and questions; a NAS copy it deletes goes through the queue there.
                deletePhone = { row -> phoneVm.deleteTargets(listOf(PhoneTarget(row.key, row.uri))) },
                guardedEnqueue = container::enqueueDifference,
                guardedRestore = container::restoreDifference,
                guardedBackup = container::backupDifference,
                guardedPhone = { proof ->
                    phoneVm.deleteTargets(listOf(PhoneTarget(proof.row.key, proof.row.uri))) { plan ->
                        container.scheduleDifferencePhone(proof, plan)
                    }
                },
                checkIndexed = container::checkIndexedOnPhone,
                phoneChanges = io.github.dewitweb.nasbackup.app.source.MediaStoreChanges.of(contentResolver),
            )
        }
        val settingsVm = viewModel {
            container.settingsViewModel(onSaved = { saved ->
                scheduler.schedulePeriodic(saved)
                nasVm.reload()
                dbVm.checkOffer()
                container.sharedCopiesSettingsSaved()
            })
        }
        val blockScreenCapture by this@MainActivity.blockScreenCapture.collectAsStateWithLifecycle()
        val dbState by dbVm.state.collectAsStateWithLifecycle()
        val languageFailedText = stringResource(R.string.settings_language_replay_failed)
        val scheduleFailedText = stringResource(R.string.settings_schedule_refresh_failed)
        val screenCaptureFailedText = stringResource(R.string.settings_screen_capture_save_failed)
        val tryAgainText = stringResource(R.string.settings_try_again)
        // Restored backup rules (Wi-Fi, charging) also apply to the planned backup; its next run time is kept.
        val refreshSchedule: () -> Unit = {
            scope.launch {
                while (true) {
                    try {
                        withContext(Dispatchers.IO) { scheduler.refreshPeriodic(container.settings.current()) }
                        break
                    } catch (e: Exception) {
                        Log.w(SCHEDULE_TAG, "Cannot update the backup schedule", e)
                        if (snackbar.showSnackbar(scheduleFailedText, tryAgainText) != SnackbarResult.ActionPerformed) break
                    }
                }
            }
        }
        // Also after a stop right after restoring settings.
        LaunchedEffect(Unit) { refreshSchedule() }
        LaunchedEffect(dbState.message) {
            if (dbState.message is DbBackupMessage.ConfigRestored) {
                refreshSchedule()
                container.sharedCopiesSettingsSaved()
            }
        }
        LaunchedEffect(Unit) { container.replayedLanguage.collect { if (it != null) recreateIfLanguageChanged() } }
        LaunchedEffect(Unit) {
            container.languageReplayFailed.collect { failed ->
                if (failed && snackbar.showSnackbar(languageFailedText, tryAgainText) == SnackbarResult.ActionPerformed) {
                    container.replayPendingLanguage()
                }
            }
        }
        // Before the first upload to a NAS, its database backups are offered for restore (the backup waits for this).
        LaunchedEffect(target) { if (target == BackupTargetState.READY) dbVm.checkOffer() }
        val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            hasMediaPermission = hasMediaPermission()
            if (hasMediaPermission) phoneVm.refresh()
        }
        val requestPermission = { permissionLauncher.launch(requestedPermissions()) }
        var mappingFolder by rememberSaveable { mutableStateOf<String?>(null) }
        val folderAddedText = stringResource(R.string.settings_folder_already_added)
        val folderFailedText = stringResource(R.string.settings_folder_access_failed)
        val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val name = mappingFolder
            mappingFolder = null
            if (uri == null) return@rememberLauncherForActivityResult
            val form = settingsVm.state.value.form
            // Checked before access is taken: a refused folder leaves no new grant behind.
            if (form.folders.any { it.treeUri == uri.toString() } || (name != null && name !in form.pendingFolders)) {
                scope.launch { snackbar.showSnackbar(folderAddedText) }
                return@rememberLauncherForActivityResult
            }
            scope.launch {
                val folder = try {
                    takeFolder(settingsVm, uri)
                } catch (e: Exception) {
                    Log.w(FOLDER_TAG, "Cannot keep access to the folder", e)
                    snackbar.showSnackbar(folderFailedText)
                    return@launch
                }
                if (name != null) settingsVm.mapFolder(name, folder) else settingsVm.addFolder(folder)
            }
        }
        var shownTrashRequest by rememberSaveable { mutableStateOf<String?>(null) }
        val trashLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            shownTrashRequest?.let { id ->
                val ok = result.resultCode == RESULT_OK
                // A result the live request does not take (the process died while Android asked) may still prove the
                // queued NAS deletes that wait for it, by the actual trash state only.
                if (!container.phoneTrash.onResult(id, ok)) container.trashResult(id, ok)
            }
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
        LaunchedEffect(Unit) {
            showBatchNotices(container.deletions.batchNotices, snackbar, resources) { container.deletions.undo(it) }
        }
        // Files removed by another app: watched on the phone while the app is shown, on the NAS when its tab opens.
        LaunchedEffect(hasMediaPermission, target) {
            if (!hasMediaPermission || target == null || target == BackupTargetState.NONE) return@LaunchedEffect
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { container.watchMissing() }
        }
        LaunchedEffect(shownTab) { if (shownTab == Tab.NAS) container.checkMissing(nas = true) }
        val gone by container.goneFiles.collectAsStateWithLifecycle(initialValue = emptyList())
        val nasSettings by container.settings.settings.collectAsStateWithLifecycle<NasSettings?>(initialValue = null)
        val canShare = nasSettings?.canShare() == true
        val updates = container.updates
        val updateStored by updates.stored.collectAsStateWithLifecycle(initialValue = null)
        val updatePhase by updates.phase.collectAsStateWithLifecycle()
        // The daily check runs only after the risk warning is accepted (this screen) and while the user keeps it on.
        val autoCheck = updateStored?.autoCheck
        LaunchedEffect(autoCheck) {
            if (autoCheck != null) UpdateCheckWorker.schedule(WorkManager.getInstance(applicationContext), autoCheck)
        }
        // Android's install confirmation is started once, by the visible screen; a recreated screen does not start it again.
        LaunchedEffect(Unit) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                updates.userAction.collect { offered ->
                    if (offered == null) return@collect
                    // Null when the install ended meanwhile: a stale confirmation is never shown.
                    val intent = updates.takeUserAction() ?: return@collect
                    try {
                        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: ActivityNotFoundException) {
                        Log.w(UPDATE_TAG, "Cannot show the install confirmation", e)
                        updates.userActionFailed()
                    }
                }
            }
        }
        val openInstallPermission = {
            // Holds back backup, restore and delete first: on Android 11 granting this stops the app.
            if (updates.beforePermissionScreen()) {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri()))
                } catch (e: ActivityNotFoundException) {
                    Log.w(UPDATE_TAG, "Cannot open the install permission screen", e)
                    updates.onResumed()
                }
            }
        }
        var showAllMissing by rememberSaveable { mutableStateOf(false) }
        var showDifferences by rememberSaveable { mutableStateOf(false) }

        Scaffold(
            bottomBar = {
                val t = target
                if (t != null && shownTab != null) MainNavigationBar(shownTab, t, onSelect = { selectTab(it) })
            },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { padding ->
            val localOnly = target == BackupTargetState.NONE
            Column(Modifier.padding(padding)) {
                if (target == BackupTargetState.INCOMPLETE && shownTab != Tab.SETTINGS) CheckSettingsBanner(onOpenSettings = { selectTab(Tab.SETTINGS) })
                // Before the settings, so that Back on one of their pages goes to their menu first.
                ProposalWaits(proposalWaits, onReturn = returnToProposal)
                val modifier = Modifier.weight(1f)
                when (shownTab) {
                    null -> {}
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
                        onRefresh = phoneVm::refresh,
                        modifier = modifier,
                        showStatus = !localOnly,
                        onDeleteSelected = phoneVm::deleteSelected,
                        onCopySelectedToShared = if (canShare) ({ startSharedCopies(phoneVm.state.value.selectedItems.map { it.key }, false) }) else null,
                        backEnabled = sharedCopyState == null,
                    )
                    Tab.NAS -> NasGalleryScreen(
                        state = nasVm.state.collectAsStateWithLifecycle().value,
                        onOpenFolder = nasVm::open,
                        onUp = nasVm::up,
                        onRetry = nasVm::retry,
                        onOpenSettings = { selectTab(Tab.SETTINGS) },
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
                        onCopySelectedToShared = if (canShare) ({ startSharedCopies(nasVm.state.value.selectedMedia.map { it.path }, true) }) else null,
                        onRestore = { nasVm.restore(it.path) },
                        onRestoreSelected = nasVm::restoreSelected,
                        onRestoreFolder = nasVm::restoreFolder,
                        onConfirmRestore = nasVm::confirmRestore,
                        onDismissRestore = nasVm::dismissRestore,
                        restore = restoreVm.state.collectAsStateWithLifecycle().value,
                        onDismissRestoreFinished = restoreVm::dismissFinished,
                        index = nasIndexVm.progress.collectAsStateWithLifecycle().value,
                        onIndex = { nasIndexVm.start(it) },
                        onCancelIndex = { nasIndexVm.cancel() },
                        onResumeIndex = { nasIndexVm.resume() },
                        onDiscardIndex = { id, generation -> nasIndexVm.discard(id, generation) },
                        backEnabled = sharedCopyState == null,
                    )
                    Tab.STATUS -> StatusScreen(
                        state = statusVm.state.collectAsStateWithLifecycle().value,
                        hasMediaPermission = hasMediaPermission,
                        onRequestPermission = requestPermission,
                        onOpenSettings = { selectTab(Tab.SETTINGS) },
                        onBackupNow = statusVm::backupNow,
                        onRetryFailed = statusVm::retryFailedFiles,
                        onVerifyNas = statusVm::verifyNas,
                        modifier = modifier,
                        onShowMissing = { showAllMissing = true },
                        onShowDifferences = { showDifferences = true },
                        target = target ?: BackupTargetState.NONE,
                        onRetrySharedCopies = statusVm::retrySharedCopies,
                        onDismissSharedCopies = statusVm::dismissSharedCopies,
                    )
                    Tab.SETTINGS -> SettingsScreen(
                        state = settingsVm.state.collectAsStateWithLifecycle().value,
                        onEdit = settingsVm::edit,
                        onAddFolder = { mappingFolder = null; folderPicker.launch(null) },
                        onRemoveFolder = settingsVm::removeFolder,
                        onSave = settingsVm::save,
                        onTest = settingsVm::test,
                        onConfirmHostKey = settingsVm::confirmHostKey,
                        onDismissTestResult = settingsVm::dismissTestResult,
                        modifier = modifier,
                        localOnly = localOnly,
                        language = (application as NasBackupApp).appLanguage,
                        onLanguageChange = ::changeLanguage,
                        appDataDatabase = {
                            DbDatabaseStatus(dbState, onRestore = dbVm::chooseBackup, onCompareAnyStorage = dbVm::compareAnyStorage)
                        },
                        appDataSettings = { DbConfigStatus(dbState, onRestoreConfig = dbVm::chooseConfig) },
                        appDataBackupNow = { DbBackupNow(dbState, onBackupNow = dbVm::backupNow) },
                        onMapFolder = { name -> mappingFolder = name; folderPicker.launch(null) },
                        onDropPendingFolder = settingsVm::dropPendingFolder,
                        onReload = settingsVm::reload,
                        blockScreenCapture = blockScreenCapture,
                        onBlockScreenCaptureChange = { block ->
                            scope.launch {
                                try {
                                    container.settings.setBlockScreenCapture(block)
                                } catch (e: IOException) {
                                    Log.w(FOLDER_TAG, "Cannot save the screen capture choice", e)
                                    snackbar.showSnackbar(screenCaptureFailedText)
                                }
                            }
                        },
                        updates = {
                            updateStored?.let { stored ->
                                UpdateSettings(
                                    stored = stored,
                                    installedName = installedVersionName(),
                                    installedCode = updates.installedCode,
                                    phase = updatePhase,
                                    debugBuild = updates.debugBuild,
                                    onAutoCheck = { enabled -> scope.launch { updates.setAutoCheck(enabled) } },
                                    onCheckNow = updates::checkNow,
                                    onInstall = updates::startInstall,
                                    onCancel = updates::cancel,
                                )
                            }
                        },
                        updatesSummary = stringResource(R.string.update_installed_version, installedVersionName()),
                    )
                }
            }
        }
        PhoneDeleteDialogs(
            step = phoneVm.deleteStep.collectAsStateWithLifecycle().value,
            snackbar = snackbar,
            onChoose = phoneVm::chooseDelete,
            onConfirmOriginals = phoneVm::confirmOriginals,
            onContinueWithoutManageMedia = phoneVm::deleteWithoutManageMedia,
            onOpenManageMediaSettings = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) startActivity(container.phoneTrash.manageMediaSettings())
            },
            onDismiss = phoneVm::dismissDeleteStep,
        )
        viewer?.let { request ->
            ViewerHost(
                request, phoneVm, nasVm, container.nasImages,
                openNasVideo = container::nasVideoConnection,
                deletions = container.deletions,
                deleter = container.deleteExecutor,
                phoneTrash = container.phoneTrash,
                findRecycleBin = { container.recycleBins.find(it) },
                manageMediaDeclined = manageMediaDeclined,
                onSetManageMediaDeclined = { container.settings.setManageMediaDeclined(it) },
                snackbar = snackbar,
                share = share,
                onClose = { viewer = null },
                onCopyToShared = if (canShare) ({ id -> startSharedCopies(listOf(id), request.lockScope == LockScope.NAS) }) else null,
                sharedCopyOf = if (request.lockScope == LockScope.NAS) container.sharedCopies::statusOfBackup else container.sharedCopies::statusOf,
                onRetrySharedCopy = { container.sharedCopies.retry(it) },
            )
        }
        sharedCopyState?.takeUnless { proposalWaits }?.let { state ->
            ShareProposalScreen(
                state = state,
                onEdit = sharedCopyVm::edit,
                onDialog = sharedCopyVm::show,
                onConfirm = sharedCopyVm::confirm,
                onRetry = sharedCopyVm::retry,
                onRestart = sharedCopyVm::restart,
                onBackup = sharedCopyVm::backUp,
                onClose = {
                    // Else the selection stays, to try again.
                    if (state is ShareScreenState.Done && state.result.queued > 0) {
                        if (proposalFromNas) nasVm.clearSelection() else phoneVm.clearSelection()
                    }
                    sharedCopyVm.close()
                },
                onAcknowledge = sharedCopyVm::acknowledge,
                onOpenSettings = {
                    viewer = null
                    proposalAside = true
                    selectTab(Tab.SETTINGS)
                },
            )
        }
        ShareProgressDialog(share)
        updateStored?.let { stored ->
            UpdateDialog(
                stored = stored,
                installedCode = updates.installedCode,
                phase = updatePhase,
                debugBuild = updates.debugBuild,
                onInstall = updates::startInstall,
                onLater = updates::dismiss,
                onOpenPermission = openInstallPermission,
                onCancel = updates::cancel,
                onAcknowledge = updates::acknowledge,
            )
        }
        DbBackupDialogs(
            dbState,
            onRestore = dbVm::restore,
            onDecline = dbVm::decline,
            onRetryOffer = dbVm::checkOffer,
            onCloseOffer = dbVm::closeOffer,
            onOpenSettings = { selectTab(Tab.SETTINGS) },
            onResolveUnmatched = dbVm::resolveUnmatched,
            onDismissMessage = {
                val message = dbState.message
                dbVm.dismissMessage()
                // Restored settings with another language: show the screen in it now.
                if (message is DbBackupMessage.ConfigRestored) recreateIfLanguageChanged()
            },
            onReviewConfig = dbVm::reviewConfig,
            onRestoreConfig = dbVm::restoreConfig,
            onCloseConfig = dbVm::closeConfig,
            onCancelRestoreWait = dbVm::cancelRestoreWait,
        )
        if (showDifferences) {
            // Followed only while shown; the comparison is not built in the background for it.
            LaunchedEffect(Unit) { diffVm.watch() }
            val diffState by diffVm.state.collectAsStateWithLifecycle()
            val diffGroup by diffVm.group.collectAsStateWithLifecycle()
            DifferencesScreen(
                state = diffState,
                onFilter = diffVm::filter,
                onRefresh = diffVm::refresh,
                onOpen = diffVm::open,
                onCancel = diffVm::cancel,
                onAcknowledge = diffVm::acknowledge,
                onCheckArm = diffVm::checkArm,
                onDismissNote = diffVm::dismissNote,
                onClose = {
                    diffVm.cancelIndexed()
                    diffVm.close()
                    showDifferences = false
                },
                snackbar = snackbar,
                onCheckIndexed = diffVm::checkIndexed,
                onCancelIndexed = diffVm::cancelIndexed,
            )
            diffGroup?.let { g ->
                DifferenceGroupViewer(
                    state = g,
                    intents = diffState.intents,
                    onSelect = diffVm::select,
                    onAct = diffVm::act,
                    onShowSource = diffVm::showSource,
                    onConfirmQueue = diffVm::confirmQueue,
                    onDismissConfirm = diffVm::dismissConfirm,
                    onClose = diffVm::close,
                    snackbar = snackbar,
                    lookupTakenAt = { item -> (item.image as? NasImage)?.takeIf { item.kind == MediaKind.IMAGE }?.let { container.nasImages.takenAt(it) } },
                    videoPlayer = { source, modifier -> ExoVideoPlayer(source, container::nasVideoConnection, modifier) },
                )
            }
        }
        // Built from the database, so files found missing in the background are shown too, once, as one warning.
        val missing = nasSettings?.let { MissingGroups.of(if (showAllMissing) gone else gone.filter { it.lastError == null }, it) }
        val group = missingGroup
        if (group != null) {
            // One group of the warning; closing it, or the last item resolved, shows the warning again with fresh rows.
            MissingGroupViewer(
                state = group,
                onSelect = missingGroupVm::select,
                onAct = missingGroupVm::act,
                onConfirmDelete = missingGroupVm::confirmDelete,
                onDismissConfirm = missingGroupVm::dismissConfirm,
                onClose = missingGroupVm::close,
                snackbar = snackbar,
                lookupTakenAt = { item -> (item.image as? NasImage)?.takeIf { item.kind == MediaKind.IMAGE }?.let { container.nasImages.takenAt(it) } },
                videoPlayer = { source, modifier -> ExoVideoPlayer(source, container::nasVideoConnection, modifier) },
            )
        } else if (missing != null && !missing.isEmpty) {
            val acknowledge = { rows: List<BackupFileEntity> -> scope.launch { container.acknowledgeMissing(rows.map { it.key }) } }
            MissingFilesDialog(
                groups = missing,
                onRestore = { rows ->
                    scope.launch {
                        try {
                            container.restoreMissing(rows)
                            container.acknowledgeMissing(rows.map { it.key })
                        } catch (e: Exception) {
                            Log.w(MISSING_TAG, "Cannot queue the restore: ${e.javaClass.simpleName}")
                        }
                    }
                },
                onBackUpAgain = { rows ->
                    scope.launch {
                        if (container.backUpMissingAgain(rows.map { it.key }) > 0) scheduler.runNow(container.settings.current())
                    }
                },
                onView = { kind ->
                    missingGroupVm.open(kind, if (kind == MissingPhotoGroupKind.PHONE_GONE) missing.restorable else missing.nas)
                },
                onOk = {
                    acknowledge(missing.restorable + missing.phoneOnly + missing.phoneOutside + missing.nas + missing.both)
                    showAllMissing = false
                },
                onDismiss = { if (showAllMissing) showAllMissing = false },
            )
        }
    }

    @Composable
    private fun MainNavigationBar(selected: Tab, target: BackupTargetState, onSelect: (Tab) -> Unit) {
        NavigationBar {
            visibleTabs(target).forEach { tab ->
                NavigationBarItem(
                    selected = tab == selected,
                    onClick = { onSelect(tab) },
                    icon = { Icon(if (tab == Tab.STATUS && target == BackupTargetState.NONE) Icons.Default.Info else tab.icon, null) },
                    label = { Text(stringResource(tab.label)) },
                    modifier = Modifier.testTag("tab:${tab.name}"),
                )
            }
        }
    }

    @Composable
    private fun CheckSettingsBanner(onOpenSettings: () -> Unit) {
        Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("checkNasSettings")) {
            Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.check_nas_settings), Modifier.weight(1f))
                TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.status_go_to_settings)) }
            }
        }
    }

    internal enum class Tab(val icon: ImageVector, val label: Int) {
        PHONE(Icons.Default.PhotoLibrary, R.string.tab_phone),
        NAS(Icons.Default.Storage, R.string.tab_nas),
        STATUS(Icons.Default.CloudUpload, R.string.tab_status),
        SETTINGS(Icons.Default.Settings, R.string.tab_settings),
    }

    /**
     * Keeps read access to the chosen folder across reboots and derives its name for the NAS. The settings form
     * reserves the folder first, so no cleanup gives the access back before the form is saved, reloaded or closed.
     */
    private suspend fun takeFolder(settingsVm: SettingsViewModel, uri: Uri): BackupFolder {
        settingsVm.takeFolder(uri.toString()) { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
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

    private fun installedVersionName(): String = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()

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
        private const val MISSING_TAG = "NasBackupMissing"
        private const val CONSENT_TAG = "NasBackupConsent"
        private const val UPDATE_TAG = "NasBackupUpdate"
        private const val FOLDER_TAG = "NasBackupSettings"
        private const val SCHEDULE_TAG = "NasBackupSchedule"

        /** Without a NAS the NAS tab is hidden. */
        internal fun visibleTabs(target: BackupTargetState): List<Tab> =
            if (target == BackupTargetState.NONE) Tab.entries - Tab.NAS else Tab.entries

        /** The tab saved by [name]; the old restore tab is now part of the NAS tab, an unknown name is none. */
        internal fun savedTab(name: String?): Tab? = when (name) {
            null -> null
            "RESTORE" -> Tab.NAS
            else -> Tab.entries.firstOrNull { it.name == name }
        }

        /** The tab to show: the start tab when none was chosen yet, the phone tab when [current] is no longer shown. */
        internal fun tabFor(current: Tab?, target: BackupTargetState): Tab = when {
            current == null -> if (target == BackupTargetState.NONE) Tab.PHONE else Tab.STATUS
            current !in visibleTabs(target) -> Tab.PHONE
            else -> current
        }

        /** NAS folder name for a SAF tree document id such as `primary:Download/WhatsApp` → `WhatsApp`. */
        fun folderName(treeDocumentId: String): String =
            treeDocumentId.substringAfterLast(':').trimEnd('/').substringAfterLast('/').ifBlank { "Telefoon" }
    }
}
