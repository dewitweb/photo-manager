// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/** Whether these settings use the NAS, account and folders of [scope] ([deleteScope]); invalid folders never do. */
fun NasSettings.hasScope(scope: String): Boolean = scopeOrNull() == scope

private fun NasSettings.scopeOrNull(): String? = try {
    deleteScope()
} catch (_: IllegalArgumentException) {
    null
}

/**
 * Runs [run] with the current settings while holding [lock]. When the user changes the NAS, account or a NAS folder
 * (also the shared one) meanwhile, the run is stopped, [lock] is released (so who waits for it goes first) and [run] starts again with the
 * new settings. [onRestart] is called before each new start, without [lock].
 */
suspend fun <T : Any> runForCurrentTarget(
    lock: Mutex,
    settings: Flow<NasSettings>,
    onRestart: () -> Unit = {},
    run: suspend (NasSettings) -> T,
): T {
    while (true) {
        val result = lock.withLock {
            val used = settings.first()
            whileTargetStays(settings, used) { run(used) }
        }
        if (result != null) return result
        onRestart()
    }
}

/**
 * The result of [block], or null when it was stopped because the target of [used] changed; it has ended then. Other
 * changed settings do not stop it. A stop from outside is always passed on as a cancellation, never as null.
 */
private suspend fun <T : Any> whileTargetStays(settings: Flow<NasSettings>, used: NasSettings, block: suspend () -> T): T? {
    // Settings without a valid target start no upload, so there is nothing to stop.
    val scope = used.scopeOrNull() ?: return block()
    return coroutineScope {
        val changed = AtomicBoolean()
        val run = async { block() }
        val watcher = launch {
            // The shared folder is no part of the scope, but this run must not write into a new one.
            settings.firstOrNull { !it.hasScope(scope) || it.sharedDir != used.sharedDir } ?: return@launch
            changed.set(true)
            run.cancel()
        }
        try {
            run.await()
        } catch (e: CancellationException) {
            run.join()
            currentCoroutineContext().ensureActive()
            if (changed.get()) null else throw e
        } finally {
            watcher.cancel()
        }
    }
}
