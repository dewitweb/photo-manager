// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import android.database.SQLException
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.data.UnmatchedExclusion
import io.github.dewitweb.nasbackup.app.settings.DbBackupStatus
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import io.github.dewitweb.nasbackup.app.update.UpdatePendingException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * The database backups found on the NAS; [offer]: found on connecting, so declining is remembered for this NAS.
 * [installId]: this installation, to tell its own backups from another phone's.
 */
data class SnapshotChoice(val snapshots: List<SnapshotEntry>, val offer: Boolean, val installId: String)

sealed interface DbBackupMessage {
    data object BackedUp : DbBackupMessage
    data class BackupFailed(val error: String) : DbBackupMessage
    data object NotDecided : DbBackupMessage
    data object NoneFound : DbBackupMessage
    data class Restored(val result: ImportResult, val waiting: Int) : DbBackupMessage
    data class RestoreFailed(val error: String) : DbBackupMessage

    /** An app update is being installed; the restore did not start. */
    data object UpdatePending : DbBackupMessage
    data class ListFailed(val error: String) : DbBackupMessage

    /** Wrong password or host key while looking for backups: fixed in the settings, nothing is chosen. */
    data object OfferNeedsUser : DbBackupMessage
}

data class DbBackupUiState(
    val status: DbBackupStatus = DbBackupStatus(),
    val configured: Boolean = false,
    val busy: Boolean = false,
    val choice: SnapshotChoice? = null,
    /** Looking for backups on connecting failed: unknown, so uploads wait. Closing it chooses nothing. */
    val offerFailed: String? = null,
    /** The NAS may have backups and the user did not choose yet: no uploads until then. */
    val undecided: Boolean = false,
    /** From the database, so they survive a restart; see [io.github.dewitweb.nasbackup.app.data.ImportDao.unmatched]. */
    val unmatched: List<UnmatchedExclusion> = emptyList(),
    /** Files from a restored backup not compared with this phone yet; uploads of possibly the same files wait. */
    val unsettled: Int = 0,
    val message: DbBackupMessage? = null,
)

/**
 * Database backup actions for the settings page and the restore choice on connecting to a NAS. [onDecided] runs once the
 * user chose (restore or decline), so the waiting backup can start. Nothing else counts as a choice.
 */
