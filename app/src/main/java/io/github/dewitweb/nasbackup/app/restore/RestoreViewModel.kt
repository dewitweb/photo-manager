// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Progress of a running restore, e.g. 3 of 10 files. */
data class RestoreProgress(val done: Int, val total: Int)

/** Result text of a finished restore; [finishedAt] in epoch millis. */
data class RestoreSummary(val text: String, val finishedAt: Long)

data class RestoreState(
    val running: RestoreProgress? = null,
    /** Result of the restore that finished last, until it is dismissed. */
    val finished: RestoreSummary? = null,
)

/**
 * Progress and result of the background restores, shown in the NAS tab. [resume] restarts restores whose lists were
 * kept, e.g. after they could not start in the background; the app calls it each time it comes to the foreground.
 */
class RestoreViewModel(
    running: Flow<RestoreProgress?> = flowOf(null),
    finished: Flow<RestoreSummary?> = flowOf(null),
    /** Finish time of the result the user dismissed, kept across restarts. */
    dismissedAt: Flow<Long> = flowOf(Long.MIN_VALUE),
    private val setDismissedAt: suspend (Long) -> Unit = {},
    private val resumeKept: suspend () -> Unit = {},
) : ViewModel() {
    private val _state = MutableStateFlow(RestoreState())
    val state: StateFlow<RestoreState> = _state.asStateFlow()
    /** Hides a dismissed result at once, before the saved time is read back. */
    private val dismissedNow = MutableStateFlow(Long.MIN_VALUE)

    init {
        viewModelScope.launch { running.collect { p -> _state.update { it.copy(running = p) } } }
        viewModelScope.launch {
            combine(finished, dismissedAt, dismissedNow) { summary, saved, now ->
                summary?.takeIf { it.finishedAt > maxOf(saved, now) }
            }
                .collect { summary -> _state.update { it.copy(finished = summary) } }
        }
    }

    /** Queues again the kept lists that have no restore running or waiting; safe to call again. */
    fun resume() {
        viewModelScope.launch { resumeKept() }
    }

    /** Hides the shown result until a later restore finishes. */
    fun dismissFinished() {
        val finishedAt = _state.value.finished?.finishedAt ?: return
        dismissedNow.value = finishedAt
        viewModelScope.launch { setDismissedAt(finishedAt) }
    }
}
