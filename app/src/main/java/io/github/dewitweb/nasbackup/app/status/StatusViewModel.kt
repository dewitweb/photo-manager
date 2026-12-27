package io.github.dewitweb.nasbackup.app.status

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.backup.BackupWorker
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.StatusCount
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import kotlinx.coroutines.flow.Flow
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
    /** Non-null while a backup is running: files done / total in this run. */
    val running: Pair<Int, Int>? = null,
    /** A backup is queued and waiting for its conditions (e.g. Wi-Fi or charging). */
    val waiting: Boolean = false,
    val failedFiles: List<BackupFileEntity> = emptyList(),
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
) : ViewModel() {
    private var latestSettings: NasSettings? = null

    val state: StateFlow<StatusUiState> = combine(settings, counts, failedFiles, workInfos) { s, c, failed, works ->
        latestSettings = s
        val byStatus = c.associate { it.status to it.count }
        val running = works.firstOrNull { it.state == WorkInfo.State.RUNNING }
        StatusUiState(
            configured = s.problems().isEmpty(),
            done = byStatus[BackupStatus.DONE] ?: 0,
            pending = byStatus[BackupStatus.PENDING] ?: 0,
            failed = byStatus[BackupStatus.FAILED] ?: 0,
            running = running?.let { it.progress.getInt(BackupWorker.KEY_DONE, 0) to it.progress.getInt(BackupWorker.KEY_TOTAL, 0) },
            waiting = running == null && works.any { it.state == WorkInfo.State.ENQUEUED && BackupScheduler.TAG_NOW in it.tags },
            failedFiles = failed,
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

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