class DbBackupViewModel(
    private val service: DbBackupService,
    private val repository: SettingsRepository,
    private val onDecided: (NasSettings) -> Unit = {},
) : ViewModel() {
    private val ui = MutableStateFlow(DbBackupUiState())
    private val imports = combine(service.unmatchedFlow(), service.unsettledCount()) { unmatched, unsettled -> unmatched to unsettled }

    val state: StateFlow<DbBackupUiState> = combine(ui, repository.dbBackupStatus, repository.settings, imports) { s, status, settings, (unmatched, unsettled) ->
        s.copy(status = status, configured = settings.problems().isEmpty(), unmatched = unmatched, unsettled = unsettled)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), DbBackupUiState())

    /** On connecting to a NAS (also at each app start): offers its database backups until the user chose. */
    fun checkOffer() = work {
        val settings = repository.current()
        if (settings.problems().isNotEmpty()) return@work
        when (val gate = service.gate(settings)) {
            RestoreGate.Decided -> ui.update { it.copy(offerFailed = null, undecided = false) }
            is RestoreGate.Found -> ui.update {
                it.copy(choice = SnapshotChoice(gate.snapshots, offer = true, repository.installId()), offerFailed = null, undecided = true)
            }
            is RestoreGate.Failed -> ui.update {
                if (gate.needsUser) {
                    it.copy(offerFailed = null, undecided = true, message = DbBackupMessage.OfferNeedsUser)
                } else {
                    it.copy(offerFailed = describe(gate.error), undecided = true)
                }
            }
        }
    }

    /** Closes the failed search or the offer without choosing: uploads keep waiting, the settings show how to go on. */
    fun closeOffer() = ui.update { it.copy(offerFailed = null, choice = if (it.choice?.offer == true) null else it.choice) }

    /** Settings: lists the backups on the NAS to choose one. */
    fun chooseBackup() = work {
        val settings = repository.current()
        val list = try {
            service.list(settings)
        } catch (e: IOException) {
            ui.update { it.copy(message = DbBackupMessage.ListFailed(describe(e))) }
            return@work
        }
        val offer = !service.isDecided(settings)
        ui.update {
            if (list.isEmpty()) {
                it.copy(message = DbBackupMessage.NoneFound)
            } else {
                it.copy(choice = SnapshotChoice(list, offer, repository.installId()))
            }
        }
        // No backups: nothing to choose, as on connecting; the waiting backup can start.
        if (list.isEmpty() && offer) {
            service.decide(settings)
            ui.update { it.copy(undecided = false, offerFailed = null) }
            onDecided(settings)
        }
    }

    /** No restore; for an offer this is remembered for this NAS. Nothing on the NAS changes. */
    fun decline() = work {
        val offer = ui.value.choice?.offer == true
        if (offer) {
            val settings = repository.current()
            service.decide(settings)
            ui.update { it.copy(choice = null, undecided = false) }
            onDecided(settings)
        } else {
            ui.update { it.copy(choice = null) }
        }
    }

    /** The choice stays open until the restore succeeded, so after a failure the user can retry or decline. */
    fun restore(entry: SnapshotEntry) = work {
        val settings = repository.current()
        try {
            val (result, reconciled) = service.restore(settings, entry)
            ui.update { it.copy(choice = null, undecided = false, message = DbBackupMessage.Restored(result, reconciled.waiting)) }
            onDecided(settings)
        } catch (_: UpdatePendingException) {
            ui.update { it.copy(message = DbBackupMessage.UpdatePending) }
        } catch (e: IOException) {
            ui.update { it.copy(message = DbBackupMessage.RestoreFailed(describe(e))) }
        } catch (e: SQLException) {
            ui.update { it.copy(message = DbBackupMessage.RestoreFailed(describe(e))) }
        }
    }

    fun backupNow() = work {
        val message = when (val result = service.backupNow(repository.current())) {
            DbBackupResult.Published -> DbBackupMessage.BackedUp
            DbBackupResult.NotDecided -> DbBackupMessage.NotDecided
            is DbBackupResult.Failed -> DbBackupMessage.BackupFailed(describe(result.error))
        }
        ui.update { it.copy(message = message) }
    }

    /** The user's choice for the files shown ([unmatched]) that may match an exclusion from the restored backup. */
    fun resolveUnmatched(unmatched: List<UnmatchedExclusion>, exclude: Boolean) = work {
        service.reconciler.resolve(unmatched, exclude)
        onDecided(repository.current())
    }

    /** The user's choice to compare also files from storage not shown now (an SD card that is not inserted). */
    fun compareAnyStorage() = work {
        val settings = repository.current()
        service.compareAnyStorage(settings)
        onDecided(settings)
    }

    fun dismissMessage() = ui.update { it.copy(message = null) }

    private fun work(block: suspend () -> Unit) {
        if (ui.value.busy) return
        ui.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                block()
            } finally {
                ui.update { it.copy(busy = false) }
            }
        }
    }

    private fun describe(e: Exception) = e.message ?: e.javaClass.simpleName

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

private val timeFormat = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)

private fun Instant.local(): String = timeFormat.withLocale(Locale.getDefault()).format(atZone(ZoneId.systemDefault()))

