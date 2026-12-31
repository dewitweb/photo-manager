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
import androidx.compose.material3.Checkbox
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
import io.github.dewitweb.nasbackup.app.backup.hasScope
import io.github.dewitweb.nasbackup.app.data.DurabilityException
import io.github.dewitweb.nasbackup.app.data.UnmatchedExclusion
import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.DbBackupStatus
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import io.github.dewitweb.nasbackup.app.settings.SettingsConflictException
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import io.github.dewitweb.nasbackup.app.settings.label
import io.github.dewitweb.nasbackup.app.update.UpdatePendingException
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import kotlinx.coroutines.Job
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
 * [installId]: this installation, to tell its own backups from another phone's. [scope]: the NAS, account and folders
 * they were listed for ([deleteScope]); the choice counts only while the settings still have it.
 */
data class SnapshotChoice(val snapshots: List<SnapshotEntry>, val offer: Boolean, val installId: String, val scope: String)

sealed interface DbBackupMessage {
    data object BackedUp : DbBackupMessage

    /** The database backup was published together with the settings. */
    data object BackedUpWithConfig : DbBackupMessage

    /** The database backup was published, the settings not. */
    data class BackedUpWithoutConfig(val error: String) : DbBackupMessage

    /** Only the settings were saved (database backup off). */
    data object ConfigBackedUp : DbBackupMessage
    data class ConfigBackupFailed(val error: String) : DbBackupMessage

    /** Database and settings backup are both off: nothing was saved. */
    data object BackupDisabled : DbBackupMessage

    /** The NAS settings are not complete: nothing was saved. */
    data object NotConfigured : DbBackupMessage
    data class BackupFailed(val error: String) : DbBackupMessage
    data object NotDecided : DbBackupMessage
    data object NoneFound : DbBackupMessage
    data object NoConfigsFound : DbBackupMessage
    data class ConfigListFailed(val error: String) : DbBackupMessage
    data class ConfigReadFailed(val error: String) : DbBackupMessage

    /** The saved settings come from a newer app version. */
    data object ConfigNewer : DbBackupMessage
    data class ConfigRestored(val result: ConfigImportResult) : DbBackupMessage

    /** The settings were saved or restored meanwhile: nothing changed; review again. */
    data object ConfigConflict : DbBackupMessage

    /** A backup kept running; nothing changed. */
    data object ConfigBusy : DbBackupMessage
    data class ConfigRestoreFailed(val error: String) : DbBackupMessage
    data class Restored(val result: ImportResult, val waiting: Int) : DbBackupMessage
    data class RestoreFailed(val error: String) : DbBackupMessage

    /** The database was restored; comparing it with this phone failed and is done again by the next backup. */
    data class RestoredNotCompared(val error: String) : DbBackupMessage

    /** The database was restored, but the choice for this NAS was not saved: choose again. */
    data class RestoreChoiceNotSaved(val error: String) : DbBackupMessage

    /** The choice for this NAS was not saved; nothing was restored, so the choice stays open. */
    data class ChoiceNotSaved(val error: String) : DbBackupMessage

    /** Looking for backups found no choice yet, and the phone could not save what the app needs; no files are copied. */
    data class OfferNotSaved(val error: String) : DbBackupMessage

    /** The NAS settings changed after the backups were listed: nothing was restored or chosen; choose again. */
    data object RestoreTargetChanged : DbBackupMessage

    /** An app update is being installed; the restore did not start. */
    data object UpdatePending : DbBackupMessage
    data class ListFailed(val error: String) : DbBackupMessage

    /** Wrong password or host key while looking for backups: fixed in the settings, nothing is chosen. */
    data object OfferNeedsUser : DbBackupMessage
}

/** Saved settings read from the NAS and compared with this phone's ([changes]), as they were at [generation]. */
data class ConfigReview(
    val entry: ConfigBackupEntry,
    val parsed: ParsedConfigSnapshot,
    val changes: List<ConfigChange>,
    val generation: Long,
)

