// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.os.Build
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.delete.ConfirmNasDialog
import io.github.dewitweb.nasbackup.app.delete.DeleteDecision
import io.github.dewitweb.nasbackup.app.delete.DeleteExecutor
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.DeleteTarget
import io.github.dewitweb.nasbackup.app.delete.DeletionController
import io.github.dewitweb.nasbackup.app.delete.ManageMediaDialog
import io.github.dewitweb.nasbackup.app.delete.ManageMediaPrompt
import io.github.dewitweb.nasbackup.app.delete.NotOnNasDialog
import io.github.dewitweb.nasbackup.app.delete.OriginalDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneCopiesDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.delete.PhoneTrash
import io.github.dewitweb.nasbackup.app.share.ShareController
import io.github.dewitweb.nasbackup.app.sharedcopy.SharePhotoStatus
import io.github.dewitweb.nasbackup.app.sharedcopy.SharedCopyLine
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.RecycleBin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/** What the deletion dialogs in the viewer are waiting for. */
private sealed interface DeleteDialog {
    data object NotOnNas : DeleteDialog
    data class PhoneCopies(val path: String, val canDeleteFromPhone: Boolean) : DeleteDialog
    data class AskPhone(val target: PhoneTarget, val question: DeleteDecision.NeedsChoice) : DeleteDialog
    data class ManageMedia(val plan: DeletePlan) : DeleteDialog
    data class ConfirmNas(val target: DeleteTarget.Nas) : DeleteDialog

    /** The protected original at [path] that [target] would delete. */
    data class Original(val target: DeleteTarget, val path: String) : DeleteDialog
}

/** What [find] says about the recycle bin for [path]; [RecycleBin.UNKNOWN] until it answered. Each [dialog] asks once. */
@Composable
private fun recycleBinFor(dialog: DeleteDialog, path: String, find: suspend (String) -> RecycleBin): RecycleBin {
    var bin by remember(dialog) { mutableStateOf(RecycleBin.UNKNOWN) }
    LaunchedEffect(dialog) { bin = find(path) }
    return bin
}

