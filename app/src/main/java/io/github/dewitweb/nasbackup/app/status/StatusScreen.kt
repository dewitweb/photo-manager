// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.textRes
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareSummary
import io.github.dewitweb.nasbackup.app.sharedcopy.text

@Composable
fun StatusScreen(
    state: StatusUiState,
    hasMediaPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    onBackupNow: () -> Unit,
    onRetryFailed: () -> Unit,
    onVerifyNas: () -> Unit,
    modifier: Modifier = Modifier,
    /** Shows the files removed by another app again, also after the warning was confirmed. */
    onShowMissing: () -> Unit = {},
    /** Opens the differences between the phone and the NAS; always shown with a NAS. */
    onShowDifferences: () -> Unit = {},
    /** [BackupTargetState.NONE] shows an invitation to set up a NAS instead of the backup counts. */
    target: BackupTargetState = BackupTargetState.READY,
    onRetrySharedCopies: () -> Unit = {},
    /** Hides the failed copies to a shared folder that was set up before. */
    onDismissSharedCopies: () -> Unit = {},
) {
    LazyColumn(modifier.padding(16.dp).testTag("statusList"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!hasMediaPermission) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.status_permission_needed))
                        Button(onClick = onRequestPermission, modifier = Modifier.testTag("grantPermission")) {
                            Text(stringResource(R.string.status_grant_permission))
                        }
                    }
                }
            }
        }
        if (target == BackupTargetState.NONE) {
            item {
                Card(Modifier.fillMaxWidth().testTag("setUpNas")) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.status_set_up_nas))
                        Button(onClick = onOpenSettings) { Text(stringResource(R.string.status_go_to_settings)) }
                    }
                }
            }
            return@LazyColumn
        }
        // When the target is incomplete, the app shows its own banner.
        if (!state.configured && target == BackupTargetState.READY) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(state.sharedDirProblem?.textRes() ?: R.string.status_not_configured))
                        Button(onClick = onOpenSettings) { Text(stringResource(R.string.status_go_to_settings)) }
                    }
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Count(stringResource(R.string.status_done), state.done, "countDone")
                    if (state.inOtherFolder > 0) {
                        Count(stringResource(R.string.status_other_folder), state.inOtherFolder, "countOtherFolder")
                        Text(stringResource(R.string.status_other_folder_explanation), style = MaterialTheme.typography.bodySmall)
                    }
                    Count(stringResource(R.string.status_on_nas_at_verification), state.onNasAtVerification, "countOnNasAtVerification")
                    state.indexedNasPaths?.let {
                        Row(Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.nas_index_inventory), Modifier.weight(1f))
                            Text(it.toString(), Modifier.testTag("countIndexedNasPaths"), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                    Count(stringResource(R.string.status_pending), state.pending, "countPending")
                    Count(stringResource(R.string.status_failed), state.failed, "countFailed")
                    if (state.missing > 0) {
                        Count(stringResource(R.string.status_missing), state.missing, "countMissing")
                        OutlinedButton(onClick = onShowMissing, modifier = Modifier.testTag("showMissing")) {
                            Text(stringResource(R.string.status_show_missing))
                        }
                    }
                }
            }
        }
        state.running?.let { (done, total) ->
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.status_running, done, total), Modifier.testTag("running"))
                    LinearProgressIndicator(progress = { if (total == 0) 0f else done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        if (state.waiting) {
            item { WaitingText(state.waitingReasons) }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onBackupNow,
                    enabled = state.configured && hasMediaPermission && state.running == null,
                    modifier = Modifier.testTag("backupNow"),
                ) { Text(stringResource(R.string.status_backup_now)) }
                if (state.failed > 0) {
                    OutlinedButton(onClick = onRetryFailed, enabled = state.configured, modifier = Modifier.testTag("retryFailed")) {
                        Text(stringResource(R.string.status_retry_failed))
                    }
                }
            }
        }
        if (state.sharedCopies.waiting > 0 || state.sharedCopies.failed > 0 || state.sharedCopies.failedElsewhere > 0) {
            item { SharedCopies(state.sharedCopies, onRetrySharedCopies, onDismissSharedCopies) }
        }
        item {
            OutlinedButton(
                onClick = onVerifyNas,
                enabled = state.configured && !state.verifying && state.running == null,
                modifier = Modifier.testTag("verifyNas"),
            ) { Text(stringResource(if (state.verifying) R.string.status_verifying else R.string.status_verify_nas)) }
        }
        state.verifyResult?.let { result ->
            item { Text(verifyText(result), Modifier.testTag("verifyResult")) }
        }
        item {
            OutlinedButton(onClick = onShowDifferences, modifier = Modifier.testTag("showDifferences")) {
                Text(stringResource(R.string.status_show_differences))
            }
        }
        if (state.failedFiles.isNotEmpty()) {
            item { Text(stringResource(R.string.status_failed_files), style = MaterialTheme.typography.titleMedium) }
            items(state.failedFiles, key = { it.key }) { file ->
                Column {
                    Text(file.relativePath)
                    file.lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

@Composable
internal fun verifyText(result: VerifyResult): String = when (result) {
    is VerifyResult.Checked -> when {
        result.missing > 0 -> pluralStringResource(R.plurals.status_verify_missing, result.missing, result.missing)
        result.notChecked == 0 -> pluralStringResource(R.plurals.status_verify_ok, result.checked, result.checked)
        result.checked > 0 -> pluralStringResource(R.plurals.status_verify_present, result.checked, result.checked)
        else -> null
    }.let { checked ->
        val notChecked = if (result.notChecked == 0) null else pluralStringResource(R.plurals.status_verify_not_checked, result.notChecked, result.notChecked)
        listOfNotNull(checked, notChecked).joinToString(" ")
    }
    VerifyResult.Unreachable -> stringResource(R.string.status_verify_unreachable)
    VerifyResult.NeedsUser -> stringResource(R.string.status_verify_needs_user)
}

@Composable
private fun SharedCopies(copies: ShareSummary, onRetry: () -> Unit, onDismiss: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("sharedCopies")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.shared_copy_title), style = MaterialTheme.typography.titleMedium)
            if (copies.waiting > 0) {
                val reason = stringResource(copies.wait?.text ?: R.string.shared_copy_wait_none)
                Text(
                    pluralStringResource(R.plurals.shared_copy_status_waiting, copies.waiting, copies.waiting) + " " + reason,
                    Modifier.testTag("sharedCopiesWaiting"),
                )
            }
            if (copies.failed > 0) {
                val reasons = copies.problems.map { stringResource(it.text) }
                Text(
                    (listOf(pluralStringResource(R.plurals.shared_copy_status_failed, copies.failed, copies.failed)) + reasons).joinToString(" "),
                    Modifier.testTag("sharedCopiesFailed"),
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(onClick = onRetry, modifier = Modifier.testTag("sharedCopiesRetry")) {
                    Text(stringResource(R.string.shared_copy_retry_all))
                }
            }
            if (copies.failedElsewhere > 0) {
                val reasons = copies.problemsElsewhere.map { stringResource(it.text) }
                Text(
                    (listOf(pluralStringResource(R.plurals.shared_copy_status_elsewhere, copies.failedElsewhere, copies.failedElsewhere)) + reasons).joinToString(" "),
                    Modifier.testTag("sharedCopiesElsewhere"),
                )
                if (copies.canDismissElsewhere) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.testTag("sharedCopiesDismiss")) {
                        Text(stringResource(R.string.shared_copy_dismiss))
                    }
                }
            }
        }
    }
}

@Composable
private fun WaitingText(reasons: List<WaitingReason>) {
    Column(Modifier.testTag("waiting"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (reasons.isEmpty()) {
            Text(stringResource(R.string.status_waiting_neutral), Modifier.testTag("waitingNeutral"))
        }
        reasons.forEach { reason ->
            when (reason) {
                is WaitingReason.BatteryLow -> Text(
                    reason.percent?.let { stringResource(R.string.status_waiting_battery, it) }
                        ?: stringResource(R.string.status_waiting_battery_unknown),
                    Modifier.testTag("waitingBattery"),
                )
                WaitingReason.NoNetwork -> Text(stringResource(R.string.status_waiting_network), Modifier.testTag("waitingNetwork"))
                WaitingReason.NoWifi -> Text(stringResource(R.string.status_waiting_wifi), Modifier.testTag("waitingWifi"))
                WaitingReason.NotCharging -> Text(stringResource(R.string.status_waiting_charging), Modifier.testTag("waitingCharging"))
            }
        }
    }
}

@Composable
private fun Count(label: String, value: Int?, tag: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f))
        Text(value?.toString() ?: stringResource(R.string.status_count_unknown), Modifier.testTag(tag), style = MaterialTheme.typography.titleMedium)
    }
}
