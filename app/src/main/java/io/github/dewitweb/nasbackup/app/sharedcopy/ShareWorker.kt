// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationManagerCompat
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
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.delete.NasDeleteWorker
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Runs the waiting copies to the shared folder ([ShareRunner]) as a foreground (data sync) job. WorkManager starts it again
 * after the process died or the phone restarted; the queue itself is in the database. Like [NasDeleteWorker] it never asks
 * for a retry: when copies must wait it plans a later start ([ShareWakeWorker]) and ends, so a new approval never waits
 * behind a retry delay. A problem only the user can solve plans nothing: opening the app or a new approval starts it again.
 */
class ShareWorker(context: Context, params: WorkerParameters, private val deps: Dependencies) : CoroutineWorker(context, params) {
    constructor(context: Context, params: WorkerParameters) : this(context, params, ContainerDependencies(context))

    interface Dependencies {
        suspend fun hasWork(): Boolean

        /** Whether the user accepted the risk warning; waits until that is known. */
        suspend fun riskAccepted(): Boolean

        /** The settings allow the NAS only on Wi-Fi and the phone has no unmetered network now. */
        suspend fun needsWifi(): Boolean

        /** Closed when the run ends; null while an app update is being installed. */
        fun tryEnterWork(): AutoCloseable?

        fun runner(): ShareRunner

        /** Plans the next start after a delay for the [attempt]th wait in a row. */
        fun later(attempt: Int)

        /** Why the copies wait now, for the screens; null when nothing waits. */
        fun waiting(reason: ShareWait?)

        suspend fun startForeground(worker: CoroutineWorker, info: ForegroundInfo) = worker.setForeground(info)
    }

    private class ContainerDependencies(private val context: Context) : Dependencies {
        private val container = (context.applicationContext as NasBackupApp).container

        override suspend fun hasWork() = container.database.sharedCopies().nextPending() != null

        override suspend fun riskAccepted() = container.awaitRiskAccepted()

        override suspend fun needsWifi() =
            !BackupScheduler.conditionsMet(context, container.settings.current().copy(chargingOnly = false))

        override fun tryEnterWork(): AutoCloseable? = container.operations.tryEnter()

        override fun runner() = container.shareRunner()

        override fun later(attempt: Int) = later(WorkManager.getInstance(context), attempt)

