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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/** Progress of a running restore, e.g. 3 of 10 files. */
data class RestoreProgress(val done: Int, val total: Int)

/** Result text of a finished restore; [finishedAt] in epoch millis. */
data class RestoreSummary(val text: String, val finishedAt: Long)

data class RestoreState(
    /** NAS paths chosen to restore. */
    val selected: Set<String> = emptySet(),
    /** Collecting all media of a folder and its subfolders. */
    val collecting: Boolean = false,
    val collectFailed: Boolean = false,
    /** The selection is being queued; further starts are ignored until that is done. */
    val starting: Boolean = false,
    /** Queuing the selection failed; the selection is kept to try again. */
    val startFailed: Boolean = false,
    /** Number of files of the restore that was just started, for a confirmation. */
    val started: Int? = null,
    val running: RestoreProgress? = null,
    /** Result of the restore that finished last, until it is dismissed. */
    val finished: RestoreSummary? = null,
) {
    val count: Int get() = selected.size
}

/** Selection of NAS photos/videos to restore to the phone; browsing itself is done by a NAS gallery view model. */
class RestoreViewModel(
    private val walk: suspend (NasTreeWalker) -> List<NasFolder>,
    private val startRestore: suspend (List<String>) -> Unit,
    running: Flow<RestoreProgress?> = flowOf(null),
    finished: Flow<RestoreSummary?> = flowOf(null),
    /** Finish time of the result the user dismissed, kept across restarts. */
    dismissedAt: Flow<Long> = flowOf(Long.MIN_VALUE),
    private val setDismissedAt: suspend (Long) -> Unit = {},
    /** Restarts restores whose lists were kept, e.g. after they could not start in the background. */
    resumeKept: suspend () -> Unit = {},
    private val onStartFailed: (Exception) -> Unit = {},
) : ViewModel() {
    private val _state = MutableStateFlow(RestoreState())
    val state: StateFlow<RestoreState> = _state.asStateFlow()
    private var collectJob: Job? = null
    /** Hides a dismissed result at once, before the saved time is read back. */
    private val dismissedNow = MutableStateFlow(Long.MIN_VALUE)

    init {
        viewModelScope.launch { resumeKept() }
        viewModelScope.launch { running.collect { p -> _state.update { it.copy(running = p) } } }
        viewModelScope.launch {
            combine(finished, dismissedAt, dismissedNow) { summary, saved, now ->
                summary?.takeIf { it.finishedAt > maxOf(saved, now) }
            }
                .collect { summary -> _state.update { it.copy(finished = summary) } }
        }
    }

    fun toggle(path: String) = _state.update {
        it.copy(selected = if (path in it.selected) it.selected - path else it.selected + path, started = null, startFailed = false)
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
        _state.update { it.copy(selected = emptySet(), collecting = false, collectFailed = false, startFailed = false) }
    }

    /** Starts restoring the selection in the background and clears it once it is queued; on failure it is kept. */
    fun start() {
        val s = _state.value
        if (s.selected.isEmpty() || s.collecting || s.starting) return
        _state.update { it.copy(starting = true, startFailed = false, started = null) }
        viewModelScope.launch {
            try {
                startRestore(s.selected.sorted())
            } catch (e: CancellationException) {
                _state.update { it.copy(starting = false) }
                throw e
            } catch (e: Exception) {
                onStartFailed(e)
                _state.update { it.copy(starting = false, startFailed = true) }
                return@launch
            }
            _state.update { it.copy(selected = it.selected - s.selected, started = s.selected.size, starting = false) }
        }
    }

    fun dismissStarted() = _state.update { it.copy(started = null) }

    /** Hides the shown result until a later restore finishes. */
    fun dismissFinished() {
        val finishedAt = _state.value.finished?.finishedAt ?: return
        dismissedNow.value = finishedAt
        viewModelScope.launch { setDismissedAt(finishedAt) }
    }
}
