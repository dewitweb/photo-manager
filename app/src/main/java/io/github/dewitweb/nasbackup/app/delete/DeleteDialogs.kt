package io.github.dewitweb.nasbackup.app.delete

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/** Shows each deletion notice; a newer notice replaces the one shown. Scheduled deletions offer undo. */
suspend fun showDeletionNotices(notices: Flow<DeletionNotice>, snackbar: SnackbarHostState, resources: Resources, undo: (Long) -> Unit) {
    notices.collectLatest { notice ->
        snackbar.currentSnackbarData?.dismiss()
        when (notice) {
            is DeletionNotice.Scheduled -> {
                val result = snackbar.showSnackbar(
                    resources.getString(scheduledMessage(notice.plan)),
                    actionLabel = resources.getString(R.string.delete_undo),
                    duration = SnackbarDuration.Short,
                )
                if (result == SnackbarResult.ActionPerformed) undo(notice.ticket)
            }
            is DeletionNotice.Finished -> snackbar.showSnackbar(resources.getString(finishedMessage(notice.result)), duration = SnackbarDuration.Long)
        }
    }
}

fun scheduledMessage(plan: DeletePlan): Int = when {
    plan.nasKept == NasKeepReason.NOT_BACKED_UP -> R.string.delete_kept_not_backed_up
    plan.nasKept == NasKeepReason.LOCKED -> R.string.delete_kept_locked
    plan.nasKept == NasKeepReason.SHARED -> R.string.delete_kept_shared
    plan.phone.isNotEmpty() && plan.nasPath != null -> R.string.delete_scheduled_phone_and_nas
    plan.phone.isNotEmpty() -> R.string.delete_scheduled_phone
    else -> R.string.delete_scheduled_nas
}

fun finishedMessage(result: DeleteResult): Int = when (val outcome = result.outcome) {
    is DeleteOutcome.Done -> outcome.nasKept?.let { scheduledMessage(result.plan.copy(nasKept = it)) } ?: scheduledMessage(result.plan)
    DeleteOutcome.Locked -> R.string.gallery_locked
    DeleteOutcome.Cancelled -> R.string.delete_cancelled
    is DeleteOutcome.Failed -> when {
        outcome.phoneTrashed -> R.string.delete_failed_after_phone
        result.plan.nasPath != null -> R.string.delete_failed_nas
        else -> R.string.delete_failed
    }
}

@Composable
fun NotOnNasDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_not_on_nas_title)) },
        text = { Text(stringResource(R.string.delete_not_on_nas)) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.delete_ok)) } },
    )
}

/** NAS-tab delete of a file that is still on the phone: what happens to the phone copy. */
@Composable
fun PhoneCopiesDialog(canDeleteFromPhone: Boolean, onChoose: (PhoneCopyChoice) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_phone_copies_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.delete_phone_copies))
                ChoiceButton(R.string.delete_phone_copies_delete, "choiceDeleteFromPhone", enabled = canDeleteFromPhone) {
                    onChoose(PhoneCopyChoice.DELETE_FROM_PHONE)
                }
                ChoiceButton(R.string.delete_phone_copies_exclude, "choiceExclude") { onChoose(PhoneCopyChoice.KEEP_EXCLUDED) }
                ChoiceButton(R.string.delete_phone_copies_back_up, "choiceBackUpAgain") { onChoose(PhoneCopyChoice.KEEP_BACK_UP_AGAIN) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun ChoiceButton(label: Int, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().testTag(tag)) { Text(stringResource(label)) }
}

/** Asked before the first phone delete while the app lacks "Media beheren" access. */
@Composable
fun ManageMediaDialog(onOpenSettings: () -> Unit, onContinue: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.manage_media_title)) },
        text = { Text(stringResource(R.string.manage_media)) },
        confirmButton = { TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.manage_media_open_settings)) } },
        dismissButton = { TextButton(onClick = onContinue) { Text(stringResource(R.string.manage_media_continue)) } },
    )
}
