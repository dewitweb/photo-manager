// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Does [run] in [scope], so it goes on when the caller ends. At most one runs and one waits, however often it was asked for. */
class ConflatedRuns(scope: CoroutineScope, private val onFailed: (Exception) -> Unit, private val run: suspend () -> Unit) {
    private val requests = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (request in requests) {
                try {
                    run()
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    onFailed(e)
                }
            }
        }
    }

    fun request() {
        requests.trySend(Unit)
    }
}