/** Full-screen viewer for a phone or NAS item, wired to the locks and deletions of the tab it was opened from. */
@Composable
fun ViewerHost(
    request: ViewerRequest,
    phone: PhoneGalleryViewModel,
    nas: NasGalleryViewModel,
    nasImages: NasImageStore,
    openNasVideo: () -> NasVideoConnection,
    deletions: DeletionController,
    deleter: DeleteExecutor,
    phoneTrash: PhoneTrash,
    findRecycleBin: suspend (path: String) -> RecycleBin,
    manageMediaDeclined: Boolean,
    onSetManageMediaDeclined: suspend (Boolean) -> Unit,
    snackbar: SnackbarHostState,
    share: ShareController,
    onClose: () -> Unit,
    /** Copies the phone file with this key to the shared folder; not offered when null. */
    onCopyToShared: ((key: String) -> Unit)? = null,
    sharedCopyOf: (key: String) -> Flow<SharePhotoStatus?> = { flowOf(null) },
    onRetrySharedCopy: suspend (sha256: String) -> Unit = {},
) {
    val phoneState by phone.state.collectAsStateWithLifecycle()
    val nasState by nas.state.collectAsStateWithLifecycle()
    val hidden by deletions.hidden.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lockedText = stringResource(R.string.gallery_locked)
    val copiesGoneText = stringResource(R.string.delete_phone_copies_gone)
    val originalChangedText = stringResource(R.string.nas_original_changed)
    var dialog by remember { mutableStateOf<DeleteDialog?>(null) }
    val locked = when (request.lockScope) {
        LockScope.PHONE -> phoneState.lockedKeys
        LockScope.NAS -> nasState.locked
    }

    fun scheduleConfirmed(plan: DeletePlan) {
        val granted = phoneTrash.manageMediaGranted()
        val declined = ManageMediaPrompt.declinedAfter(manageMediaDeclined, granted)
        if (declined != manageMediaDeclined) scope.launch { onSetManageMediaDeclined(declined) }
        if (plan.phone.isNotEmpty() && ManageMediaPrompt.shouldAsk(declined, granted)) {
            dialog = DeleteDialog.ManageMedia(plan)
        } else {
            deletions.schedule(plan)
        }
    }

    /** [confirmedOriginal]: the NAS path of the protected original that the user just confirmed in its own dialog. */
    fun decide(target: DeleteTarget, confirmedOriginal: String? = null) = scope.launch {
        when (val decision = deleter.decide(target)) {
            DeleteDecision.Locked -> snackbar.showSnackbar(lockedText)
            DeleteDecision.PhoneCopiesGone -> snackbar.showSnackbar(copiesGoneText)
            DeleteDecision.NotOnNas -> dialog = DeleteDialog.NotOnNas
            is DeleteDecision.AskPhoneCopies -> dialog = DeleteDialog.PhoneCopies((target as DeleteTarget.Nas).path, decision.canDeleteFromPhone)
            is DeleteDecision.NeedsChoice -> dialog = DeleteDialog.AskPhone((target as DeleteTarget.Phone).target, decision)
            is DeleteDecision.ConfirmNas -> {
                // One dialog: a protected original is confirmed in its own dialog only.
                val confirmed = DeleteTarget.Nas(decision.path, confirmed = true)
                dialog = if (deleter.isOriginal(decision.path)) DeleteDialog.Original(confirmed, decision.path) else DeleteDialog.ConfirmNas(confirmed)
            }
            is DeleteDecision.Delete -> {
                val path = decision.plan.nasPath
                if (path != null && path == confirmedOriginal) {
                    val approved = deleter.approveOriginal(decision.plan)
                    if (approved == null) snackbar.showSnackbar(originalChangedText) else scheduleConfirmed(approved)
                } else if (path != null && deleter.isOriginal(path)) {
                    dialog = DeleteDialog.Original(target, path)
                } else {
                    scheduleConfirmed(decision.plan)
                }
            }
        }
    }

    /** Closes [shown] and runs [action]; a second tap on its button does nothing. */
    fun answer(shown: DeleteDialog, action: () -> Unit) {
        if (dialog !== shown) return
        dialog = null
        action()
    }

    /** Closes [shown] and decides again on fresh facts. */
    fun confirm(shown: DeleteDialog, target: DeleteTarget, original: String? = null) = answer(shown) { decide(target, original) }

    MediaViewer(
        request,
        onClose = onClose,
        lookupTakenAt = { item -> (item.image as? NasImage)?.takeIf { item.kind == MediaKind.IMAGE }?.let { nasImages.takenAt(it) } },
        locked = locked,
        onToggleLock = { item ->
            when (request.lockScope) {
                LockScope.PHONE -> phone.toggleLock(item.id)
                LockScope.NAS -> nas.toggleLock(item.id)
            }
        },
        hidden = hidden,
        onDelete = { item ->
            decide(
                when (request.lockScope) {
                    LockScope.PHONE -> DeleteTarget.Phone(PhoneTarget(item.id, item.image.toString()))
                    LockScope.NAS -> DeleteTarget.Nas(item.id)
                },
            )
        },
        onLock = { item ->
            if (item.id !in locked) {
                when (request.lockScope) {
                    LockScope.PHONE -> phone.toggleLock(item.id)
                    LockScope.NAS -> nas.toggleLock(item.id)
                }
            }
        },
        snackbar = snackbar,
        videoPlayer = { source, modifier -> ExoVideoPlayer(source, openNasVideo, modifier) },
        onShare = { item ->
            when (request.lockScope) {
                LockScope.PHONE -> share.sharePhone(phoneState.items.filter { it.key == item.id })
                LockScope.NAS -> share.shareNas(nasState.media.filter { it.path == item.id })
            }
        },
        presenceOf = if (request.lockScope == LockScope.NAS && nas.canSearchPhone) {
            { item -> nasState.presenceInfo(item.id) }
        } else {
            null
        },
        nasPresenceOf = if (request.showNasPresence) {
            { item -> phoneState.nasPresenceOf(item.id) }
        } else {
            null
        },
        search = nasState.search.takeIf { request.lockScope == LockScope.NAS },
        onSearchOnPhone = { item -> if (request.lockScope == LockScope.NAS) nas.searchOnPhone(item.id) },
        onCancelSearch = { if (request.lockScope == LockScope.NAS) nas.cancelSearch() },
        onCopyToShared = onCopyToShared?.takeIf { request.lockScope == LockScope.PHONE }?.let { copy -> { item -> copy(item.id) } },
        sharedCopy = { item ->
            if (request.lockScope == LockScope.PHONE) {
                val shown by remember(item.id) { sharedCopyOf(item.id) }.collectAsStateWithLifecycle(initialValue = null)
                shown?.let { SharedCopyLine(item.id, it.status, onRetry = { scope.launch { onRetrySharedCopy(it.sha256) } }) }
            }
        },
    )

    when (val d = dialog) {
        null -> {}
        DeleteDialog.NotOnNas -> NotOnNasDialog(onDismiss = { dialog = null })
        is DeleteDialog.PhoneCopies -> PhoneCopiesDialog(
            d.path,
            canDeleteFromPhone = d.canDeleteFromPhone,
            bin = recycleBinFor(d, d.path, findRecycleBin),
            onChoose = { choice -> confirm(d, DeleteTarget.Nas(d.path, choice)) },
            onDismiss = { dialog = null },
        )
        is DeleteDialog.AskPhone -> PhoneChoiceDialog(
            question = d.question,
            onChoose = { choice -> confirm(d, DeleteTarget.Phone(d.target, choice, shownOnNas = !d.question.notOnNas)) },
            onDismiss = { dialog = null },
        )
        is DeleteDialog.ManageMedia -> ManageMediaDialog(
            onOpenSettings = {
                answer(d) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) context.startActivity(phoneTrash.manageMediaSettings())
                }
            },
            onContinue = {
                answer(d) {
                    scope.launch { onSetManageMediaDeclined(true) }
                    deletions.schedule(d.plan)
                }
            },
            onDismiss = { dialog = null },
        )
        is DeleteDialog.ConfirmNas -> ConfirmNasDialog(
            d.target.path,
            bin = recycleBinFor(d, d.target.path, findRecycleBin),
            onConfirm = { confirm(d, d.target) },
            onDismiss = { dialog = null },
        )
        is DeleteDialog.Original -> OriginalDialog(
            d.path,
            bin = recycleBinFor(d, d.path, findRecycleBin),
            onConfirm = { confirm(d, d.target, original = d.path) },
            onDismiss = { dialog = null },
        )
    }
}
