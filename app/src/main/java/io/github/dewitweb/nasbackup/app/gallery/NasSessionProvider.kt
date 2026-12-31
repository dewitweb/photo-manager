// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoteSession
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class NasNotConfiguredException : IllegalStateException("NAS connection is not configured")

/**
 * The gallery's shared NAS connection ([RemoteSession]) for the current settings; when the address, account or
 * host key changes, the old connection is closed and the next use connects with the new settings.
 */
class NasSessionProvider(
    private val settings: suspend () -> NasSettings,
    private val scope: CoroutineScope,
    private val connector: (List<SftpConfig>) -> (() -> RemoteFs),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** The longest time [useOwn] waits for its connection. */
    private val connectLimitMillis: Long = 120_000,
) {
    private val lock = Mutex()
    private var current: Pair<List<SftpConfig>, RemoteSession>? = null

    suspend fun <T> use(block: (RemoteFs) -> T): T = session().use(block)

    /**
     * Runs [block] once on its own new connection, never retried, so a remove in it is sent at most once. The SFTP library
     * limits the time of each request on a connection, but not of every step of making one: a connect that takes longer
     * than [connectLimitMillis] fails and is left behind. The connection is closed without waiting for it.
     */
    suspend fun <T> useOwn(block: suspend (RemoteFs) -> T): T {
        val s = settings()
        if (!s.canConnect) throw NasNotConfiguredException()
        val connect = connector(s.sftpConfigs())
        val connecting = scope.async(io) { runCatching(connect) }
        try {
            val connected = withTimeoutOrNull(connectLimitMillis) { connecting.await() }
                ?: throw RemoteFsException("The NAS did not answer the connect in time")
            val remote = connected.getOrThrow()
            return withContext(io) { block(remote) }
        } finally {
            scope.launch(io) { connecting.await().onSuccess { runCatching { it.close() } } }
        }
    }

    private suspend fun session(): RemoteSession {
        val s = settings()
        if (!s.canConnect) throw NasNotConfiguredException()
        val configs = s.sftpConfigs()
        return lock.withLock {
            current?.takeIf { it.first == configs }?.second ?: run {
                current?.second?.reset()
                RemoteSession(connector(configs), scope, io = io).also { current = configs to it }
            }
        }
    }
}