data class DbBackupUiState(
    val status: DbBackupStatus = DbBackupStatus(),
    /** The last settings backups; a database backup with settings counts for both. */
    val configStatus: DbBackupStatus = DbBackupStatus(),
    val configured: Boolean = false,
    /** The database or the settings backup is on; with both off "back up now" has nothing to save. */
    val snapshotsEnabled: Boolean = true,
    val busy: Boolean = false,
    val choice: SnapshotChoice? = null,
    /** The saved settings on the NAS to choose from. */
    val configChoice: List<ConfigBackupEntry>? = null,
    /** Chosen saved settings shown to the user; nothing changes until the user restores selected parts. */
    val configReview: ConfigReview? = null,
    /** Restoring settings or a database waits for a running backup. */
    val waiting: Boolean = false,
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

    /** The last database restore; only its wait for a running backup can be cancelled. */
    private var restoreJob: Job? = null

    /** The open choice was for other NAS settings, or a check came while busy: look for backups after the current action. */
    private var offerStale = false
    private val imports = combine(service.unmatchedFlow(), service.unsettledCount()) { unmatched, unsettled -> unmatched to unsettled }

    val state: StateFlow<DbBackupUiState> = combine(
        ui, repository.dbBackupStatus, repository.configBackupStatus, repository.settings, imports,
    ) { s, status, configStatus, settings, (unmatched, unsettled) ->
        s.copy(
            status = status, configStatus = configStatus, configured = settings.problems().isEmpty(),
            snapshotsEnabled = settings.dbBackupEnabled || settings.configBackupEnabled, unmatched = unmatched, unsettled = unsettled,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), DbBackupUiState())

    /**
     * On connecting to a NAS (also at each app start): offers its database backups until the user chose. While another
     * action is busy it is remembered and runs once after that action.
     */
    fun checkOffer() {
        if (work { findOffer() } == null) offerStale = true
    }

    private suspend fun findOffer() {
        val settings = repository.current()
        if (settings.problems().isNotEmpty()) return
        when (val gate = service.gate(settings)) {
            RestoreGate.Decided -> ui.update { it.copy(offerFailed = null, undecided = false) }
            is RestoreGate.NotSaved -> ui.update { it.copy(offerFailed = null, message = DbBackupMessage.OfferNotSaved(describe(gate.error)), undecided = true) }
            is RestoreGate.Found -> ui.update {
                it.copy(choice = SnapshotChoice(gate.snapshots, offer = true, repository.installId(), settings.deleteScope()), offerFailed = null, undecided = true)
            }
            is RestoreGate.Failed -> ui.update {
                if (gate.needsUser) {
                    it.copy(offerFailed = null, undecided = true, message = it.message ?: DbBackupMessage.OfferNeedsUser)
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
        if (settings.problems().isNotEmpty()) return@work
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
                it.copy(choice = SnapshotChoice(list, offer, repository.installId(), settings.deleteScope()))
            }
        }
        // No backups: nothing to choose, as on connecting; the waiting backup can start.
        if (list.isEmpty() && offer) {
            if (!decideOrReport(settings)) return@work
            ui.update { it.copy(undecided = false, offerFailed = null) }
            onDecided(settings)
        }
    }

    /** No restore; for an offer this is remembered for this NAS. Nothing on the NAS changes. */
    fun decline() = work {
        val choice = ui.value.choice
        if (choice?.offer == true) {
            val settings = repository.current()
            if (!settings.hasScope(choice.scope)) return@work targetChanged()
            if (!decideOrReport(settings)) return@work
            ui.update { it.copy(choice = null, undecided = false) }
            onDecided(settings)
        } else {
            ui.update { it.copy(choice = null) }
        }
    }

    /** The choice stays open until the restore succeeded, so after a failure or a cancelled wait the user can retry or decline. */
    fun restore(entry: SnapshotEntry) {
        val scope = ui.value.choice?.scope ?: return
        work { restore(scope, entry) }?.let { restoreJob = it }
    }

    /** Stops waiting for a running backup; nothing is restored or chosen. A restore that already runs goes on. */
    fun cancelRestoreWait() {
        if (ui.value.waiting) restoreJob?.cancel()
    }

    private suspend fun restore(scope: String, entry: SnapshotEntry) {
        try {
            val (result, reconciled, settings, compareError) =
                service.restore(scope, entry) { waiting -> ui.update { it.copy(waiting = waiting) } }
            val message = compareError?.let { DbBackupMessage.RestoredNotCompared(describe(it)) } ?: DbBackupMessage.Restored(result, reconciled.waiting)
            ui.update { it.copy(choice = null, undecided = false, message = message) }
            onDecided(settings)
        } catch (_: UpdatePendingException) {
            ui.update { it.copy(message = DbBackupMessage.UpdatePending) }
        } catch (_: RestoreTargetChangedException) {
            targetChanged()
        } catch (e: RestoreChoiceNotSavedException) {
            ui.update { it.copy(message = DbBackupMessage.RestoreChoiceNotSaved(describe(e))) }
        } catch (e: IOException) {
            ui.update { it.copy(message = DbBackupMessage.RestoreFailed(describe(e))) }
        } catch (e: SQLException) {
            ui.update { it.copy(message = DbBackupMessage.RestoreFailed(describe(e))) }
        } catch (e: DurabilityException) {
            // From the only transaction of the restore, which is then rolled back: nothing was changed.
            ui.update { it.copy(message = DbBackupMessage.RestoreFailed(describe(e))) }
        }
    }

    /** Remembers the choice for [settings]; false with a message when it could not be saved, so the choice stays open. */
    private suspend fun decideOrReport(settings: NasSettings): Boolean = try {
        service.decide(settings)
        true
    } catch (e: IOException) {
        ui.update { it.copy(message = DbBackupMessage.ChoiceNotSaved(describe(e))) }
        false
    }

    private fun targetChanged() {
        ui.update { it.copy(choice = null, message = DbBackupMessage.RestoreTargetChanged) }
        offerStale = true
    }

    fun backupNow() = work {
        val (result, settings) = service.backupNow()
        val message = when (result) {
            DbBackupResult.Published -> if (settings.configBackupEnabled) DbBackupMessage.BackedUpWithConfig else DbBackupMessage.BackedUp
            is DbBackupResult.PublishedWithoutConfig -> DbBackupMessage.BackedUpWithoutConfig(describe(result.error))
            DbBackupResult.ConfigPublished -> DbBackupMessage.ConfigBackedUp
            is DbBackupResult.ConfigFailed -> DbBackupMessage.ConfigBackupFailed(describe(result.error))
            DbBackupResult.NotDecided -> DbBackupMessage.NotDecided
            DbBackupResult.Disabled -> DbBackupMessage.BackupDisabled
            DbBackupResult.NotConfigured -> DbBackupMessage.NotConfigured
            is DbBackupResult.Failed -> DbBackupMessage.BackupFailed(describe(result.error))
        }
        ui.update { it.copy(message = message) }
    }

    /** Settings: lists the saved settings on the NAS to choose one. Nothing changes yet. */
    fun chooseConfig() = work {
        val list = try {
            service.listConfigs(repository.current())
        } catch (e: IOException) {
            ui.update { it.copy(message = DbBackupMessage.ConfigListFailed(describe(e))) }
            return@work
        }
        ui.update { if (list.isEmpty()) it.copy(message = DbBackupMessage.NoConfigsFound) else it.copy(configChoice = list) }
    }

    /** Reads the chosen saved settings and shows how they differ from this phone's. Nothing changes yet. */
    fun reviewConfig(entry: ConfigBackupEntry) = work {
        try {
            val parsed = service.readConfig(repository.current(), entry)
            val (changes, generation) = service.configChanges(parsed.snapshot)
            ui.update { it.copy(configChoice = null, configReview = ConfigReview(entry, parsed, changes, generation)) }
        } catch (_: NewerConfigSnapshotException) {
            ui.update { it.copy(message = DbBackupMessage.ConfigNewer) }
        } catch (e: IOException) {
            ui.update { it.copy(message = DbBackupMessage.ConfigReadFailed(describe(e))) }
        }
    }

    /** Restores only the [groups] the user selected. On any problem nothing changes and the reason is shown. */
    fun restoreConfig(groups: Set<ConfigGroup>) = work {
        val review = ui.value.configReview ?: return@work
        val message = try {
            val result = service.importConfig(review.parsed.snapshot, groups, review.generation) { ui.update { it.copy(waiting = true) } }
            ui.update { it.copy(configReview = null) }
            DbBackupMessage.ConfigRestored(result)
        } catch (_: UpdatePendingException) {
            DbBackupMessage.UpdatePending
        } catch (_: SettingsConflictException) {
            ui.update { it.copy(configReview = null) }
            DbBackupMessage.ConfigConflict
        } catch (_: ConfigImportBusyException) {
            DbBackupMessage.ConfigBusy
        } catch (e: IOException) {
            DbBackupMessage.ConfigRestoreFailed(describe(e))
        }
        ui.update { it.copy(waiting = false, message = message) }
    }

    /** Closes the choice or review of saved settings; nothing changes. */
    fun closeConfig() = ui.update { it.copy(configChoice = null, configReview = null) }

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

    /** Null when another action is busy: then nothing starts. */
    private fun work(block: suspend () -> Unit): Job? {
        if (ui.value.busy) return null
        ui.update { it.copy(busy = true) }
        return viewModelScope.launch {
            try {
                block()
            } finally {
                ui.update { it.copy(busy = false) }
                // Also after a cancelled wait. Cleared first: one remembered check gives one run.
                if (offerStale) {
                    offerStale = false
                    checkOffer()
                }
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

/** App data page under the database switch: warnings, last result and the restore. */
@Composable
fun DbDatabaseStatus(state: DbBackupUiState, onRestore: () -> Unit, onCompareAnyStorage: () -> Unit) {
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
        OutlinedButton(onClick = onRestore, enabled = state.configured && !state.busy, modifier = Modifier.testTag("dbRestore")) {
            Text(stringResource(R.string.db_restore))
        }
    }
}

/** App data page under the settings switch: last result and the restore. */
@Composable
fun DbConfigStatus(state: DbBackupUiState, onRestoreConfig: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val configStatus = state.configStatus
        Text(
            configStatus.lastSuccessAt?.let { stringResource(R.string.config_backup_last_success, Instant.ofEpochMilli(it).local()) }
                ?: stringResource(R.string.config_backup_never),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (configStatus.lastFailureAt != null) {
            Text(
                stringResource(R.string.config_backup_last_failure, Instant.ofEpochMilli(configStatus.lastFailureAt).local(), configStatus.lastError.orEmpty()),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        OutlinedButton(onClick = onRestoreConfig, enabled = state.configured && !state.busy, modifier = Modifier.testTag("configRestore")) {
            Text(stringResource(R.string.config_restore))
        }
    }
}

/** App data page: the one button that saves what is switched on, with its busy indicator. */
@Composable
fun DbBackupNow(state: DbBackupUiState, onBackupNow: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!state.snapshotsEnabled) {
            Text(stringResource(R.string.db_backup_disabled), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("dbBackupDisabled"))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBackupNow, enabled = state.configured && state.snapshotsEnabled && !state.busy, modifier = Modifier.testTag("dbBackupNow")) {
                Text(stringResource(R.string.db_backup_now))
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
    onReviewConfig: (ConfigBackupEntry) -> Unit = {},
    onRestoreConfig: (Set<ConfigGroup>) -> Unit = {},
    onCloseConfig: () -> Unit = {},
    onCancelRestoreWait: () -> Unit = {},
) {
    val choice = state.choice
    val message = state.message
    val configChoice = state.configChoice
    val configReview = state.configReview
    when {
        // A message first: after a failed restore the choice shows again behind it.
        message != null -> AlertDialog(
            onDismissRequest = onDismissMessage,
            text = { Text(messageText(message)) },
            confirmButton = { TextButton(onClick = onDismissMessage) { Text(stringResource(android.R.string.ok)) } },
        )
        choice != null -> SnapshotChoiceDialog(choice, state.busy, state.waiting, onRestore, onDecline, onCloseOffer, onCancelRestoreWait)
        configReview != null -> ConfigReviewDialog(configReview, state.busy, state.waiting, onRestoreConfig, onCloseConfig)
        configChoice != null -> ConfigChoiceDialog(configChoice, state.busy, onReviewConfig, onCloseConfig)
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
    DbBackupMessage.BackedUpWithConfig -> stringResource(R.string.db_backup_done_with_config)
    is DbBackupMessage.BackedUpWithoutConfig -> stringResource(R.string.db_backup_done_without_config, message.error)
    DbBackupMessage.ConfigBackedUp -> stringResource(R.string.config_backup_done)
    is DbBackupMessage.ConfigBackupFailed -> stringResource(R.string.config_backup_failed, message.error)
    DbBackupMessage.BackupDisabled -> stringResource(R.string.db_backup_disabled)
    DbBackupMessage.NotConfigured -> stringResource(R.string.attention_not_configured)
    DbBackupMessage.NoConfigsFound -> stringResource(R.string.config_restore_none)
    is DbBackupMessage.ConfigListFailed -> stringResource(R.string.config_restore_list_failed, message.error)
    is DbBackupMessage.ConfigReadFailed -> stringResource(R.string.config_restore_read_failed, message.error)
    DbBackupMessage.ConfigNewer -> stringResource(R.string.config_restore_newer)
    DbBackupMessage.ConfigConflict -> stringResource(R.string.config_restore_conflict)
    DbBackupMessage.ConfigBusy -> stringResource(R.string.config_restore_busy)
    is DbBackupMessage.ConfigRestoreFailed -> stringResource(R.string.config_restore_failed, message.error)
    is DbBackupMessage.ConfigRestored -> buildList {
        add(stringResource(R.string.config_restore_done))
        if (message.result.accountCleared) add(stringResource(R.string.config_restore_account_cleared))
        if (message.result.pendingFolders.isNotEmpty()) {
            add(stringResource(R.string.config_restore_pending_folders, message.result.pendingFolders.joinToString(", ")))
        }
        if (message.result.languageFailed) add(stringResource(R.string.config_restore_language_failed))
    }.joinToString("\n\n")
    is DbBackupMessage.BackupFailed -> stringResource(R.string.db_backup_failed, message.error)
    DbBackupMessage.NotDecided -> stringResource(R.string.db_backup_not_decided)
    DbBackupMessage.NoneFound -> stringResource(R.string.db_restore_none)
    DbBackupMessage.OfferNeedsUser -> stringResource(R.string.db_restore_offer_needs_user)
    is DbBackupMessage.Restored -> stringResource(
        R.string.db_restore_done, message.result.onNas, message.result.goneFromNas, message.result.exclusions, message.waiting,
    )
    is DbBackupMessage.RestoreFailed -> stringResource(R.string.db_restore_failed, message.error)
    is DbBackupMessage.RestoredNotCompared -> stringResource(R.string.db_restore_not_compared, message.error)
    is DbBackupMessage.RestoreChoiceNotSaved -> stringResource(R.string.db_restore_choice_not_saved, message.error)
    is DbBackupMessage.ChoiceNotSaved -> stringResource(R.string.db_choice_not_saved, message.error)
    is DbBackupMessage.OfferNotSaved -> stringResource(R.string.db_offer_not_saved, message.error)
    DbBackupMessage.RestoreTargetChanged -> stringResource(R.string.db_restore_target_changed)
    DbBackupMessage.UpdatePending -> stringResource(R.string.update_pending_blocked)
    is DbBackupMessage.ListFailed -> stringResource(R.string.db_restore_list_failed, message.error)
}

@Composable
private fun SnapshotChoiceDialog(
    choice: SnapshotChoice,
    busy: Boolean,
    waiting: Boolean,
    onRestore: (SnapshotEntry) -> Unit,
    onDecline: () -> Unit,
    onClose: () -> Unit,
    onCancelWait: () -> Unit,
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
                if (waiting) Text(stringResource(R.string.db_restore_waiting), modifier = Modifier.testTag("dbRestoreWaiting"))
                if (choice.offer) Text(stringResource(R.string.db_restore_offer))
                choice.snapshots.forEach { entry ->
                    val usable = entry.compatibility == SnapshotEntry.Compatibility.COMPATIBLE
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = usable && !busy) { selected = entry }.testTag("snapshot:${entry.base}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = entry == chosen, onClick = { selected = entry }, enabled = usable && !busy)
                        Column {
                            Text(entry.createdAt.local())
                            entry.manifest?.let {
                                Text(
                                    stringResource(if (it.origin == choice.installId) R.string.db_snapshot_this_phone else R.string.db_snapshot_other_phone),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Text(
                                    stringResource(if (it.config != null) R.string.db_snapshot_with_config else R.string.db_snapshot_without_config),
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
            if (waiting) {
                TextButton(onClick = onCancelWait, modifier = Modifier.testTag("dbRestoreCancelWait")) { Text(stringResource(R.string.cancel)) }
            } else {
                TextButton(onClick = onDecline, enabled = !busy, modifier = Modifier.testTag("dbRestoreDecline")) {
                    Text(stringResource(if (choice.offer) R.string.db_restore_decline else R.string.cancel))
                }
            }
        },
    )
}

@Composable
private fun ConfigChoiceDialog(entries: List<ConfigBackupEntry>, busy: Boolean, onReview: (ConfigBackupEntry) -> Unit, onClose: () -> Unit) {
    var selected by remember(entries) { mutableStateOf(entries.firstOrNull { it.usable }) }
    val chosen = selected
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(R.string.config_restore_choose_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.config_restore_choose))
                entries.forEach { entry ->
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = entry.usable) { selected = entry }.testTag("config:${entry.base}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = entry == chosen, onClick = { selected = entry }, enabled = entry.usable)
                        Column {
                            Text(entry.createdAt.local())
                            Text(
                                stringResource(
                                    when {
                                        !entry.usable -> R.string.db_snapshot_unusable
                                        entry.kind == ConfigBackupEntry.Kind.PAIRED -> R.string.config_kind_paired
                                        else -> R.string.config_kind_standalone
                                    },
                                ),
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
                TextButton(onClick = { chosen?.let(onReview) }, enabled = chosen != null && !busy, modifier = Modifier.testTag("configReview")) {
                    Text(stringResource(R.string.config_restore_review))
                }
            }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * The differences per group; the user selects what to restore. Groups that change the NAS or where files go
 * ([ConfigGroup.dangerous]) start unselected, so they are only restored when the user selects them.
 */
@Composable
private fun ConfigReviewDialog(review: ConfigReview, busy: Boolean, waiting: Boolean, onRestore: (Set<ConfigGroup>) -> Unit, onClose: () -> Unit) {
    val groups = review.changes.map { it.field.group }.distinct()
    var selected by remember(review) { mutableStateOf(groups.filterNot { it.dangerous }.toSet()) }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(R.string.config_restore_review_title, review.entry.createdAt.local())) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.config_restore_connection_notice), style = MaterialTheme.typography.bodySmall)
                if (review.parsed.ignoredFields.isNotEmpty()) {
                    Text(stringResource(R.string.config_restore_ignored, review.parsed.ignoredFields.joinToString(", ")), style = MaterialTheme.typography.bodySmall)
                }
                if (groups.isEmpty()) Text(stringResource(R.string.config_restore_same))
                groups.forEach { group ->
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !busy) { selected = selected.toggle(group) }.testTag("configGroup:${group.name}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = group in selected, onCheckedChange = { selected = selected.toggle(group) }, enabled = !busy)
                        Text(stringResource(group.label()), style = MaterialTheme.typography.titleSmall)
                    }
                    group.warning()?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    review.changes.filter { it.field.group == group }.forEach { change ->
                        Text(
                            stringResource(R.string.config_restore_change, stringResource(change.field.label()), valueText(change.current), valueText(change.saved)),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (waiting) Text(stringResource(R.string.config_restore_waiting))
            }
        },
        confirmButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (busy) CircularProgressIndicator(Modifier.heightIn(max = 24.dp))
                TextButton(onClick = { onRestore(selected) }, enabled = selected.isNotEmpty() && !busy, modifier = Modifier.testTag("configRestoreConfirm")) {
                    Text(stringResource(R.string.config_restore_selected))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onClose, enabled = !busy, modifier = Modifier.testTag("configRestoreDecline")) { Text(stringResource(R.string.cancel)) }
        },
    )
}

private fun Set<ConfigGroup>.toggle(group: ConfigGroup) = if (group in this) this - group else this + group

private fun ConfigGroup.label() = when (this) {
    ConfigGroup.CONNECTION -> R.string.config_group_connection
    ConfigGroup.TARGETS -> R.string.config_group_targets
    ConfigGroup.FOLDERS -> R.string.settings_folders
    ConfigGroup.BACKUP -> R.string.config_group_backup
    ConfigGroup.GALLERY -> R.string.config_group_gallery
    ConfigGroup.LANGUAGE -> R.string.settings_language
    ConfigGroup.UPDATES -> R.string.update_auto_check
}

private fun ConfigGroup.warning() = when (this) {
    ConfigGroup.CONNECTION -> R.string.config_group_connection_warning
    ConfigGroup.TARGETS -> R.string.config_group_targets_warning
    ConfigGroup.FOLDERS -> R.string.config_group_folders_warning
    else -> null
}

private fun ConfigField.label() = when (this) {
    ConfigField.ADDRESSES -> R.string.settings_addresses
    ConfigField.USERNAME -> R.string.settings_username
    ConfigField.PHOTO_BASE_DIR -> R.string.settings_photo_dir
    ConfigField.PHOTO_FOLDER_PER_APP -> R.string.config_field_folder_per_app
    ConfigField.FOLDER_BASE_DIR -> R.string.settings_folder_dir
    ConfigField.SHARED_DIR -> R.string.settings_shared_dir
    ConfigField.SHARE_LAYOUT -> R.string.settings_share_layout
    ConfigField.FOLDERS -> R.string.settings_folders
    ConfigField.WIFI_ONLY -> R.string.settings_wifi_only
    ConfigField.CHARGING_ONLY -> R.string.settings_charging_only
    ConfigField.INCLUDE_VIDEOS -> R.string.settings_include_videos
    ConfigField.DB_BACKUP_ENABLED -> R.string.config_field_db_backup
    ConfigField.CONFIG_BACKUP_ENABLED -> R.string.settings_config_backup_enabled
    ConfigField.NAS_CONTINUOUS -> R.string.config_field_nas_continuous
    ConfigField.PHONE_BY_FOLDER -> R.string.config_field_phone_by_folder
    ConfigField.FOLDER_SORT_DESCENDING -> R.string.gallery_sort_descending
    ConfigField.PHONE_SWIPE_DELETE -> R.string.settings_swipe_delete_title
    ConfigField.LANGUAGE -> R.string.settings_language
    ConfigField.DAILY_UPDATE_CHECK -> R.string.update_auto_check
}

@Composable
private fun valueText(value: Any): String = when (value) {
    is Boolean -> stringResource(if (value) R.string.config_value_on else R.string.config_value_off)
    is AppLanguage -> stringResource(value.label)
    is PhoneDeleteMode -> stringResource(value.label())
    is ShareLayout -> stringResource(value.label())
    is List<*> -> value.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: stringResource(R.string.config_value_none)
    is String -> value.ifEmpty { stringResource(R.string.config_value_none) }
    else -> value.toString()
}

private const val MAX_LISTED = 20
