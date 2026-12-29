// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.core.media.NasRecycleBin
import io.github.dewitweb.nasbackup.core.media.RecycleBin
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * Looks up the NAS recycle bin for a delete dialog, on its own connection ([NasSessionProvider.useOwn]) and without any
 * lock, so it never holds up a delete. After [limitMs], or when the caller stops, the connection is closed without
 * waiting and the lookup is left behind.
 */
class RecycleBinLookup(
    private val sessions: NasSessionProvider,
    private val scope: CoroutineScope,
    private val limitMs: Long = 5_000,
) {
    /** Any failure, also no answer in time, gives [RecycleBin.UNKNOWN]. */
    suspend fun find(path: String): RecycleBin {
        val open = AtomicReference<RemoteFs?>()
        val lookup = scope.async(Dispatchers.IO) {
            try {
                sessions.useOwn { remote ->
                    open.set(remote)
                    // Either this sees the stop, or the stop sees the connection and closes it.
                    ensureActive()
                    NasRecycleBin(remote).find(path)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                RecycleBin.UNKNOWN
            }
        }
        try {
            return withTimeoutOrNull(limitMs) { lookup.await() } ?: RecycleBin.UNKNOWN
        } finally {
            if (!lookup.isCompleted) {
                lookup.cancel()
                // A blocking call only ends when its connection is closed.
                scope.launch(Dispatchers.IO) { runCatching { open.get()?.close() } }
            }
        }
    }
}
