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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class StatusUiState(
    val configured: Boolean = false,
    val done: Int = 0,
    /** Tracked backup records found on the NAS at the last successful verification. */
    val onNasAtVerification: Int? = null,
    val indexedNasPaths: Long? = null,
    val pending: Int = 0,
    val failed: Int = 0,
    /** Files removed by another app from the phone, the NAS or both; see [BackupStatus.isGone]. */
    val missing: Int = 0,
    /** Files on the phone without a backup because the user excluded them; not part of the counts above. */
    val excluded: Int = 0,
    /** Non-null while a backup is running: files done / total in this run. */
    val running: Pair<Int, Int>? = null,
    /** A backup is queued and waiting for its conditions (e.g. Wi-Fi or charging). */
    val waiting: Boolean = false,
    val failedFiles: List<BackupFileEntity> = emptyList(),
    val verifying: Boolean = false,
    /** Result of the last "check NAS", until the next check. */
    val verifyResult: VerifyResult? = null,
    /** How many of the missing files of [verifyResult] the user excluded and still has on the phone. */
    val verifyExcluded: Int = 0,
) {
    val total: Int get() = done + pending + failed
}

/**
 * How many of the files that a NAS check found missing ([facts]) are on the phone and [excluded] by the user. Excluded files
 * the check did not reach do not count: they are not among its missing files.
 */
internal fun excludedMissing(facts: List<NasFact>, excluded: List<BackupFileEntity>): Int {
    val keys = excluded.mapTo(HashSet()) { it.key }
    return facts.count { !it.present && it.status == BackupStatus.NAS_GONE && it.key in keys }
}

class StatusViewModel(
    settings: Flow<NasSettings>,
    counts: Flow<List<StatusCount>>,
    failedFiles: Flow<List<BackupFileEntity>>,
    workInfos: Flow<List<WorkInfo>>,
    private val startBackup: (NasSettings) -> Unit,
    private val retryFailed: suspend () -> Unit,
    /** Checks the NAS; with how many of the missing files are excluded ([excludedMissing]). */
    private val verifyNas: suspend (NasSettings) -> Pair<VerifyResult, Int>,
    inventory: Flow<Pair<String, Long>?> = flowOf(null),
    /** The phone files without a backup that the user excluded; see [io.github.dewitweb.nasbackup.app.data.BackupFileDao.withoutBackup]. */
    excluded: Flow<List<BackupFileEntity>> = flowOf(emptyList()),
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
                if (changed) verification.value = verification.value.copy(onNasAtVerification = null)
                currentSettings.value = SettingsSnapshot(settings, scope, (previous?.generation ?: 0L) + if (changed) 1L else 0L)
            }
        }
    }

    private val base = combine(currentSettings, counts, failedFiles, workInfos, verification) { snapshot, c, failed, works, v ->
        val s = snapshot?.settings
        val byStatus = c.associate { it.status to it.count }
        val running = works.firstOrNull { it.state == WorkInfo.State.RUNNING }
        StatusUiState(
            configured = s?.problems()?.isEmpty() == true,
            done = byStatus[BackupStatus.DONE] ?: 0,
            onNasAtVerification = if (snapshot?.scope != null && snapshot.generation == v.generation) v.onNasAtVerification else null,
            pending = byStatus[BackupStatus.PENDING] ?: 0,
            failed = byStatus[BackupStatus.FAILED] ?: 0,
            missing = byStatus.filterKeys { it.isGone }.values.sum(),
            running = running?.let { it.progress.getInt(BackupWorker.KEY_DONE, 0) to it.progress.getInt(BackupWorker.KEY_TOTAL, 0) },
            waiting = running == null && works.any { it.state == WorkInfo.State.ENQUEUED && BackupScheduler.TAG_NOW in it.tags },
            failedFiles = failed,
            verifying = v.running,
            verifyResult = v.result,
            verifyExcluded = v.excluded,
        )
    }

    val state: StateFlow<StatusUiState> = combine(base, inventory, currentSettings) { state, count, settings ->
        state.copy(indexedNasPaths = count?.takeIf { it.first == settings?.scope }?.second)
    }.combine(excluded) { state, rows -> state.without(rows) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS, replayExpirationMillis = 0), StatusUiState())

    /** Takes the excluded [rows] out of the counts and the list; the counts can be a moment older than the rows. */
    private fun StatusUiState.without(rows: List<BackupFileEntity>): StatusUiState {
        if (rows.isEmpty()) return this
        val byStatus = rows.groupingBy { it.status }.eachCount()
        val keys = rows.mapTo(HashSet()) { it.key }
        fun left(count: Int, status: BackupStatus) = (count - (byStatus[status] ?: 0)).coerceAtLeast(0)
        return copy(
            pending = left(pending, BackupStatus.PENDING),
            failed = left(failed, BackupStatus.FAILED),
            missing = left(missing, BackupStatus.NAS_GONE),
            excluded = rows.size,
            failedFiles = failedFiles.filterNot { it.key in keys },
        )
    }

    fun backupNow() {
        currentSettings.value?.settings?.takeIf { it.problems().isEmpty() }?.let(startBackup)
    }

    fun retryFailedFiles() {
        viewModelScope.launch {
            retryFailed()
            backupNow()
        }
    }

    /** Checks that backed-up files are still on the NAS; missing ones are only backed up again when the user agrees. */
    fun verifyNas() {
        val snapshot = currentSettings.value?.takeIf { it.scope != null } ?: return
        if (verification.value.running) return
        verification.value = verification.value.copy(running = true, result = null)
        viewModelScope.launch {
            val (result, excluded) = verifyNas(snapshot.settings)
            val current = currentSettings.value
            val count = if (result is VerifyResult.Checked && current != null && current.scope == snapshot.scope && current.generation == snapshot.generation) {
                result.checked - result.missing
            } else {
                null
            }
            verification.value = Verification(result = result, onNasAtVerification = count, generation = snapshot.generation, excluded = excluded)
        }
    }

    private data class SettingsSnapshot(val settings: NasSettings, val scope: String?, val generation: Long)

    private data class Verification(
        val running: Boolean = false,
        val result: VerifyResult? = null,
        val onNasAtVerification: Int? = null,
        val generation: Long? = null,
        val excluded: Int = 0,
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
