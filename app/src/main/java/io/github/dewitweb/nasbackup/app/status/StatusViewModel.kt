// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.backup.BackupWorker
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.StatusCount
import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareSummary
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareWait
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class StatusUiState(
    val configured: Boolean = false,
    /** Set when only the shared folder keeps the backup from being [configured]. */
    val sharedDirProblem: NasSettings.Problem? = null,
    val done: Int = 0,
    /** Backed-up files whose NAS copy is not in the NAS folder set up now: neither safe nor waiting. */
    val inOtherFolder: Int = 0,
    /** Tracked backup records found on the NAS at the last successful verification. */
    val onNasAtVerification: Int? = null,
    val indexedNasPaths: Long? = null,
    val pending: Int = 0,
    val failed: Int = 0,
    /** Files removed by another app from the phone, the NAS or both; see [BackupStatus.isGone]. */
    val missing: Int = 0,
    /** Non-null while a backup is running: files done / total in this run. */
    val running: Pair<Int, Int>? = null,
    /** A backup is queued and waiting for its conditions (e.g. Wi-Fi or charging). */
    val waiting: Boolean = false,
    /** Conditions known to be missing while [waiting]; empty when none is known to be missing. */
    val waitingReasons: List<WaitingReason> = emptyList(),
    val failedFiles: List<BackupFileEntity> = emptyList(),
    val verifying: Boolean = false,
    /** Result of the last "check NAS", until the next check. */
    val verifyResult: VerifyResult? = null,
    /** Copies to the shared folder that wait or failed. */
    val sharedCopies: ShareSummary = ShareSummary(),
) {
    val total: Int get() = done + pending + failed
}

