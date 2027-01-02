// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Starts one NAS check after deletes, once none was reported for [quietMs] and nothing it waits for is [busy]. After a
 * check it pauses for [pauseMs], so deletes that go on do not each give one; the last request then still counts. Requests
 * only live in memory in [scope], and only a delete makes one: what a check itself changes never starts another check.
 */
@OptIn(FlowPreview::class)
class NasCheckTrigger(
    scope: CoroutineScope,
    /** A delete can still be undone or runs, or a backup runs or waits; it may check the NAS itself. */
    private val busy: Flow<Boolean>,
    /** How many NAS checks started so far, by anything. */
    private val started: () -> Long,
    /** Whether a check that started after that many checks is complete; then no other one is needed. */
    private val completeAfter: (Long) -> Boolean,
    /** Whether the app may contact the NAS by itself now; when not, the request ends. */
    private val allowed: suspend () -> Boolean,
    private val check: suspend () -> Unit,
    private val onFailed: (Exception) -> Unit = {},
    quietMs: Long = QUIET_MS,
    private val pauseMs: Long = PAUSE_MS,
) {
    private class Request(val started: Long)

    private val last = MutableStateFlow<Request?>(null)

    init {
        scope.launch { last.filterNotNull().debounce(quietMs).collect { handle(it) } }
    }

    /** Something was deleted. */
    fun request() = last.update { Request(started()) }

    private suspend fun handle(request: Request) {
        try {
            busy.first { !it }
            // A newer request has its own quiet time, and its check covers this one.
            if (last.value !== request || completeAfter(request.started)) return
            if (!allowed()) return
            check()
            // Requests made meanwhile wait in [last].
            delay(pauseMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onFailed(e)
        }
    }

    companion object {
        const val QUIET_MS = 3_000L
        const val PAUSE_MS = 60_000L
    }
}
