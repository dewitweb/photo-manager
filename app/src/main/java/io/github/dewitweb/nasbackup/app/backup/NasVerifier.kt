// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import io.github.dewitweb.nasbackup.app.data.BackupFileDao
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

sealed interface VerifyResult {
    /** [missing] of the [checked] backed-up files were no longer on the NAS and are pending again. */
    data class Checked(val checked: Int, val missing: Int) : VerifyResult
    data object Unreachable : VerifyResult

    /** Wrong password or unknown/changed host key: fix it in the settings. */
    data object NeedsUser : VerifyResult
}

/**
 * Checks on request that files recorded as backed up are still on the NAS (e.g. after deleting them there),
 * listing each NAS folder once. Missing files become pending so the next backup uploads them again.
 */
class NasVerifier(
    private val dao: BackupFileDao,
    private val connector: (List<SftpConfig>) -> (() -> RemoteFs),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun verify(settings: NasSettings): VerifyResult = withContext(io) {
        val done = dao.allDone()
        try {
            val missing = connector(settings.sftpConfigs())().use { remote ->
                done.groupBy { RemotePaths.parent(it.remotePath!!) }.flatMap { (dir, files) ->
                    val present = if (remote.stat(dir)?.isDirectory == true) {
                        remote.list(dir).filterNot { it.isDirectory }.mapTo(HashSet()) { it.name }
                    } else {
                        emptySet()
                    }
                    files.filter { it.remotePath!!.substringAfterLast('/') !in present }
                }
            }
            missing.forEach { dao.markPending(it.key) }
            VerifyResult.Checked(done.size, missing.size)
        } catch (_: AuthenticationFailedException) {
            VerifyResult.NeedsUser
        } catch (_: UnknownHostKeyException) {
            VerifyResult.NeedsUser
        } catch (_: HostKeyMismatchException) {
            VerifyResult.NeedsUser
        } catch (_: IOException) {
            VerifyResult.Unreachable
        }
    }
}
