// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteSession
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
) {
    private val lock = Mutex()
    private var current: Pair<List<SftpConfig>, RemoteSession>? = null

    suspend fun <T> use(block: (RemoteFs) -> T): T = session().use(block)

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
