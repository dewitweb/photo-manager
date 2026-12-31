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
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.dewitweb.nasbackup.app.NasBackupApp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.backup.BackupNotifications
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.delete.NasDeleteWorker
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Runs the waiting copies to the shared folder ([ShareRunner]) as a foreground (data sync) job. WorkManager starts it again
 * after the process died or the phone restarted; the queue itself is in the database. Like [NasDeleteWorker] it never asks
 * for a retry: when copies must wait it plans a later start ([ShareWakeWorker]) and ends, so a new approval never waits
 * behind a retry delay. A problem only the user can solve plans nothing; [ShareStarter] tells what starts it again.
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

        /** The run could not go on with the settings [refused]; null when a run ended without a problem for the user. */
        suspend fun needsUser(refused: NasSettings?)

        /** Queued NAS deletes found the NAS in use during the run and may go on now. */
        fun kickNasDeletes()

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

        override suspend fun needsUser(refused: NasSettings?) {
            if (refused == null) container.settings.clearShareNeedsUser() else container.settings.recordShareNeedsUser(System.currentTimeMillis(), refused)
        }

        override fun kickNasDeletes() = container.kickNasDeletes()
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
        try {
            deps.needsUser(run.refusedSettings)
        } catch (e: IOException) {
            Log.w(ShareRunner.TAG, "The result of a run is not recorded; it may be tried again too early", e)
        }
        // With settings the NAS refuses, a delete would only be one more failed login.
        if (run.wait != ShareWait.NEEDS_USER) deps.kickNasDeletes()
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

        /**
         * Makes sure that a run starts after this call, when a network ([unmetered]: Wi-Fi) is there: one that waits already
         * reads the queue when it starts, else one is queued behind the running one, if any. An
         * [explicit] start does not wait for a run that Android stopped and starts again only after a delay. Blocking.
         */
        fun enqueue(workManager: WorkManager, unmetered: Boolean, attempt: Int = 0, explicit: Boolean = false) {
            if (explicit) {
                val runs = workManager.getWorkInfosForUniqueWork(UNIQUE_WORK).get().filterNot { it.state.isFinished }
                if (runs.none { it.state == WorkInfo.State.RUNNING } && runs.any { it.runAttemptCount > 0 }) {
                    return replace(workManager, unmetered, attempt)
                }
            }
            if (unfinished(workManager, unmetered, attempt).none { it != WorkInfo.State.RUNNING }) append(workManager, unmetered, attempt)
        }

        /** Like [enqueue], unless a run is active; without [start] only the network of the unfinished runs is set. Blocking. */
        fun resume(workManager: WorkManager, unmetered: Boolean, start: Boolean = true) {
            if (unfinished(workManager, unmetered, 0).isEmpty() && start) append(workManager, unmetered, 0)
        }

        /**
         * Puts one new run in the place of all others. One that started meanwhile is cancelled too: its copy keeps waiting with
         * its part, and the new run starts copying only when the old one ended ([ShareRunner] runs once at a time).
         */
        internal fun replace(workManager: WorkManager, unmetered: Boolean, attempt: Int) {
            workManager.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.REPLACE, request(unmetered, attempt)).result.get()
        }

        private fun append(workManager: WorkManager, unmetered: Boolean, attempt: Int) {
            workManager.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request(unmetered, attempt)).result.get()
        }

        private fun request(unmetered: Boolean, attempt: Int, id: UUID = UUID.randomUUID()) = OneTimeWorkRequestBuilder<ShareWorker>()
            .setId(id)
            .setInputData(workDataOf(KEY_ATTEMPT to attempt))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network(unmetered)).build())
            .addTag(TAG)
            .build()

        private fun network(unmetered: Boolean) = if (unmetered) NetworkType.UNMETERED else NetworkType.CONNECTED

        /** The states of the runs that did not end; each gets the network of the settings of now. */
        private fun unfinished(workManager: WorkManager, unmetered: Boolean, attempt: Int): List<WorkInfo.State> =
            workManager.getWorkInfosForUniqueWork(UNIQUE_WORK).get().filter { info ->
                !info.state.isFinished &&
                    (info.constraints.requiredNetworkType == network(unmetered) || setNetwork(workManager, info.id, unmetered, attempt))
            }.map { it.state }

        /**
         * Changes the network the run [id] waits for; false when it ended meanwhile. The work is updated in place, not cancelled:
         * a run that is or starts copying goes on, and uses the new network only when Android stops it and starts it again.
         */
        internal fun setNetwork(workManager: WorkManager, id: UUID, unmetered: Boolean, attempt: Int): Boolean =
            workManager.updateWork(request(unmetered, attempt, id)).get() != WorkManager.UpdateResult.NOT_APPLIED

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
        (applicationContext as NasBackupApp).container.shareStarter.wake(inputData.getInt(ShareWorker.KEY_ATTEMPT, 0))
        return Result.success()
    }
}
