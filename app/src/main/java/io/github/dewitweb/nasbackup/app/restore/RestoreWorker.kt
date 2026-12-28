// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.WorkInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.dewitweb.nasbackup.app.NasBackupApp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.backup.BackupNotifications
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/**
 * What a restore request did: [queued] files were queued as one list ([workId], null when none), [alreadyQueued] were
 * in an unfinished list already and [onPhone] were left out because the phone has them.
 */
data class RestoreQueued(val queued: Int, val alreadyQueued: Int = 0, val onPhone: Int = 0, val workId: UUID? = null)

/**
 * Restores one list of NAS files ([RestoreQueue]) to the phone as a foreground (data sync) job.
 * Restores are chained one after another, so a restore never ends as failed (that would cancel the ones behind it):
 * problems are reported in its notification instead. Only an unreachable NAS is retried.
 * The summary is also its output ([lastSummary]), so the app shows it when notifications are off.
 */
class RestoreWorker(context: Context, params: WorkerParameters, private val deps: Dependencies) : CoroutineWorker(context, params) {
    constructor(context: Context, params: WorkerParameters) : this(context, params, ContainerDependencies(context))

    interface Dependencies {
        val queue: RestoreQueue

        suspend fun settings(): NasSettings

        /** Whether the user accepted the risk warning; waits until that is known. */
        suspend fun riskAccepted(): Boolean

        fun runner(settings: NasSettings): RestoreRunner

        /** Closed when the restore ends; null while an app update is being installed (see the container's gate). */
        fun tryEnterWork(): AutoCloseable?

        suspend fun startForeground(worker: CoroutineWorker, info: ForegroundInfo) = worker.setForeground(info)
    }

    private class ContainerDependencies(context: Context) : Dependencies {
        private val container = (context.applicationContext as NasBackupApp).container
        override val queue get() = container.restoreQueue

        override suspend fun settings() = container.settings.current()

        override suspend fun riskAccepted() = container.awaitRiskAccepted()

        override fun runner(settings: NasSettings) = container.restoreRunner(settings)

        override fun tryEnterWork(): AutoCloseable? = container.operations.tryEnter()
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(KEY_REQUEST) ?: return@withContext Result.success()
        val queue = deps.queue
        val paths = queue.load(id) ?: return@withContext Result.success()
        if (!deps.riskAccepted()) {
            // Nothing starts and the list stays; resumeAll queues it again once the warning is accepted in the app.
            Log.w(LOG_TAG, "Restore waits: the risk warning is not accepted")
            notify(
                BackupNotifications.ID_RESTORE_WAITING,
                BackupNotifications.restoreWaiting(applicationContext, applicationContext.getString(R.string.risk_consent_needed)),
            )
            return@withContext Result.success()
        }
        val settings = deps.settings()
        if (!settings.canConnect || settings.photoBaseDir.isBlank()) {
            queue.remove(id)
            return@withContext finished(applicationContext.getString(R.string.attention_not_configured))
        }
        // An app update is being installed and may stop the app: nothing is written; the list stays and the restore runs
        // later. The wait is counted apart, so it does not use up the attempts for an unreachable NAS.
        val ticket = deps.tryEnterWork() ?: return@withContext try {
            notify(
                BackupNotifications.ID_RESTORE_WAITING,
                BackupNotifications.restoreWaiting(applicationContext, applicationContext.getString(R.string.update_pending_work_waiting)),
            )
            queue.addUpdateWait(id)
            Result.retry()
        } catch (e: IOException) {
            // Without the count the next run could give up too early; the list stays for resumeAll when the app opens.
            Log.w(LOG_TAG, "Cannot count the wait for an app update", e)
            Result.success()
        }
        val attempt = (runAttemptCount - queue.updateWaits(id)).coerceAtLeast(0)
        ticket.use { restore(id, queue, paths, settings, attempt) }
    }