/** Settings section under the database backup switch: last result and the manual actions. */
@Composable
fun DbBackupSection(state: DbBackupUiState, onBackupNow: () -> Unit, onRestore: () -> Unit, onCompareAnyStorage: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val status = state.status
        if (state.undecided) {
            Text(stringResource(R.string.db_restore_undecided), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
        if (state.unmatched.isNotEmpty()) {
            val count = state.unmatched.distinctBy { it.phone.key }.size
            Text(pluralStringResource(R.plurals.db_restore_unmatched_waiting, count, count), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
        if (state.unsettled > 0) {
            Text(pluralStringResource(R.plurals.db_restore_unsettled, state.unsettled, state.unsettled), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = onCompareAnyStorage, enabled = !state.busy, modifier = Modifier.testTag("dbCompareAnyStorage")) {
                Text(stringResource(R.string.db_restore_compare_any_storage))
            }
        }
        Text(
            status.lastSuccessAt?.let { stringResource(R.string.db_backup_last_success, Instant.ofEpochMilli(it).local()) }
                ?: stringResource(R.string.db_backup_never),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (status.lastFailureAt != null) {
            Text(
                stringResource(R.string.db_backup_last_failure, Instant.ofEpochMilli(status.lastFailureAt).local(), status.lastError.orEmpty()),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBackupNow, enabled = state.configured && !state.busy, modifier = Modifier.testTag("dbBackupNow")) {
                Text(stringResource(R.string.db_backup_now))
            }
            OutlinedButton(onClick = onRestore, enabled = state.configured && !state.busy, modifier = Modifier.testTag("dbRestore")) {
                Text(stringResource(R.string.db_restore))
            }
            if (state.busy) CircularProgressIndicator(Modifier.heightIn(max = 24.dp))
        }
    }
}

/** App-wide dialogs: the restore choice, a failed search on connecting, files that may be excluded, and results. */
@Composable
fun DbBackupDialogs(
    state: DbBackupUiState,
    onRestore: (SnapshotEntry) -> Unit,
    onDecline: () -> Unit,
    onRetryOffer: () -> Unit,
    onCloseOffer: () -> Unit,
    onOpenSettings: () -> Unit,
    onResolveUnmatched: (List<UnmatchedExclusion>, exclude: Boolean) -> Unit,
    onDismissMessage: () -> Unit,
) {
    val choice = state.choice
    val message = state.message
    when {
        // A message first: after a failed restore the choice shows again behind it.
        message != null -> AlertDialog(
            onDismissRequest = onDismissMessage,
            text = { Text(messageText(message)) },
            confirmButton = { TextButton(onClick = onDismissMessage) { Text(stringResource(android.R.string.ok)) } },
        )
        choice != null -> SnapshotChoiceDialog(choice, state.busy, onRestore, onDecline, onCloseOffer)
        state.offerFailed != null && !state.busy -> AlertDialog(
            onDismissRequest = onCloseOffer,
            title = { Text(stringResource(R.string.db_restore_offer_title)) },
            text = { Text(stringResource(R.string.db_restore_list_failed, state.offerFailed)) },
            confirmButton = { TextButton(onClick = onRetryOffer) { Text(stringResource(R.string.gallery_nas_retry)) } },
            dismissButton = {
                Row {
                    TextButton(onClick = { onCloseOffer(); onOpenSettings() }) { Text(stringResource(R.string.db_restore_open_settings)) }
                    TextButton(onClick = onCloseOffer, modifier = Modifier.testTag("dbOfferClose")) { Text(stringResource(R.string.cancel)) }
                }
            },
        )
        state.unmatched.isNotEmpty() -> {
            val shown = state.unmatched
            val count = shown.distinctBy { it.phone.key }.size
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.db_restore_unmatched_title)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(pluralStringResource(R.plurals.db_restore_unmatched, count, count))
                        shown.distinctBy { it.phone.key }.take(MAX_LISTED).forEach { Text("• ${it.phone.name}") }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { onResolveUnmatched(shown, true) }, enabled = !state.busy) { Text(stringResource(R.string.db_restore_keep_excluded)) }
                },
                dismissButton = {
                    TextButton(onClick = { onResolveUnmatched(shown, false) }, enabled = !state.busy) { Text(stringResource(R.string.db_restore_back_up_anyway)) }
                },
            )
        }
    }
}

