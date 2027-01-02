// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import android.text.format.DateFormat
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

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
    /** Shows the missing files again, also after the warning was confirmed. */
    onShowMissing: () -> Unit = {},
    /** Opens the differences between the phone and the NAS; always shown with a NAS. */
    onShowDifferences: () -> Unit = {},
    /** [BackupTargetState.NONE] shows an invitation to set up a NAS instead of the backup counts. */
    target: BackupTargetState = BackupTargetState.READY,
    /** Asked after [onBackupNow], before any backup starts. */
    question: BackupQuestion? = null,
    onAnswer: (BackupAnswer) -> Unit = {},
) {
    question?.let { BackupQuestionDialog(it, onAnswer) }
    val verifyLine = state.verifyResult?.let { verifyText(it, state.verifyLosses, state.verifyAllBothGone) }.orEmpty()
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
                        Text(stringResource(R.string.status_not_configured))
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
                    if (state.excluded > 0) Count(stringResource(R.string.status_excluded_no_backup), state.excluded, "countExcluded")
                    if (state.excludedInOtherFolder > 0) {
                        Count(stringResource(R.string.status_excluded_other_folder), state.excludedInOtherFolder, "countExcludedOtherFolder")
                    }
                    if (state.missing > 0) {
                        Count(stringResource(R.string.status_missing), state.missing, "countMissing")
                    }
                    if (state.excludedNasGone > 0) {
                        Count(stringResource(R.string.status_excluded_nas_gone), state.excludedNasGone, "countExcludedNasGone")
                    }
                    if (state.missing > 0 || state.excludedNasGone > 0) {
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
                if ((state.failed ?: 0) > 0) {
                    OutlinedButton(onClick = onRetryFailed, enabled = state.configured, modifier = Modifier.testTag("retryFailed")) {
                        Text(stringResource(R.string.status_retry_failed))
                    }
                }
            }
        }
        item {
            OutlinedButton(
                onClick = onVerifyNas,
                enabled = state.configured && !state.verifying && state.running == null,
                modifier = Modifier.testTag("verifyNas"),
            ) { Text(stringResource(if (state.verifying) R.string.status_verifying else R.string.status_verify_nas)) }
        }
        if (verifyLine.isNotEmpty()) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(verifyLine, Modifier.testTag("verifyResult"))
                    state.verifiedAt?.let { Text(verifiedAtText(it), Modifier.testTag("verifiedAt"), style = MaterialTheme.typography.bodySmall) }
                }
            }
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

/**
 * [losses]: what the files that were not found are now. Confirmed ones are not told and not counted as checked. [allBothGone]:
 * all files the check did not find were gone from the phone and the NAS; only then an empty result says there is nothing to check.
 */
@Composable
internal fun verifyText(result: VerifyResult, losses: VerifyLosses = VerifyLosses(), allBothGone: Boolean = true): String = when (result) {
    is VerifyResult.Checked -> {
        val (missing, excluded, bothGone) = losses
        val found = result.checked - result.missing
        val checked = when {
            missing > 0 -> pluralStringResource(R.plurals.status_verify_missing, missing, missing)
            result.notChecked == 0 && losses.isEmpty ->
                when {
                    found > 0 -> pluralStringResource(R.plurals.status_verify_ok, found, found)
                    allBothGone -> stringResource(R.string.status_verify_nothing)
                    else -> null
                }
            found > 0 || result.notChecked == 0 && excluded == 0 && bothGone == 0 -> pluralStringResource(R.plurals.status_verify_present, found, found)
            else -> null
        }
        val notChecked = if (result.notChecked == 0) null else pluralStringResource(R.plurals.status_verify_not_checked, result.notChecked, result.notChecked)
        val excludedGone = if (excluded == 0) null else pluralStringResource(R.plurals.status_verify_excluded, excluded, excluded)
        val bothGoneText = if (bothGone == 0) null else pluralStringResource(R.plurals.status_verify_both_gone, bothGone, bothGone)
        listOfNotNull(checked, excludedGone, bothGoneText, notChecked).joinToString(" ")
    }
    VerifyResult.Unreachable -> stringResource(R.string.status_verify_unreachable)
    VerifyResult.NeedsUser -> stringResource(R.string.status_verify_needs_user)
}

/** When a check ended: the time, and the date when that was not today. Read again when the user comes back to the app and when a new day starts. */
@Composable
internal fun verifiedAtText(millis: Long, clock: () -> Long = System::currentTimeMillis): String {
    var now by remember(millis) { mutableLongStateOf(clock()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { now = clock() }
    val zone = ZoneId.systemDefault()
    LaunchedEffect(now, zone) {
        delay(millisToNextDay(now, zone))
        now = clock()
    }
    return verifiedAtText(
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDateTime(), Instant.ofEpochMilli(now).atZone(zone).toLocalDate(),
        hours24 = DateFormat.is24HourFormat(LocalContext.current),
    )
}

/** From [now] to the start of the next day in [zone]; a day is not always 24 hours and does not always start at 0:00. */
internal fun millisToNextDay(now: Long, zone: ZoneId): Long =
    Instant.ofEpochMilli(now).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - now

@Composable
internal fun verifiedAtText(at: LocalDateTime, today: LocalDate, hours24: Boolean): String {
    fun format(pattern: String) = at.format(DateTimeFormatter.ofPattern(pattern, Locale.getDefault()))
    // The sentence has its own full stop, also after "p.m.".
    val time = format(if (hours24) "HH:mm" else "h:mm a").removeSuffix(".")
    return if (at.toLocalDate() == today) {
        stringResource(R.string.status_verified_today, time)
    } else {
        stringResource(R.string.status_verified_on, format("d MMMM"), time)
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