    private suspend fun restore(id: String, queue: RestoreQueue, paths: List<String>, settings: NasSettings, attempt: Int): Result {
        try {
            deps.startForeground(this@RestoreWorker, foregroundInfo(0, paths.size, null))
        } catch (_: IllegalStateException) {
            // Android 12+ refuses a foreground service started from the background (ForegroundServiceStartNotAllowedException).
            // Nothing was written to the phone yet; keep the list, retry later and let the user continue from the app.
            // After a few attempts stop retrying (so restores chained behind it can run); the list stays for resumeAll.
            notify(BackupNotifications.ID_RESTORE_WAITING, BackupNotifications.restoreWaiting(applicationContext))
            return if (attempt + 1 < MAX_ATTEMPTS) Result.retry() else Result.success()
        }
        var lastUpdate = 0L
        val report = deps.runner(settings).run(
            paths,
            progress = { done, total, name ->
                val now = System.currentTimeMillis()
                if (now - lastUpdate >= PROGRESS_INTERVAL_MS || done == total) {
                    lastUpdate = now
                    setProgressAsync(workDataOf(KEY_DONE to done, KEY_TOTAL to total))
                    try {
                        setForegroundAsync(foregroundInfo(done, total, name))
                    } catch (_: IllegalStateException) {
                        // Updating the notification is best effort; the restore itself continues.
                    }
                }
            },
            bytes = { _, _ -> if (isStopped) throw CancellationException("Restore stopped") },
        )
        val result = toResult(report, attempt)
        return if (result is Result.Retry) {
            queue.replace(id, report.notProcessed)
            result
        } else {
            queue.remove(id)
            finished(summaryText(applicationContext, report), report.restored)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0, 0, null)

    private fun foregroundInfo(done: Int, total: Int, name: String?) = ForegroundInfo(
        BackupNotifications.ID_RESTORE_PROGRESS,
        BackupNotifications.progress(
            applicationContext, done, total, name, R.string.restore_running, android.R.drawable.stat_sys_download,
        ),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    /** Reports [text] in a notification and as the output, which stays small (a short text, a time and a count). */
    private fun finished(text: String, restored: Int = 0): Result {
        notify(BackupNotifications.ID_RESTORE_DONE, BackupNotifications.restoreFinished(applicationContext, text))
        return Result.success(workDataOf(KEY_SUMMARY to text, KEY_FINISHED_AT to System.currentTimeMillis(), KEY_RESTORED to restored))
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun notify(id: Int, notification: android.app.Notification) {
        val manager = NotificationManagerCompat.from(applicationContext)
        if (manager.areNotificationsEnabled()) manager.notify(id, notification)
    }

    companion object {
        const val TAG = "restore"
        const val KEY_REQUEST = "request"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        // Output keys; WorkManager merges them into the input of the restore chained behind, so never KEY_REQUEST.
        const val KEY_SUMMARY = "summary"
        const val KEY_FINISHED_AT = "finishedAt"

        /** How many files this restore put back on the phone; only in the output of a restore that finished. */
        const val KEY_RESTORED = "restored"
        const val UNIQUE_WORK = "restore"
        private const val PROGRESS_INTERVAL_MS = 1_000L
        private const val LOG_TAG = "NasBackupRestore"
        private const val REQUEST_TAG_PREFIX = "restore-request:"
        private const val MAX_ATTEMPTS = 5
        private const val BACKOFF_MINUTES = 1L

        /**
         * Queues the restore of list [requestId]; restores run one after another. Waits until WorkManager stored it,
         * so a failure is thrown here. Returns the work id. Blocking; call on an I/O dispatcher.
         */
        fun enqueue(workManager: WorkManager, requestId: String): UUID {
            val request = OneTimeWorkRequestBuilder<RestoreWorker>()
                .setInputData(workDataOf(KEY_REQUEST to requestId))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
                .addTag(TAG)
                .addTag(REQUEST_TAG_PREFIX + requestId)
                .build()
            workManager.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request).result.get()
            return request.id
        }

        /** Makes saving plus queuing a new list atomic with respect to [resumeAll], so no list is queued twice. */
        private val queueLock = Mutex()

        /**
         * Saves [paths] as a new list in [queue] and queues its restore. Kept lists without unfinished work (e.g. one that
         * gave up because it could not start in the background) are queued again first, so every list is active; paths in
         * a list are then left out, so a file is never queued twice. When none is left nothing new is queued. When queuing
         * the new list fails it is removed again, so a retry by the user does not restore the files twice.
         * Blocking I/O; call on an I/O dispatcher.
         */
        suspend fun start(
            workManager: WorkManager,
            queue: RestoreQueue,
            paths: List<String>,
            queueWork: (WorkManager, String) -> UUID = ::enqueue,
        ): RestoreQueued = queueLock.withLock {
            resumeInactive(workManager, queue, queueWork)
            val asked = paths.distinct()
            val waiting = queue.allPaths()
            val fresh = asked.filterNot(waiting::contains)
            if (fresh.isEmpty()) return@withLock RestoreQueued(queued = 0, alreadyQueued = asked.size, workId = null)
            val id = queue.add(fresh)
            val workId = try {
                queueWork(workManager, id)
            } catch (e: Exception) {
                queue.remove(id)
                throw e
            }
            RestoreQueued(queued = fresh.size, alreadyQueued = asked.size - fresh.size, workId = workId)
        }

        internal suspend fun startGuarded(
            workManager: WorkManager,
            queue: RestoreQueue,
            path: String,
            reserve: suspend () -> String?,
        ): RestoreQueued? = queueLock.withLock {
            if (path in queue.allPaths()) return@withLock RestoreQueued(queued = 0, alreadyQueued = 1)
            val id = reserve() ?: return@withLock null
            val workId = try {
                resumeInactive(workManager, queue, ::enqueue, except = id)
                enqueue(workManager, id)
            } catch (e: Exception) {
                queue.remove(id)
                throw e
            }
            RestoreQueued(queued = 1, workId = workId)
        }

        /**
         * Queues every list left in [queue] that has no unfinished work, e.g. one that gave up because it could not start
         * in the background. Called each time the app comes to the foreground; running and waiting restores are left alone,
         * so calling it again queues nothing twice. Blocking I/O; call on an I/O dispatcher.
         */
        suspend fun resumeAll(
            workManager: WorkManager,
            queue: RestoreQueue,
            queueWork: (WorkManager, String) -> UUID = ::enqueue,
        ): List<UUID> = queueLock.withLock { resumeInactive(workManager, queue, queueWork) }

        /** Call with [queueLock] held. */
        private fun resumeInactive(
            workManager: WorkManager, queue: RestoreQueue, queueWork: (WorkManager, String) -> UUID, except: String? = null,
        ): List<UUID> {
            val active = activeRequests(workManager.getWorkInfosForUniqueWork(UNIQUE_WORK).get())
            return queue.ids().filter { it != except && it !in active }.map { queueWork(workManager, it) }
        }

        /** Ids of the lists whose restore is running or waiting to run (not finished) among [infos]. */
        fun activeRequests(infos: List<WorkInfo>): Set<String> = infos
            .filterNot { it.state.isFinished }
            .flatMap { it.tags }
            .filter { it.startsWith(REQUEST_TAG_PREFIX) }
            .mapTo(HashSet()) { it.removePrefix(REQUEST_TAG_PREFIX) }

        /** Unreachable NAS: retry the files left a few times; otherwise done (problems are in the summary notification). */
        fun toResult(report: RestoreReport, attempt: Int): Result {
            val stop = report.stoppedBy ?: return Result.success()
            return if (!needsUser(stop) && attempt + 1 < MAX_ATTEMPTS) Result.retry() else Result.success()
        }

        /** The summary of the restore that finished last among [infos], or null when none has one. */
        fun lastSummary(infos: List<WorkInfo>): RestoreSummary? = infos
            .filter { it.state == WorkInfo.State.SUCCEEDED }
            .mapNotNull { info ->
                val text = info.outputData.getString(KEY_SUMMARY) ?: return@mapNotNull null
                RestoreSummary(text, info.outputData.getLong(KEY_FINISHED_AT, 0))
            }
            .maxByOrNull { it.finishedAt }

        fun summaryText(context: Context, report: RestoreReport): String {
            val counts = context.getString(
                R.string.restore_finished,
                report.restored,
                report.alreadyOnPhone,
                report.failed.size + report.notProcessed.size,
            )
            val stop = report.stoppedBy ?: return counts
            val reason = context.getString(if (needsUser(stop)) R.string.status_verify_needs_user else R.string.status_verify_unreachable)
            return "$reason $counts"
        }

        private fun needsUser(e: Exception) =
            e is AuthenticationFailedException || e is UnknownHostKeyException || e is HostKeyMismatchException
    }
}