        override fun waiting(reason: ShareWait?) {
            container.sharedCopies.wait.value = reason
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val attempt = inputData.getInt(KEY_ATTEMPT, 0)
        try {
            if (!deps.hasWork()) {
                deps.waiting(null)
                return@withContext Result.success()
            }
            if (!deps.riskAccepted()) {
                deps.waiting(ShareWait.NEEDS_USER)
                showResult(applicationContext.getString(R.string.risk_consent_needed))
                return@withContext Result.success()
            }
            if (deps.needsWifi()) return@withContext waitLater(ShareWait.NEEDS_WIFI, attempt + 1)
            // An app update may stop the app: nothing is written until it is done.
            val ticket = deps.tryEnterWork() ?: return@withContext waitLater(ShareWait.UPDATE_PENDING, attempt + 1)
            ticket.use { copyAll(attempt) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(ShareRunner.TAG, "Shared copies stopped", e)
            waitLater(ShareWait.LATER, attempt + 1)
        }
    }

    private suspend fun copyAll(attempt: Int): Result {
        try {
            deps.startForeground(this, foregroundInfo(ShareRunProgress(0, 0, null)))
        } catch (e: IllegalStateException) {
            if (e is CancellationException) throw e
            // Android does not allow a foreground job now (app in the background): tried again later.
            Log.w(ShareRunner.TAG, "Shared copies cannot start in the background now", e)
            return waitLater(ShareWait.LATER, attempt + 1)
        }
        val run = deps.runner().run { progress ->
            deps.waiting(progress.wait)
            setProgressAsync(workDataOf(KEY_DONE to progress.done, KEY_TOTAL to progress.total))
            try {
                setForegroundAsync(foregroundInfo(progress))
            } catch (_: IllegalStateException) {
                // Updating the notification is best effort; the copy itself goes on.
            }
        }
        if (run.ended > 0 || run.wait == ShareWait.NEEDS_USER) showResult(resultText(applicationContext, run))
        return when (run.wait) {
            null -> {
                deps.waiting(null)
                Result.success()
            }
            ShareWait.NEEDS_USER -> {
                deps.waiting(ShareWait.NEEDS_USER)
                Result.success()
            }
            // The NAS was there in this run, so the delays start from the beginning.
            else -> waitLater(run.wait, if (run.shared > 0) 1 else attempt + 1)
        }
    }

    private fun waitLater(reason: ShareWait, attempt: Int): Result {
        deps.waiting(reason)
        deps.later(attempt)
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(ShareRunProgress(0, 0, null))

    private fun foregroundInfo(progress: ShareRunProgress): ForegroundInfo {
        val text = if (progress.wait == ShareWait.NAS_BUSY) applicationContext.getString(R.string.shared_copy_waiting_backup) else progress.name
        return ForegroundInfo(
            BackupNotifications.ID_SHARED_COPY_PROGRESS,
            BackupNotifications.progress(applicationContext, progress.done, progress.total, text, R.string.shared_copy_title),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun showResult(text: String) {
        val manager = NotificationManagerCompat.from(applicationContext)
        if (manager.areNotificationsEnabled()) {
            manager.notify(BackupNotifications.ID_SHARED_COPY_RESULT, BackupNotifications.sharedCopyResult(applicationContext, text))
        }
    }

    companion object {
        const val TAG = "shared-copy"
        const val KEY_ATTEMPT = "attempt"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val UNIQUE_WORK = "shared-copy"
        const val UNIQUE_LATER = "shared-copy-later"

        /** Queues one run behind the running one, if any; it starts when a network ([unmetered]: Wi-Fi) is there. Blocking. */
        fun enqueue(workManager: WorkManager, unmetered: Boolean, attempt: Int = 0) {
            val network = if (unmetered) NetworkType.UNMETERED else NetworkType.CONNECTED
            val request = OneTimeWorkRequestBuilder<ShareWorker>()
                .setInputData(workDataOf(KEY_ATTEMPT to attempt))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .addTag(TAG)
                .build()
            workManager.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request).result.get()
        }

        /** Like [enqueue], unless a run is active or waits for its network already. Blocking. */
        fun resume(workManager: WorkManager, unmetered: Boolean) {
            if (workManager.getWorkInfosForUniqueWork(UNIQUE_WORK).get().all { it.state.isFinished }) enqueue(workManager, unmetered)
        }

        /** Plans one later start; a newer plan replaces it. The delays are those of the queued NAS deletes. */
        fun later(workManager: WorkManager, attempt: Int) {
            val request = OneTimeWorkRequestBuilder<ShareWakeWorker>()
                .setInputData(workDataOf(KEY_ATTEMPT to attempt))
                .setInitialDelay(NasDeleteWorker.delayMinutes(attempt), TimeUnit.MINUTES)
                .addTag(TAG)
                .build()
            workManager.enqueueUniqueWork(UNIQUE_LATER, ExistingWorkPolicy.REPLACE, request).result.get()
        }

        fun resultText(context: Context, run: ShareRun): String {
            val reason = when {
                run.wait == ShareWait.NEEDS_USER -> when (run.needsUser) {
                    is AuthenticationFailedException -> R.string.attention_wrong_password
                    is UnknownHostKeyException -> R.string.attention_unknown_host_key
                    is HostKeyMismatchException -> R.string.status_verify_needs_user
                    else -> R.string.attention_not_configured
                }
                else -> run.firstProblem?.text
            }
            val counts = context.getString(R.string.shared_copy_result, run.shared, run.failed, run.waiting)
            return if (reason == null) counts else "$counts ${context.getString(reason)}"
        }
    }
}

/** Starts a planned later run of the waiting shared copies; it does nothing else. */
class ShareWakeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        (applicationContext as NasBackupApp).container.startSharedCopies(inputData.getInt(ShareWorker.KEY_ATTEMPT, 0))
        return Result.success()
    }
}
