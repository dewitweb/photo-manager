// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/** Result of restoring a list of NAS files; [stoppedBy] is set when the NAS could not be used and [notProcessed] are left. */
data class RestoreReport(
    val restored: Int,
    val alreadyOnPhone: Int,
    val failed: List<String>,
    val notProcessed: List<String> = emptyList(),
    val stoppedBy: Exception? = null,
)

/**
 * Restores NAS files one by one over one connection. A failing file is reported and the rest continues;
 * when the connection itself is lost it reconnects, and stops (leaving [RestoreReport.notProcessed]) when that fails.
 * Blocking; run on an I/O thread.
 */
class RestoreRunner(
    private val connect: () -> RemoteFs,
    private val restorer: PhoneRestorer,
    private val maxReconnects: Int = 3,
    /** Called with each NAS path that is now confirmed on the phone (restored or already there). */
    private val onRestored: suspend (path: String) -> Unit = {},
) {
    suspend fun run(
        paths: List<String>,
        progress: (done: Int, total: Int, name: String?) -> Unit = { _, _, _ -> },
        bytes: (received: Long, total: Long) -> Unit = { _, _ -> },
    ): RestoreReport {
        var restored = 0
        var alreadyOnPhone = 0
        val failed = mutableListOf<String>()
        var remote: RemoteFs? = null
        fun stop(index: Int, e: Exception) = RestoreReport(restored, alreadyOnPhone, failed, paths.drop(index), e)

        try {
            for ((index, path) in paths.withIndex()) {
                progress(index, paths.size, path.substringAfterLast('/'))
                var reconnects = 0
                while (true) {
                    val fs = remote ?: try {
                        connect().also { remote = it }
                    } catch (e: IOException) {
                        return stop(index, e)
                    }
                    try {
                        when (restorer.restore(fs, path, bytes)) {
                            RestoreOutcome.RESTORED -> restored++
                            RestoreOutcome.ALREADY_ON_PHONE -> alreadyOnPhone++
                        }
                        onRestored(path)
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (e is IOException && !isAlive(fs)) {
                            runCatching { fs.close() }
                            remote = null
                            if (++reconnects > maxReconnects) return stop(index, e)
                            continue
                        }
                        failed += path
                        break
                    }
                }
            }
        } finally {
            runCatching { remote?.close() }
        }
        progress(paths.size, paths.size, null)
        return RestoreReport(restored, alreadyOnPhone, failed)
    }

    private fun isAlive(fs: RemoteFs) = runCatching { fs.stat("/") }.isSuccess
}
