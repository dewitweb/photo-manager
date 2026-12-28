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
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class StatusUiState(
    val configured: Boolean = false,
    val done: Int = 0,
    val pending: Int = 0,
    val failed: Int = 0,
    /** Files removed by another app from the phone, the NAS or both; see [BackupStatus.isGone]. */
    val missing: Int = 0,
    /** Non-null while a backup is running: files done / total in this run. */
    val running: Pair<Int, Int>? = null,
    /** A backup is queued and waiting for its conditions (e.g. Wi-Fi or charging). */
    val waiting: Boolean = false,
    val failedFiles: List<BackupFileEntity> = emptyList(),
    val verifying: Boolean = false,
    /** Result of the last "check NAS", until the next check. */
    val verifyResult: VerifyResult? = null,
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
) : ViewModel() {
    private var latestSettings: NasSettings? = null
    private val verification = MutableStateFlow(Verification())

    val state: StateFlow<StatusUiState> = combine(settings, counts, failedFiles, workInfos, verification) { s, c, failed, works, v ->
        latestSettings = s
        val byStatus = c.associate { it.status to it.count }
        val running = works.firstOrNull { it.state == WorkInfo.State.RUNNING }
        StatusUiState(
            configured = s.problems().isEmpty(),
            done = byStatus[BackupStatus.DONE] ?: 0,
            pending = byStatus[BackupStatus.PENDING] ?: 0,
            failed = byStatus[BackupStatus.FAILED] ?: 0,
            missing = byStatus.filterKeys { it.isGone }.values.sum(),
            running = running?.let { it.progress.getInt(BackupWorker.KEY_DONE, 0) to it.progress.getInt(BackupWorker.KEY_TOTAL, 0) },
            waiting = running == null && works.any { it.state == WorkInfo.State.ENQUEUED && BackupScheduler.TAG_NOW in it.tags },
            failedFiles = failed,
            verifying = v.running,
            verifyResult = v.result,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), StatusUiState())

    fun backupNow() {
        latestSettings?.takeIf { it.problems().isEmpty() }?.let(startBackup)
    }

    fun retryFailedFiles() {
        viewModelScope.launch {
            retryFailed()
            backupNow()
        }
    }

    /** Checks that backed-up files are still on the NAS; missing ones are only backed up again when the user agrees. */
    fun verifyNas() {
        val settings = latestSettings?.takeIf { it.problems().isEmpty() } ?: return
        if (verification.value.running) return
        verification.value = Verification(running = true)
        viewModelScope.launch {
            val result = verifyNas(settings)
            verification.value = Verification(result = result)
        }
    }

    private data class Verification(val running: Boolean = false, val result: VerifyResult? = null)

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
