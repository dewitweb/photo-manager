package io.github.dewitweb.nasbackup.app.restore

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.dewitweb.nasbackup.app.NasBackupApp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.backup.BackupNotifications
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** Restores one list of NAS files ([RestoreQueue]) to the phone as a foreground (data sync) job. */
class RestoreWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val container get() = (applicationContext as NasBackupApp).container

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(KEY_REQUEST) ?: return@withContext Result.failure()
        val queue = container.restoreQueue
        val paths = queue.load(id) ?: return@withContext Result.success()
        val settings = container.settings.current()
        if (!settings.canConnect || settings.photoBaseDir.isBlank()) {
            queue.remove(id)
            notifyFinished(applicationContext.getString(R.string.attention_not_configured))
            return@withContext Result.failure()
        }
        setForeground(foregroundInfo(0, paths.size, null))
        var lastUpdate = 0L
        val report = container.restoreRunner(settings).run(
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
        val result = toResult(report, runAttemptCount)
        if (result is Result.Retry) {
            queue.replace(id, report.notProcessed)
        } else {
            queue.remove(id)
            notifyFinished(summaryText(applicationContext, report))
        }
        result
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0, 0, null)

    private fun foregroundInfo(done: Int, total: Int, name: String?) = ForegroundInfo(
        BackupNotifications.ID_RESTORE_PROGRESS,
        BackupNotifications.progress(
            applicationContext, done, total, name, R.string.restore_running, android.R.drawable.stat_sys_download,
        ),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    @android.annotation.SuppressLint("MissingPermission")
    private fun notifyFinished(text: String) {
        val manager = NotificationManagerCompat.from(applicationContext)
        if (manager.areNotificationsEnabled()) {
            manager.notify(BackupNotifications.ID_RESTORE_DONE, BackupNotifications.restoreFinished(applicationContext, text))
        }
    }

    companion object {
        const val TAG = "restore"
        const val KEY_REQUEST = "request"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        private const val UNIQUE_WORK = "restore"
        private const val PROGRESS_INTERVAL_MS = 1_000L
        private const val MAX_ATTEMPTS = 5
        private const val BACKOFF_MINUTES = 1L

        /** Queues the restore of list [requestId]; restores run one after another. */
        fun enqueue(workManager: WorkManager, requestId: String) {
            val request = OneTimeWorkRequestBuilder<RestoreWorker>()
                .setInputData(workDataOf(KEY_REQUEST to requestId))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
                .addTag(TAG)
                .build()
            workManager.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        /** Unreachable NAS: retry the files left a few times; problems needing the user: stop; otherwise success. */
        fun toResult(report: RestoreReport, attempt: Int): Result {
            val stop = report.stoppedBy ?: return Result.success()
            return when {
                needsUser(stop) -> Result.failure()
                attempt + 1 < MAX_ATTEMPTS -> Result.retry()
                else -> Result.failure()
            }
        }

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
