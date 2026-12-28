// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.os.Build
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import io.github.dewitweb.nasbackup.app.delete.DeleteDecision
import io.github.dewitweb.nasbackup.app.delete.DeleteExecutor
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.DeleteTarget
import io.github.dewitweb.nasbackup.app.delete.DeletionController
import io.github.dewitweb.nasbackup.app.delete.ManageMediaDialog
import io.github.dewitweb.nasbackup.app.delete.ManageMediaPrompt
import io.github.dewitweb.nasbackup.app.delete.NotOnNasDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneCopiesDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.delete.PhoneTrash
import io.github.dewitweb.nasbackup.app.share.ShareController
import io.github.dewitweb.nasbackup.core.media.MediaKind
import kotlinx.coroutines.launch

/** What the deletion dialogs in the viewer are waiting for. */
private sealed interface DeleteDialog {
    data object NotOnNas : DeleteDialog
    data class PhoneCopies(val path: String, val canDeleteFromPhone: Boolean) : DeleteDialog
    data class AskPhone(val target: PhoneTarget, val question: DeleteDecision.NeedsChoice) : DeleteDialog
    data class ManageMedia(val plan: DeletePlan) : DeleteDialog
    data class Original(val plan: DeletePlan) : DeleteDialog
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
    manageMediaDeclined: Boolean,
    onSetManageMediaDeclined: suspend (Boolean) -> Unit,
    snackbar: SnackbarHostState,
    share: ShareController,
    onClose: () -> Unit,
) {
    val phoneState by phone.state.collectAsStateWithLifecycle()
    val nasState by nas.state.collectAsStateWithLifecycle()
    val hidden by deletions.hidden.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lockedText = stringResource(R.string.gallery_locked)
    val copiesGoneText = stringResource(R.string.delete_phone_copies_gone)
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

    fun schedule(plan: DeletePlan) {
        scope.launch {
            val path = plan.nasPath
            if (path != null && deleter.isOriginal(path)) dialog = DeleteDialog.Original(plan)
            else scheduleConfirmed(plan)
        }
    }

    fun decide(target: DeleteTarget) = scope.launch {
        when (val decision = deleter.decide(target)) {
            DeleteDecision.Locked -> snackbar.showSnackbar(lockedText)
            DeleteDecision.PhoneCopiesGone -> snackbar.showSnackbar(copiesGoneText)
            DeleteDecision.NotOnNas -> dialog = DeleteDialog.NotOnNas
            is DeleteDecision.AskPhoneCopies -> dialog = DeleteDialog.PhoneCopies((target as DeleteTarget.Nas).path, decision.canDeleteFromPhone)
            is DeleteDecision.NeedsChoice -> dialog = DeleteDialog.AskPhone((target as DeleteTarget.Phone).target, decision)
            is DeleteDecision.Delete -> schedule(decision.plan)
        }
    }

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
    )

    when (val d = dialog) {
        null -> {}
        DeleteDialog.NotOnNas -> NotOnNasDialog(onDismiss = { dialog = null })
        is DeleteDialog.PhoneCopies -> PhoneCopiesDialog(
            canDeleteFromPhone = d.canDeleteFromPhone,
            onChoose = { choice ->
                dialog = null
                decide(DeleteTarget.Nas(d.path, choice))
            },
            onDismiss = { dialog = null },
        )
        is DeleteDialog.AskPhone -> PhoneChoiceDialog(
            question = d.question,
            onChoose = { choice ->
                dialog = null
                decide(DeleteTarget.Phone(d.target, choice, shownOnNas = !d.question.notOnNas))
            },
            onDismiss = { dialog = null },
        )
        is DeleteDialog.ManageMedia -> ManageMediaDialog(
            onOpenSettings = {
                dialog = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) context.startActivity(phoneTrash.manageMediaSettings())
            },
            onContinue = {
                dialog = null
                scope.launch { onSetManageMediaDeclined(true) }
                deletions.schedule(d.plan)
            },
            onDismiss = { dialog = null },
        )
        is DeleteDialog.Original -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.nas_original_delete_title)) },
            text = { Text(stringResource(R.string.nas_original_delete_message)) },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    scope.launch {
                        val approved = deleter.approveOriginal(d.plan)
                        if (approved == null) snackbar.showSnackbar(context.getString(R.string.nas_original_changed))
                        else scheduleConfirmed(approved)
                    }
                }) { Text(stringResource(R.string.nas_original_delete_confirm)) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
