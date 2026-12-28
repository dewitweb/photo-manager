// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkManager
import androidx.work.WorkInfo
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.runDurableTransaction
import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class NasIndexProgress(val run: NasIndexRun? = null, val bytes: Long = 0, val total: Long = 0, val workActive: Boolean = false)

@OptIn(ExperimentalCoroutinesApi::class)
class NasIndexViewModel(
    private val settings: Flow<NasSettings>,
    private val database: BackupDatabase,
    private val manager: WorkManager,
) : ViewModel() {
    private val dao = database.nasIndex()
    private fun scope(value: NasSettings): Pair<String, String>? = try {
        if (!value.canConnect || value.hostKeyFingerprint.isNullOrBlank()) null
        else value.deleteScope() to RemotePaths.normalizeBaseDir(value.photoBaseDir)
    } catch (_: IllegalArgumentException) {
        null
    }

    val progress = settings.flatMapLatest { value ->
        val binding = scope(value) ?: return@flatMapLatest flowOf(NasIndexProgress())
        dao.observeLatest(binding.first, binding.second).flatMapLatest { run ->
            if (run == null) flowOf(NasIndexProgress()) else {
                manager.getWorkInfosForUniqueWorkFlow(NasIndexWorker.name(run.id)).let { infos ->
                    combine(flowOf(run), infos) { saved, work ->
                        val data = work.lastOrNull()?.progress
                        val active = work.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED }
                        NasIndexProgress(saved, data?.getLong(NasIndexWorker.KEY_BYTES, 0) ?: 0, data?.getLong(NasIndexWorker.KEY_TOTAL_BYTES, 0) ?: 0, active)
                    }
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NasIndexProgress())

    fun start(path: String) = viewModelScope.launch {
        val value = settings.first()
        val binding = scope(value) ?: return@launch
        if (!ProtectedRemoteFs.plainAbsolutePath(path) || !ProtectedRemoteFs.atOrUnder(path, binding.second)) return@launch
        val run = NasIndexRun(UUID.randomUUID().toString(), binding.first, binding.second, path, System.currentTimeMillis())
        withContext(Dispatchers.IO) {
            if (dao.start(run)) NasIndexWorker.enqueue(manager, run, value.wifiOnly)
        }
    }

    fun cancel() = viewModelScope.launch(Dispatchers.IO) {
        progress.value.run?.let { NasIndexWorker.cancel(manager, dao, it) }
    }

    fun discard(id: String, generation: Long) = viewModelScope.launch(Dispatchers.IO) {
        if (database.runDurableTransaction { dao.discard(id, generation) }) manager.cancelUniqueWork(NasIndexWorker.name(id))
    }

    fun resume() = viewModelScope.launch(Dispatchers.IO) {
        val run = progress.value.run ?: return@launch
        val value = settings.first()
        if (scope(value) != (run.scope to run.photoRoot)) return@launch
        if (run.state == "QUEUED" || run.state == "RUNNING") dao.pause(run.id, run.generation, "RECOVERED")
        if (dao.resume(run.id, run.generation) == 1) NasIndexWorker.enqueue(manager, run, value.wifiOnly)
    }
}
