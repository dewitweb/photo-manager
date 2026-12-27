// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.NasTreeWalker
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/** Progress of a running restore, e.g. 3 of 10 files. */
data class RestoreProgress(val done: Int, val total: Int)

data class RestoreState(
    /** NAS paths chosen to restore. */
    val selected: Set<String> = emptySet(),
    /** Collecting all media of a folder and its subfolders. */
    val collecting: Boolean = false,
    val collectFailed: Boolean = false,
    /** Number of files of the restore that was just started, for a confirmation. */
    val started: Int? = null,
    val running: RestoreProgress? = null,
) {
    val count: Int get() = selected.size
}

/** Selection of NAS photos/videos to restore to the phone; browsing itself is done by a NAS gallery view model. */
class RestoreViewModel(
    private val walk: suspend (NasTreeWalker) -> List<NasFolder>,
    private val startRestore: suspend (List<String>) -> Unit,
    running: Flow<RestoreProgress?> = flowOf(null),
    /** Restarts restores whose lists were kept, e.g. after they could not start in the background. */
    resumeKept: suspend () -> Unit = {},
) : ViewModel() {
    private val _state = MutableStateFlow(RestoreState())
    val state: StateFlow<RestoreState> = _state.asStateFlow()
    private var collectJob: Job? = null

    init {
        viewModelScope.launch { resumeKept() }
        viewModelScope.launch { running.collect { p -> _state.update { it.copy(running = p) } } }
    }

    fun toggle(path: String) = _state.update {
        it.copy(selected = if (path in it.selected) it.selected - path else it.selected + path, started = null)
    }

    /** Adds all photos/videos in [folder] and its subfolders to the selection. */
    fun selectFolder(folder: String) {
        if (_state.value.collecting) return
        collectJob = viewModelScope.launch {
            _state.update { it.copy(collecting = true, collectFailed = false, started = null) }
            val found = mutableSetOf<String>()
            val walker = NasTreeWalker(folder)
            try {
                while (!walker.isDone) walk(walker).forEach { f -> f.media.mapTo(found) { it.path } }
                _state.update { it.copy(selected = it.selected + found, collecting = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(collecting = false, collectFailed = true) }
            }
        }
    }

    fun clear() {
        collectJob?.cancel()
        _state.update { it.copy(selected = emptySet(), collecting = false, collectFailed = false) }
    }

    /** Starts restoring the selection in the background and clears it. */
    fun start() {
        val s = _state.value
        if (s.selected.isEmpty() || s.collecting) return
        viewModelScope.launch {
            startRestore(s.selected.sorted())
            _state.update { it.copy(selected = it.selected - s.selected, started = s.selected.size) }
        }
    }

    fun dismissStarted() = _state.update { it.copy(started = null) }
}
