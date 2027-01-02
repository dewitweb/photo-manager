// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import java.util.concurrent.TimeUnit

/** Schedules the periodic backup and on-demand runs, respecting the Wi-Fi / charging settings. */
class BackupScheduler(private val workManager: WorkManager) {
    constructor(context: Context) : this(WorkManager.getInstance(context))

    /** (Re)schedules the periodic backup with the current settings; call after settings change. */
    fun schedulePeriodic(settings: NasSettings) {
        synchronized(lock) { enqueuePeriodic(settings) }
    }

    /**
     * Gives an already scheduled periodic backup the Wi-Fi / charging rules of [settings], e.g. after restored settings.
     * Never schedules or starts a backup: without an active periodic backup (none yet, or cancelled meanwhile) nothing
     * changes. UPDATE keeps its next run time. Blocking; fails when WorkManager cannot store the change.
     * Returns whether the periodic backup was changed.
     */
    fun refreshPeriodic(settings: NasSettings): Boolean = synchronized(lock) {
        val wanted = constraints(settings)
        val stale = workManager.getWorkInfosForUniqueWork(PERIODIC_WORK).get().any { !it.state.isFinished && it.constraints != wanted }
        if (stale) enqueuePeriodic(settings).result.get()
        stale
    }

    private fun enqueuePeriodic(settings: NasSettings): Operation {
        val request = PeriodicWorkRequestBuilder<BackupWorker>(PERIODIC_HOURS, TimeUnit.HOURS)
            .setConstraints(constraints(settings))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .addTag(TAG)
            .build()
        return workManager.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /** Starts a backup now (still waiting for Wi-Fi / charging when those are required). */
    fun runNow(settings: NasSettings) {
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(constraints(settings))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .addTag(TAG)
            .addTag(TAG_NOW)
            .build()
        workManager.enqueueUniqueWork(ONE_TIME_WORK, ExistingWorkPolicy.KEEP, request)
    }

    fun cancelAll() {
        synchronized(lock) {
            workManager.cancelUniqueWork(PERIODIC_WORK)
            workManager.cancelUniqueWork(ONE_TIME_WORK)
        }
    }

    companion object {
        const val PERIODIC_WORK = "backup-periodic"
        const val ONE_TIME_WORK = "backup-now"
        const val TAG = "backup"

        /** Marks on-demand runs, so the UI can show that one is waiting for its conditions. */
        const val TAG_NOW = "backup-now"
        private const val PERIODIC_HOURS = 1L
        private const val BACKOFF_MINUTES = 5L

        /** Scheduling, refreshing and cancelling the periodic backup one at a time, also from different screens. */
        private val lock = Any()

        /** Whether a backup runs, or an on-demand one waits for its conditions; a planned one always waits for its next time. */
        fun busy(works: List<WorkInfo>): Boolean =
            works.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED && TAG_NOW in it.tags }

        fun constraints(settings: NasSettings): Constraints = Constraints.Builder()
            .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresCharging(settings.chargingOnly)
            .setRequiresBatteryNotLow(true)
            .build()

        /**
         * Whether the Wi-Fi / charging rules of [settings] hold now. A backup checks this itself, as a run may have been
         * scheduled with older rules (e.g. before settings were restored).
         */
        fun conditionsMet(context: Context, settings: NasSettings): Boolean {
            if (settings.wifiOnly) {
                val connectivity = context.getSystemService(ConnectivityManager::class.java)
                val capabilities = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
                if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true) return false
            }
            return !settings.chargingOnly || context.getSystemService(BatteryManager::class.java)?.isCharging == true
        }
    }
}
