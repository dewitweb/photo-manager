// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Runs the queued NAS deletes ([NasDeleteRunner]) as a foreground (data sync) job. It never asks WorkManager for a retry:
 * when a delete must wait (no NAS, busy, too slow) it plans a later start ([NasDeleteWakeWorker]) and ends. A new start
 * while one runs is queued behind it, so it never waits behind a retry delay and never interrupts a remove.
 */
class NasDeleteWorker(context: Context, params: WorkerParameters, private val deps: Dependencies) : CoroutineWorker(context, params) {
    constructor(context: Context, params: WorkerParameters) : this(context, params, ContainerDependencies(context))

    interface Dependencies {
        /** Whether the user accepted the risk warning; waits until that is known. */
        suspend fun riskAccepted(): Boolean

        /** Gives back claims of a process that died; true when a delete can run. */
        suspend fun hasWork(): Boolean

        /** The settings allow the NAS only on Wi-Fi and the phone has no unmetered network now. */
        suspend fun needsWifi(): Boolean

        fun runner(): NasDeleteRunner

        /** Plans the next start after a delay for the [attempt]th wait in a row. */
        fun later(attempt: Int)

        /** Why the deletes wait now, for the screens; null when nothing waits. */
        fun waiting(reason: WaitReason?)

        suspend fun startForeground(worker: CoroutineWorker, info: ForegroundInfo) = worker.setForeground(info)
    }

    private class ContainerDependencies(private val context: Context) : Dependencies {
        private val container = (context.applicationContext as NasBackupApp).container

        override suspend fun riskAccepted() = container.awaitRiskAccepted()

        override suspend fun hasWork() = container.nasDeletes.recover()

        override suspend fun needsWifi(): Boolean {
            val settings = container.settings.current()
            return settings.wifiOnly && !BackupScheduler.conditionsMet(context, settings.copy(chargingOnly = false))
        }

        override fun runner() = container.nasDeleteRunner()

        override fun later(attempt: Int) = container.nasDeletesLater(attempt)

        override fun waiting(reason: WaitReason?) {
            container.nasDeleteWait.value = reason
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val attempt = inputData.getInt(KEY_ATTEMPT, 0)
        try {
            if (!deps.riskAccepted() || !deps.hasWork()) {
                deps.waiting(null)
                return@withContext Result.success()
            }
            if (deps.needsWifi()) return@withContext waitLater(WaitReason.NEEDS_WIFI, attempt)
            try {
                deps.startForeground(this@NasDeleteWorker, foregroundInfo(null))
            } catch (e: IllegalStateException) {
                // Android does not allow a foreground job now (app in the background): tried again later.
                Log.w(NasDeleteRunner.TAG, "Queued NAS deletes cannot start in the background now", e)
                return@withContext waitLater(WaitReason.BUSY, attempt)
            }
            var shown = 0L
            val run = deps.runner().run { name, _, _ ->
                val now = System.currentTimeMillis()
                if (now - shown >= PROGRESS_INTERVAL_MS) {
                    shown = now
                    try {
                        setForegroundAsync(foregroundInfo(name))
                    } catch (_: IllegalStateException) {
                        // Best effort; the delete itself goes on.
                    }
                }
            }
            if (run.wait != null) return@withContext waitLater(run.wait, attempt)
            deps.waiting(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(NasDeleteRunner.TAG, "Queued NAS deletes stopped", e)
            return@withContext waitLater(WaitReason.BACKOFF, attempt)
        }
        Result.success()
    }

    private fun waitLater(reason: WaitReason, attempt: Int): Result {
        deps.waiting(reason)
        deps.later(attempt + 1)
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(null)

    private fun foregroundInfo(name: String?) = ForegroundInfo(
        BackupNotifications.ID_NAS_DELETE,
        BackupNotifications.progress(
            applicationContext, 0, 0, name ?: applicationContext.getString(R.string.nas_delete_running),
            R.string.nas_delete_running, android.R.drawable.ic_menu_delete,
        ),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    companion object {
        const val TAG = "nas-delete"
        const val KEY_ATTEMPT = "attempt"
        private const val UNIQUE_WORK = "nas-delete"
        private const val UNIQUE_LATER = "nas-delete-later"
        private const val PROGRESS_INTERVAL_MS = 1_000L
        private const val FIRST_DELAY_MINUTES = 15L
        private const val MAX_DELAY_MINUTES = 360L

        /**
         * Queues one run behind the running one, if any ([ExistingWorkPolicy.APPEND_OR_REPLACE]); it starts when a
         * network ([unmetered]: Wi-Fi) is there.
         */
        fun enqueue(workManager: WorkManager, unmetered: Boolean, attempt: Int = 0) {
            val network = if (unmetered) NetworkType.UNMETERED else NetworkType.CONNECTED
            val request = OneTimeWorkRequestBuilder<NasDeleteWorker>()
                .setInputData(workDataOf(KEY_ATTEMPT to attempt))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .addTag(TAG)
                .build()
            workManager.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        /** Whether a run is going on or queued; not one that is only planned for later ([later]). */
        fun active(workManager: WorkManager): Flow<Boolean> =
            workManager.getWorkInfosForUniqueWorkFlow(UNIQUE_WORK).map { works -> works.any { !it.state.isFinished } }

        /** Plans one later start; a newer plan replaces it. It only queues a run, so it never touches a running one. */
        fun later(workManager: WorkManager, attempt: Int) {
            val request = OneTimeWorkRequestBuilder<NasDeleteWakeWorker>()
                .setInputData(workDataOf(KEY_ATTEMPT to attempt))
                .setInitialDelay(delayMinutes(attempt), TimeUnit.MINUTES)
                .addTag(TAG)
                .build()
            workManager.enqueueUniqueWork(UNIQUE_LATER, ExistingWorkPolicy.REPLACE, request)
        }

        /** 15 minutes, doubled for each wait in a row, at most 6 hours. */
        fun delayMinutes(attempt: Int): Long = (FIRST_DELAY_MINUTES shl (attempt - 1).coerceIn(0, 5)).coerceAtMost(MAX_DELAY_MINUTES)
    }
}

/** Starts a planned later run of the queued NAS deletes; it does nothing else. */
class NasDeleteWakeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        (applicationContext as NasBackupApp).container.queueNasDeletes(inputData.getInt(NasDeleteWorker.KEY_ATTEMPT, 0))
        return Result.success()
    }
}
