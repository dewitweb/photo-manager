// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import io.github.dewitweb.nasbackup.app.update.UpdatePendingException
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
    plan.nasKept == NasKeepReason.NOT_CONFIGURED -> R.string.delete_kept_not_configured
    plan.phone.isNotEmpty() && plan.nasPath != null -> R.string.delete_scheduled_phone_and_nas
    plan.phone.isNotEmpty() -> R.string.delete_scheduled_phone
    else -> R.string.delete_scheduled_nas
}

fun finishedMessage(result: DeleteResult): Int = when (val outcome = result.outcome) {
    is DeleteOutcome.Done -> outcome.nasKept?.let { scheduledMessage(result.plan.copy(nasKept = it)) } ?: scheduledMessage(result.plan)
    DeleteOutcome.Locked -> R.string.gallery_locked
    DeleteOutcome.Cancelled -> R.string.delete_cancelled
    is DeleteOutcome.Failed -> when {
        // Refused before anything was changed, because an app update is being installed.
        outcome.cause is UpdatePendingException -> R.string.update_pending_blocked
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

/** One option of a [ChoiceDialog]; [hint] is shown below the option. */
data class DialogChoice(val label: String, val tag: String, val enabled: Boolean = true, val hint: String? = null, val onClick: () -> Unit)

/** A question with a list of options and a cancel button; dismissing the dialog also cancels. */
@Composable
fun ChoiceDialog(title: String, message: String, choices: List<DialogChoice>, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(message)
                choices.forEach { choice ->
                    TextButton(onClick = choice.onClick, enabled = choice.enabled, modifier = Modifier.fillMaxWidth().testTag(choice.tag)) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(choice.label)
                            choice.hint?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("choiceCancel")) { Text(stringResource(R.string.cancel)) } },
    )
}

/** NAS-tab delete of a file that is still on the phone: what happens to the phone copy. */
@Composable
fun PhoneCopiesDialog(canDeleteFromPhone: Boolean, onChoose: (PhoneCopyChoice) -> Unit, onDismiss: () -> Unit) {
    ChoiceDialog(
        title = stringResource(R.string.delete_phone_copies_title),
        message = stringResource(R.string.delete_phone_copies),
        choices = listOf(
            DialogChoice(stringResource(R.string.delete_phone_copies_delete), "choiceDeleteFromPhone", enabled = canDeleteFromPhone) {
                onChoose(PhoneCopyChoice.DELETE_FROM_PHONE)
            },
            DialogChoice(stringResource(R.string.delete_phone_copies_exclude), "choiceExclude") { onChoose(PhoneCopyChoice.KEEP_EXCLUDED) },
            DialogChoice(stringResource(R.string.delete_phone_copies_back_up), "choiceBackUpAgain") { onChoose(PhoneCopyChoice.KEEP_BACK_UP_AGAIN) },
        ),
        onDismiss = onDismiss,
    )
}

/** Phone-tab delete in "Altijd vragen" mode: delete from the phone only, or also from the NAS. */
@Composable
fun PhoneChoiceDialog(question: DeleteDecision.NeedsChoice, onChoose: (PhoneChoice) -> Unit, onDismiss: () -> Unit) {
    ChoiceDialog(
        title = stringResource(R.string.delete_ask_title),
        message = stringResource(R.string.delete_ask),
        choices = listOf(
            DialogChoice(
                stringResource(R.string.delete_ask_phone_only), "choicePhoneOnly",
                hint = if (question.notOnNas) stringResource(R.string.delete_ask_not_on_nas) else null,
            ) { onChoose(PhoneChoice.PHONE_ONLY) },
            DialogChoice(
                stringResource(R.string.delete_ask_phone_and_nas), "choicePhoneAndNas",
                hint = question.nasKeep?.let { stringResource(R.string.delete_ask_nas_kept, stringResource(it.reason())) },
            ) { onChoose(PhoneChoice.PHONE_AND_NAS) },
        ),
        onDismiss = onDismiss,
    )
}

private fun NasKeepReason.reason() = when (this) {
    NasKeepReason.NOT_BACKED_UP -> R.string.delete_ask_reason_not_backed_up
    NasKeepReason.LOCKED -> R.string.delete_ask_reason_locked
    NasKeepReason.SHARED -> R.string.delete_ask_reason_shared
    NasKeepReason.NOT_CONFIGURED -> R.string.delete_ask_reason_not_configured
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