@Composable
private fun messageText(message: DbBackupMessage): String = when (message) {
    DbBackupMessage.BackedUp -> stringResource(R.string.db_backup_done)
    is DbBackupMessage.BackupFailed -> stringResource(R.string.db_backup_failed, message.error)
    DbBackupMessage.NotDecided -> stringResource(R.string.db_backup_not_decided)
    DbBackupMessage.NoneFound -> stringResource(R.string.db_restore_none)
    DbBackupMessage.OfferNeedsUser -> stringResource(R.string.db_restore_offer_needs_user)
    is DbBackupMessage.Restored -> stringResource(
        R.string.db_restore_done, message.result.onNas, message.result.goneFromNas, message.result.exclusions, message.waiting,
    )
    is DbBackupMessage.RestoreFailed -> stringResource(R.string.db_restore_failed, message.error)
    DbBackupMessage.UpdatePending -> stringResource(R.string.update_pending_blocked)
    is DbBackupMessage.ListFailed -> stringResource(R.string.db_restore_list_failed, message.error)
}

@Composable
private fun SnapshotChoiceDialog(
    choice: SnapshotChoice,
    busy: Boolean,
    onRestore: (SnapshotEntry) -> Unit,
    onDecline: () -> Unit,
    onClose: () -> Unit,
) {
    var selected by remember(choice) { mutableStateOf(choice.snapshots.firstOrNull { it.compatibility == SnapshotEntry.Compatibility.COMPATIBLE }) }
    var confirming by remember(choice) { mutableStateOf(false) }
    val chosen = selected
    if (confirming && chosen != null) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.db_restore_confirm_title)) },
            text = { Text(stringResource(R.string.db_restore_confirm, chosen.createdAt.local())) },
            confirmButton = {
                TextButton(onClick = { confirming = false; onRestore(chosen) }, modifier = Modifier.testTag("dbRestoreConfirm")) {
                    Text(stringResource(R.string.db_restore))
                }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) } },
        )
        return
    }
    AlertDialog(
        // Closing an offer chooses nothing: uploads keep waiting and the settings show the offer again.
        onDismissRequest = { if (!busy) if (choice.offer) onClose() else onDecline() },
        title = { Text(stringResource(if (choice.offer) R.string.db_restore_offer_title else R.string.db_restore_choose_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (choice.offer) Text(stringResource(R.string.db_restore_offer))
                choice.snapshots.forEach { entry ->
                    val usable = entry.compatibility == SnapshotEntry.Compatibility.COMPATIBLE
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = usable) { selected = entry }.testTag("snapshot:${entry.base}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = entry == chosen, onClick = { selected = entry }, enabled = usable)
                        Column {
                            Text(entry.createdAt.local())
                            entry.manifest?.let {
                                Text(
                                    stringResource(if (it.origin == choice.installId) R.string.db_snapshot_this_phone else R.string.db_snapshot_other_phone),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            Text(
                                when (entry.compatibility) {
                                    SnapshotEntry.Compatibility.COMPATIBLE -> pluralStringResource(
                                        R.plurals.db_snapshot_files, entry.manifest?.files ?: 0, entry.manifest?.files ?: 0,
                                    )
                                    SnapshotEntry.Compatibility.NEWER -> stringResource(R.string.db_snapshot_newer)
                                    SnapshotEntry.Compatibility.UNUSABLE -> stringResource(R.string.db_snapshot_unusable)
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (busy) CircularProgressIndicator(Modifier.heightIn(max = 24.dp))
                TextButton(onClick = { confirming = true }, enabled = chosen != null && !busy) { Text(stringResource(R.string.db_restore)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDecline, enabled = !busy, modifier = Modifier.testTag("dbRestoreDecline")) {
                Text(stringResource(if (choice.offer) R.string.db_restore_decline else R.string.cancel))
            }
        },
    )
}

private const val MAX_LISTED = 20
