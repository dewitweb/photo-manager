// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** One file to back up and where it goes. */
data class BackupItem(val file: LocalFile, val plan: TargetPlan)

data class RetryPolicy(
    /** Attempts per file for transient NAS/network errors before giving up on that file in this run. */
    val maxAttemptsPerFile: Int = 3,
    /** Reconnect attempts after the connection was lost before the run stops as "NAS unreachable". */
    val maxReconnects: Int = 5,
    val initialBackoffMillis: Long = 2_000,
    val maxBackoffMillis: Long = 60_000,
) {
    init {
        require(maxAttemptsPerFile >= 1 && maxReconnects >= 0)
        require(initialBackoffMillis >= 0 && maxBackoffMillis >= initialBackoffMillis)
    }

    /** Exponential backoff for the [attempt]-th retry (1-based). */
    fun backoff(attempt: Int): Long {
        var value = initialBackoffMillis
        repeat(attempt - 1) { value = (value * 2).coerceAtMost(maxBackoffMillis) }
        return value.coerceAtMost(maxBackoffMillis)
    }
}

/** Why a run stopped before all items were processed. */
sealed interface StopReason {
    /** Wrong password, or the NAS host key is unknown/changed. Needs the user; retrying will not help. */
    data class NeedsUser(val error: RemoteFsException) : StopReason

    /** The NAS could not be reached (anymore). The remaining items should be retried later. */
    data class Unreachable(val error: RemoteFsException) : StopReason
}

data class BackupReport(
    val uploaded: List<Pair<BackupItem, UploadResult.Uploaded>>,
    val alreadyPresent: List<Pair<BackupItem, UploadResult.AlreadyPresent>>,
    val failed: List<Pair<BackupItem, Exception>>,
    /** Items not attempted because the run stopped early. */
    val notProcessed: List<BackupItem>,
    val stopReason: StopReason?,
) {
    val isComplete: Boolean get() = stopReason == null && failed.isEmpty()
}

/** Callbacks for UI/notifications. Called on the runner's thread; keep them fast. */
interface BackupListener {
    fun onItemStarted(item: BackupItem, index: Int, total: Int) {}
    fun onProgress(item: BackupItem, sent: Long, total: Long) {}
    fun onItemFinished(item: BackupItem, result: UploadResult) {}
    fun onItemFailed(item: BackupItem, error: Exception, willRetry: Boolean) {}

    /** The item was left out, before its first attempt or between two attempts; it did not fail. */
    fun onItemSkipped(item: BackupItem) {}
}

/**
 * Backs up a list of items over one (re)used connection:
 * - a failing file does not stop the others (local read errors are not retried);
 * - transient NAS/network errors reconnect with exponential backoff and retry the same file (resuming the upload);
 * - wrong password / host key problems stop the run immediately ([StopReason.NeedsUser]);
 * - cancelling the coroutine aborts the current upload; its partial data is kept for resume.
 *
 * Calls blocking I/O: run it on an I/O dispatcher.
 */
class BackupRunner(
    private val connect: () -> RemoteFs,
    private val engine: UploadEngine,
    private val retry: RetryPolicy = RetryPolicy(),
) {
    /**
     * [skip] is asked before each attempt starts, also after waiting for a connection: a skipped item is not uploaded and
     * not in the report. An upload that started is not stopped by it. When [skip] throws, the run ends with that error.
     */
    suspend fun run(
        items: List<BackupItem>,
        listener: BackupListener = object : BackupListener {},
        skip: suspend (BackupItem) -> Boolean = { false },
    ): BackupReport {
        val uploaded = mutableListOf<Pair<BackupItem, UploadResult.Uploaded>>()
        val present = mutableListOf<Pair<BackupItem, UploadResult.AlreadyPresent>>()
        val failed = mutableListOf<Pair<BackupItem, Exception>>()
        var connection: RemoteFs? = null
        var reconnects = 0
        val job = currentCoroutineContext()[Job]

        fun report(from: Int, reason: StopReason?) =
            BackupReport(uploaded, present, failed, items.drop(from), reason)

        try {
            items.forEachIndexed { index, item ->
                var started = false
                var attempt = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (skip(item)) {
                        listener.onItemSkipped(item)
                        break
                    }
                    if (!started) {
                        started = true
                        listener.onItemStarted(item, index, items.size)
                    }
                    val fs = connection
                    if (fs == null) {
                        try {
                            connection = connect()
                        } catch (e: RemoteFsException) {
                            if (needsUser(e)) return report(index, StopReason.NeedsUser(e))
                            if (reconnects >= retry.maxReconnects) return report(index, StopReason.Unreachable(e))
                            reconnects++
                            delay(retry.backoff(reconnects))
                        }
                        // Connecting can take long: ask again before the upload starts.
                        continue
                    }
                    attempt++
                    try {
                        val result = engine.upload(fs, item.file, item.plan) { sent, total ->
                            if (job?.isActive == false) throw CancellationException("Backup cancelled")
                            listener.onProgress(item, sent, total)
                        }
                        when (result) {
                            is UploadResult.Uploaded -> uploaded += item to result
                            is UploadResult.AlreadyPresent -> present += item to result
                        }
                        listener.onItemFinished(item, result)
                        reconnects = 0
                        break
                    } catch (e: LocalFileException) {
                        failed += item to e
                        listener.onItemFailed(item, e, willRetry = false)
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RemoteFsException) {
                        if (needsUser(e)) return report(index, StopReason.NeedsUser(e))
                        val willRetry = attempt < retry.maxAttemptsPerFile
                        listener.onItemFailed(item, e, willRetry)
                        // The connection may be broken; start fresh for the retry or the next file.
                        connection?.closeQuietly()
                        connection = null
                        if (!willRetry) {
                            failed += item to e
                            break
                        }
                        delay(retry.backoff(attempt))
                    } catch (e: Exception) {
                        // Unexpected error for this file (e.g. a library bug or an unusual path): record it and go on.
                        failed += item to e
                        listener.onItemFailed(item, e, willRetry = false)
                        connection?.closeQuietly()
                        connection = null
                        break
                    }
                }
            }
            return report(items.size, null)
        } finally {
            connection?.closeQuietly()
        }
    }

    private fun needsUser(e: RemoteFsException) =
        e is AuthenticationFailedException || e is UnknownHostKeyException || e is HostKeyMismatchException

    private fun RemoteFs.closeQuietly() {
        try {
            close()
        } catch (_: Exception) {
            // Closing a broken connection may fail; nothing to do.
        }
    }
}