class StatusViewModel(
    settings: Flow<NasSettings>,
    counts: Flow<List<StatusCount>>,
    failedFiles: Flow<List<BackupFileEntity>>,
    workInfos: Flow<List<WorkInfo>>,
    private val startBackup: (NasSettings) -> Unit,
    private val retryFailed: suspend () -> Unit,
    private val verifyNas: suspend (NasSettings) -> VerifyResult,
    inventory: Flow<Pair<String, Long>?> = flowOf(null),
    conditions: Flow<DeviceConditions> = flowOf(DeviceConditions()),
    sharedCopies: Flow<ShareSummary> = flowOf(ShareSummary()),
    private val retryShared: suspend () -> Unit = {},
    private val dismissShared: suspend () -> Unit = {},
) : ViewModel() {
    private val verification = MutableStateFlow(Verification())
    private val currentSettings = MutableStateFlow<SettingsSnapshot?>(null)

    init {
        viewModelScope.launch {
            settings.collect { settings ->
                val scope = if (settings.problems().isEmpty()) {
                    try {
                        settings.deleteScope()
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                } else {
                    null
                }
                val previous = currentSettings.value
                val changed = previous != null && previous.scope != scope
                if (changed) verification.value = verification.value.copy(onNasAtVerification = null, result = null)
                currentSettings.value = SettingsSnapshot(settings, scope, (previous?.generation ?: 0L) + if (changed) 1L else 0L)
            }
        }
    }

    /** The queued on-demand backup, if any; its constraints decide which conditions it waits for. */
    private val queuedNow: Flow<WorkInfo?> = workInfos.map { works ->
        works.firstOrNull { it.state == WorkInfo.State.ENQUEUED && BackupScheduler.TAG_NOW in it.tags }
    }

    private val base = combine(currentSettings, counts, failedFiles, workInfos, verification) { snapshot, c, failed, works, v ->
        val s = snapshot?.settings
        val byStatus = c.groupBy { it.status }.mapValues { (_, counts) -> counts.sumOf { it.count } }
        // While the settings are not read yet, a file counts as neither.
        val doneInRoot = c.filter { it.status == BackupStatus.DONE }.groupBy { s?.isInNasRoot(it.source, it.remotePath) }
            .mapValues { (_, counts) -> counts.sumOf { it.count } }
        val running = works.firstOrNull { it.state == WorkInfo.State.RUNNING }
        StatusUiState(
            configured = s?.problems()?.isEmpty() == true,
            sharedDirProblem = s?.let { NasSettings.onlySharedDirProblem(it.problems()) },
            done = doneInRoot[true] ?: 0,
            inOtherFolder = doneInRoot[false] ?: 0,
            onNasAtVerification = if (snapshot?.scope != null && snapshot.generation == v.generation) v.onNasAtVerification else null,
            pending = byStatus[BackupStatus.PENDING] ?: 0,
            failed = byStatus[BackupStatus.FAILED] ?: 0,
            missing = byStatus.filterKeys { it.isGone }.values.sum(),
            running = running?.let { it.progress.getInt(BackupWorker.KEY_DONE, 0) to it.progress.getInt(BackupWorker.KEY_TOTAL, 0) },
            waiting = running == null && works.any { it.state == WorkInfo.State.ENQUEUED && BackupScheduler.TAG_NOW in it.tags },
            failedFiles = failed,
            verifying = v.running,
            verifyResult = v.result,
        )
    }

    val state: StateFlow<StatusUiState> = combine(
        base, combine(inventory, sharedCopies, ::Pair), currentSettings, conditions, queuedNow,
    ) { state, (count, shared), settings, device, queued ->
        val reasons = if (state.waiting && queued != null) missingConditions(queued.constraints, device) else emptyList()
        state.copy(indexedNasPaths = count?.takeIf { it.first == settings?.scope }?.second, waitingReasons = reasons, sharedCopies = shared.withNetwork(settings?.settings, device))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS, replayExpirationMillis = 0), StatusUiState())

    fun backupNow() {
        currentSettings.value?.settings?.takeIf { it.problems().isEmpty() }?.let(startBackup)
    }

    fun retryFailedFiles() {
        viewModelScope.launch {
            retryFailed()
            backupNow()
        }
    }

    /** Tries every failed copy to the shared folder again; only for a tap of the user. */
    fun retrySharedCopies() {
        viewModelScope.launch { retryShared() }
    }

    /** Hides the failed copies to a shared folder that was set up before. */
    fun dismissSharedCopies() {
        viewModelScope.launch { dismissShared() }
    }

    /** Android does not start the copying without the network it needs, so the copying itself cannot tell that reason. */
    private fun ShareSummary.withNetwork(settings: NasSettings?, device: DeviceConditions): ShareSummary = when {
        waiting == 0 || wait != null -> this
        device.anyNetwork == false -> copy(wait = ShareWait.OFFLINE)
        settings?.wifiOnly == true && device.unmeteredNetwork == false -> copy(wait = ShareWait.NEEDS_WIFI)
        else -> this
    }

    /** Checks that backed-up files are still on the NAS; missing ones are only backed up again when the user agrees. */
    fun verifyNas() {
        val snapshot = currentSettings.value?.takeIf { it.scope != null } ?: return
        if (verification.value.running) return
        verification.value = verification.value.copy(running = true, result = null)
        viewModelScope.launch {
            val result = verifyNas(snapshot.settings)
            val current = currentSettings.value
            // A check that ends after the NAS scope changed stores no result; running still ends.
            if (current == null || current.scope != snapshot.scope || current.generation != snapshot.generation) {
                verification.value = Verification()
                return@launch
            }
            val count = if (result is VerifyResult.Checked) result.checked - result.missing else null
            verification.value = Verification(result = result, onNasAtVerification = count, generation = snapshot.generation)
        }
    }

    private data class SettingsSnapshot(val settings: NasSettings, val scope: String?, val generation: Long)

    private data class Verification(
        val running: Boolean = false,
        val result: VerifyResult? = null,
        val onNasAtVerification: Int? = null,
        val generation: Long? = null,
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
