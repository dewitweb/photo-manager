// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.indexing.NasIndexBinding
import io.github.dewitweb.nasbackup.app.indexing.NasIndexResult
import io.github.dewitweb.nasbackup.app.indexing.NasIndexScan
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Reads the content of a protected original on its own connection ([NasSessionProvider.useOwn]), so the connect is limited
 * in time. The connection is closed when no byte came for [stallMs] or when the caller stops. Any failure gives null.
 */
class OriginalReader(
    private val sessions: NasSessionProvider,
    private val current: (NasIndexBinding) -> Boolean,
    private val stallMs: Long = 60_000,
    private val pollMs: Long = 1_000,
) {
    suspend fun read(binding: NasIndexBinding, path: String): OriginalContent? = try {
        coroutineScope {
            val open = AtomicReference<RemoteFs?>()
            val last = AtomicLong(System.nanoTime())
            val caller = currentCoroutineContext().job
            val watchdog = launch(Dispatchers.Default) {
                try {
                    while (open.get() == null || (System.nanoTime() - last.get()) / 1_000_000 <= stallMs) delay(pollMs)
                } finally {
                    // A blocking read only ends when its connection is closed.
                    withContext(NonCancellable) { runCatching { open.get()?.close() } }
                }
            }
            val content = sessions.useOwn { remote ->
                last.set(System.nanoTime())
                open.set(remote)
                caller.ensureActive()
                val scan = NasIndexScan(remote, binding, current, checkCancelled = {
                    caller.ensureActive()
                    last.set(System.nanoTime())
                })
                val file = (scan.hashFile(path) as? NasIndexResult.Done)?.value
                val size = file?.node?.size
                val modified = file?.node?.modifiedAt
                if (size == null || modified == null) null else OriginalContent(binding.scope, path, file.sha256, size, modified.toEpochMilli())
            }
            watchdog.cancel()
            content
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
