// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * One NAS connection shared by short operations (browsing, thumbnails), so not every request pays for an SSH
 * handshake. Operations run one at a time. A reused connection that turns out to be broken is replaced once;
 * the connection is closed after [idleTimeoutMillis] without use. Long transfers (e.g. video streaming) should
 * use their own connection instead of holding this one.
 */
class RemoteSession(
    private val connect: () -> RemoteFs,
    private val scope: CoroutineScope,
    private val idleTimeoutMillis: Long = 60_000,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()
    private var remote: RemoteFs? = null
    private var idleClose: Job? = null

    /** Runs blocking [block] with the shared connection; don't let anything opened in it escape the block. */
    suspend fun <T> use(block: (RemoteFs) -> T): T = mutex.withLock {
        idleClose?.cancel()
        try {
            withContext(io) { runReconnecting(block) }
        } finally {
            idleClose = scope.launch {
                delay(idleTimeoutMillis)
                mutex.withLock { closeConnection() }
            }
        }
    }

    /** Closes the connection now, e.g. after the settings changed. The next [use] connects again. */
    suspend fun reset() = mutex.withLock {
        idleClose?.cancel()
        closeConnection()
    }

    private fun <T> runReconnecting(block: (RemoteFs) -> T): T {
        val existing = remote
        if (existing != null) {
            try {
                return block(existing)
            } catch (e: IOException) {
                if (e is AuthenticationFailedException || e is UnknownHostKeyException || e is HostKeyMismatchException) throw e
                // A file-level error (e.g. no such file) on a healthy connection must not trigger a reconnect and retry.
                if (runCatching { existing.stat("/") }.isSuccess) throw e
                closeConnection()
            }
        }
        val fresh = connect().also { remote = it }
        return block(fresh)
    }

    private fun closeConnection() {
        remote?.let { runCatching { it.close() } }
        remote = null
    }
}
