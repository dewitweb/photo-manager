// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.update.UpdatePendingException
import io.github.dewitweb.nasbackup.core.media.RecycleBin
import io.github.dewitweb.nasbackup.core.media.RemoveResultUnknown
import io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Shows each deletion notice; a newer notice replaces the one shown. Scheduled deletions offer undo. */
suspend fun showDeletionNotices(deletions: DeletionController, snackbar: SnackbarHostState, resources: Resources) {
    deletions.notices.collectLatest { notice ->
        snackbar.currentSnackbarData?.dismiss()
        when (notice) {
            is DeletionNotice.Scheduled -> showUndo(deletions, notice.ticket, snackbar, resources, resources.getString(scheduledMessage(notice.plan)))
            is DeletionNotice.Finished -> {
                snackbar.showSnackbar(resources.getString(finishedMessage(notice.result)), duration = SnackbarDuration.Long)
                deletions.seen(notice)
            }
        }
    }
}

/** Offers undo for [ticket]; the message goes away at once when the deletion can no longer be undone. */
private suspend fun showUndo(deletions: DeletionController, ticket: Long, snackbar: SnackbarHostState, resources: Resources, text: String) = coroutineScope {
    val message = launch {
        val result = snackbar.showSnackbar(text, actionLabel = resources.getString(R.string.delete_undo), duration = SnackbarDuration.Short)
        if (result == SnackbarResult.ActionPerformed) deletions.undo(ticket)
    }
    deletions.undoableTickets.first { ticket !in it }
    message.cancel()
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
        outcome.cause is ChangedWhileWaiting -> R.string.delete_changed_waiting
        outcome.cause is BackupUnproven -> when (outcome.cause.note) {
            BatchNote.NAS_DELETING -> R.string.delete_nas_deleting
            BatchNote.NAS_DELETE_OPEN -> R.string.delete_nas_delete_open
            else -> R.string.delete_backup_unproven
        }
        outcome.cause is TrashUnknown -> R.string.delete_trash_unknown
        outcome.cause is NasDeleteRefused -> if (outcome.cause.phoneCopyGone) R.string.delete_phone_copies_gone else R.string.delete_nas_in_use
        outcome.cause is SoleCopyKept -> when (outcome.cause.reason) {
            SoleCopyKeep.LOCKED -> R.string.gallery_locked
            SoleCopyKeep.CHANGED -> R.string.delete_nas_changed
            SoleCopyKeep.RESTORING -> R.string.delete_nas_restoring
            SoleCopyKeep.ORIGINAL -> R.string.nas_original_changed
        }
        outcome.cause is NasDeleteBusy -> R.string.delete_nas_busy
        outcome.cause is NasDeleteOpen -> R.string.delete_nas_still_open
        outcome.cause is RemoveRefusedException -> R.string.delete_nas_refused
        // Only reported when the NAS still had the file after the remove without an answer.
        outcome.cause is RemoveResultUnknown -> R.string.delete_nas_still_there
        outcome.cause is NasDeleteUnknown -> R.string.delete_nas_unknown
        outcome.cause is NasCopyUnrecorded -> R.string.delete_nas_unrecorded
        outcome.cause is TrashedWithoutBackup -> R.string.delete_trashed_without_backup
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

/** The NAS file a dialog is about; its folder too, as the same name can be in more folders. */
@Composable
fun NasFileName(path: String) {
    Column {
        Text(path.substringAfterLast('/'), Modifier.testTag("nasFileName"))
        Text(path.substringBeforeLast('/'), style = MaterialTheme.typography.bodySmall)
    }
}

/** What the recycle bin on the NAS means for a delete. It always takes the space of its longest text, so a new [bin] moves nothing. */
@Composable
fun RecycleBinText(bin: RecycleBin) {
    Box {
        RecycleBin.entries.filter { it != bin }.forEach { Text(stringResource(it.message()), Modifier.alpha(0f).clearAndSetSemantics {}) }
        Text(stringResource(bin.message()), Modifier.testTag("recycleBinText").semantics { liveRegion = LiveRegionMode.Polite })
    }
}

private fun RecycleBin.message() = when (this) {
    RecycleBin.FOUND -> R.string.delete_recycle_bin_found
    RecycleBin.NOT_FOUND -> R.string.delete_recycle_bin_not_found
    RecycleBin.UNKNOWN -> R.string.delete_recycle_bin_unknown
}

/** A question with a list of options and a cancel button; dismissing the dialog also cancels. [nasPath]: the file it is about, [bin]: its recycle bin. */
@Composable
fun ChoiceDialog(
    title: String,
    message: String,
    choices: List<DialogChoice>,
    onDismiss: () -> Unit,
    nasPath: String? = null,
    bin: RecycleBin? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                nasPath?.let { NasFileName(it) }
                Text(message)
                bin?.let { RecycleBinText(it) }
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
fun PhoneCopiesDialog(
    path: String,
    canDeleteFromPhone: Boolean,
    bin: RecycleBin,
    onChoose: (PhoneCopyChoice) -> Unit,
    onDismiss: () -> Unit,
    canBackUpAgain: Boolean = true,
    whileExcluded: Boolean = false,
) {
    ChoiceDialog(
        title = stringResource(R.string.delete_phone_copies_title),
        message = stringResource(R.string.delete_phone_copies),
        choices = listOfNotNull(
            DialogChoice(stringResource(R.string.delete_phone_copies_delete), "choiceDeleteFromPhone", enabled = canDeleteFromPhone) {
                onChoose(PhoneCopyChoice.DELETE_FROM_PHONE)
            },
            if (whileExcluded) {
                DialogChoice(stringResource(R.string.delete_phone_copies_while_excluded), "choiceWhileExcluded") {
                    onChoose(PhoneCopyChoice.KEEP_WHILE_EXCLUDED)
                }
            } else {
                DialogChoice(stringResource(R.string.delete_phone_copies_exclude), "choiceExclude") { onChoose(PhoneCopyChoice.KEEP_EXCLUDED) }
            },
            DialogChoice(stringResource(R.string.delete_phone_copies_back_up), "choiceBackUpAgain") { onChoose(PhoneCopyChoice.KEEP_BACK_UP_AGAIN) }
                .takeIf { canBackUpAgain },
        ),
        onDismiss = onDismiss,
        nasPath = path,
        bin = bin,
    )
}

/** NAS-tab delete of a file without a known phone copy; only [onConfirm] deletes. */
@Composable
fun ConfirmNasDialog(path: String, bin: RecycleBin, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_confirm_nas_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NasFileName(path)
                Text(stringResource(R.string.delete_confirm_nas))
                RecycleBinText(bin)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("confirmNasDelete")) { Text(stringResource(R.string.delete_confirm_nas_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("confirmNasCancel")) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** The confirmation of a delete of the protected original at [path]. */
@Composable
fun OriginalDialog(path: String, bin: RecycleBin, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.nas_original_delete_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NasFileName(path)
                Text(stringResource(R.string.nas_original_delete_message))
                RecycleBinText(bin)
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.nas_original_delete_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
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

/** Grouped Phone-tab delete in "Altijd vragen" mode: one question for all items, each answer with what it would do. */
@Composable
fun BatchChoiceDialog(question: BatchDecision.NeedsChoice, onChoose: (PhoneChoice) -> Unit, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val count = question.ifPhoneOnly.let { it.phoneItems + it.skipped.values.sum() }
    ChoiceDialog(
        title = pluralStringResource(R.plurals.delete_batch_title, count, count),
        message = stringResource(R.string.delete_batch_ask),
        choices = listOf(
            DialogChoice(
                stringResource(R.string.delete_ask_phone_only), "choicePhoneOnly",
                hint = batchSummaryLines(resources, question.ifPhoneOnly).joinToString("\n"),
            ) { onChoose(PhoneChoice.PHONE_ONLY) },
            DialogChoice(
                stringResource(R.string.delete_ask_phone_and_nas), "choicePhoneAndNas",
                hint = batchSummaryLines(resources, question.ifPhoneAndNas).joinToString("\n"),
            ) { onChoose(PhoneChoice.PHONE_AND_NAS) },
        ),
        onDismiss = onDismiss,
    )
}

/** What one answer of a grouped delete does: phone items, NAS files, NAS copies kept (by reason) and items left out. */
fun batchSummaryLines(resources: Resources, summary: BatchSummary): List<String> = buildList {
    add(resources.getQuantityString(R.plurals.delete_batch_phone, summary.phoneItems, summary.phoneItems))
    if (summary.nasFiles > 0) add(resources.getQuantityString(R.plurals.delete_batch_nas, summary.nasFiles, summary.nasFiles))
    NasKeepReason.entries.forEach { reason ->
        summary.nasKept[reason]?.let { n -> add(resources.getQuantityString(R.plurals.delete_batch_kept, n, n, resources.getString(reason.reason()))) }
    }
    addAll(skippedLines(resources, summary))
}

private fun skippedLines(resources: Resources, summary: BatchSummary): List<String> = listOfNotNull(
    summary.skipped[BatchSkip.LOCKED]?.let { resources.getQuantityString(R.plurals.delete_batch_skipped_locked, it, it) },
    summary.skipped[BatchSkip.NOT_ON_NAS]?.let { resources.getQuantityString(R.plurals.delete_batch_skipped_not_on_nas, it, it) },
)

/** The one notice of a scheduled grouped delete, shown with its undo action. */
fun batchScheduledText(resources: Resources, summary: BatchSummary): String {
    val kept = summary.nasKept.values.sum()
    return (
        listOfNotNull(
            resources.getQuantityString(R.plurals.delete_batch_scheduled_phone, summary.phoneItems, summary.phoneItems),
            summary.nasFiles.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.delete_batch_scheduled_nas, it, it) },
            kept.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.delete_batch_scheduled_kept, it, it) },
        ) + skippedLines(resources, summary)
    ).joinToString(" ")
}

/** Every selected item was left out; nothing was scheduled. */
fun batchNothingText(resources: Resources, summary: BatchSummary): String =
    (listOf(resources.getString(R.string.delete_batch_nothing)) + skippedLines(resources, summary)).joinToString(" ")

/**
 * The one notice of a grouped delete that did not fully go as announced: what is in the trash, what is still on the
 * phone and why, what has no proven backup, what is not known, which NAS files were deleted, queued or kept, and what the app could not record.
 */
fun batchFinishedText(resources: Resources, notice: BatchNotice.Finished): String {
    val report = notice.report
    if (report.causes.any { it is ChangedWhileWaiting }) return resources.getString(R.string.delete_batch_changed_waiting)
    fun q(id: Int, n: Int) = n.takeIf { it > 0 }?.let { resources.getQuantityString(id, it, it) }
    val notDeleted = report.phone.count {
        it.fate == PhoneFate.DECLINED || it.fate == PhoneFate.NOT_RUN || (it.fate == PhoneFate.SKIPPED && it.key !in notice.plan.skipped)
    }
    val needBackup = notice.plan.plans.filter { it.requireBackup }.flatMapTo(HashSet()) { plan -> plan.phone.map { it.key } }
    fun kept(vararg notes: BatchNote) = report.phone.count { it.key in needBackup && it.fate == PhoneFate.SKIPPED && it.note in notes }
    val unproven = kept(BatchNote.CHANGED, BatchNote.NOT_BACKED_UP)
    val deleteOpen = kept(BatchNote.NAS_DELETE_OPEN)
    val withoutBackup = report.phone.count { it.key in needBackup && it.fate == PhoneFate.TRASHED && it.note != null }
    val unrecorded = report.phone.count { it.fate == PhoneFate.TRASHED && (it.note == BatchNote.RECORD_FAILED || it.note == BatchNote.UPDATE_PENDING) } +
        report.nas.count { it.deleted && it.note == BatchNote.RECORD_FAILED }
    val updatePending = report.phone.any { it.note == BatchNote.UPDATE_PENDING } || report.nas.any { it.note == BatchNote.UPDATE_PENDING }
    return listOfNotNull(
        q(R.plurals.delete_batch_done_trashed, report.count(PhoneFate.TRASHED)),
        q(R.plurals.delete_batch_done_not_deleted, notDeleted),
        q(R.plurals.delete_batch_done_unproven, unproven),
        q(R.plurals.delete_batch_done_nas_deleting, kept(BatchNote.NAS_DELETING)),
        q(R.plurals.delete_batch_done_nas_delete_open, deleteOpen),
        q(R.plurals.delete_batch_done_without_backup, withoutBackup),
        q(R.plurals.delete_batch_done_unknown, report.count(PhoneFate.UNCONFIRMED)),
        q(R.plurals.delete_batch_done_nas, report.nas.count { it.deleted }),
        q(R.plurals.delete_batch_done_nas_queued, report.nas.count { it.queued }),
        q(R.plurals.delete_batch_done_nas_kept, report.nas.count { !it.deleted && !it.queued && it.note != BatchNote.UNKNOWN }),
        q(R.plurals.delete_batch_done_nas_unknown, report.nas.count { it.note == BatchNote.UNKNOWN }),
        q(R.plurals.delete_batch_done_unrecorded, unrecorded),
        when {
            updatePending -> resources.getString(R.string.delete_batch_retry_after_update)
            notDeleted > unproven + deleteOpen -> resources.getString(R.string.delete_batch_retry)
            else -> null
        },
    ).joinToString(" ")
}

/** Shows each grouped-delete notice; a newer notice replaces the one shown. A scheduled group offers one undo for all. */
suspend fun showBatchNotices(deletions: DeletionController, snackbar: SnackbarHostState, resources: Resources) {
    deletions.batchNotices.collectLatest { notice ->
        snackbar.currentSnackbarData?.dismiss()
        when (notice) {
            is BatchNotice.Scheduled -> showUndo(deletions, notice.ticket, snackbar, resources, batchScheduledText(resources, notice.plan.summary))
            is BatchNotice.Finished -> {
                snackbar.showSnackbar(batchFinishedText(resources, notice), duration = SnackbarDuration.Long)
                deletions.seen(notice)
            }
        }
    }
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
