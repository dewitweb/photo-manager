// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import java.util.concurrent.TimeUnit

/** Schedules the periodic backup and on-demand runs, respecting the Wi-Fi / charging settings. */
class BackupScheduler(private val workManager: WorkManager) {
    constructor(context: Context) : this(WorkManager.getInstance(context))

    /** (Re)schedules the periodic backup with the current settings; call after settings change. */
    fun schedulePeriodic(settings: NasSettings) {
        val request = PeriodicWorkRequestBuilder<BackupWorker>(PERIODIC_HOURS, TimeUnit.HOURS)
            .setConstraints(constraints(settings))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .addTag(TAG)
            .build()
        workManager.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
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
        workManager.cancelUniqueWork(PERIODIC_WORK)
        workManager.cancelUniqueWork(ONE_TIME_WORK)
    }

    companion object {
        const val PERIODIC_WORK = "backup-periodic"
        const val ONE_TIME_WORK = "backup-now"
        const val TAG = "backup"

        /** Marks on-demand runs, so the UI can show that one is waiting for its conditions. */
        const val TAG_NOW = "backup-now"
        private const val PERIODIC_HOURS = 1L
        private const val BACKOFF_MINUTES = 5L

        fun constraints(settings: NasSettings): Constraints = Constraints.Builder()
            .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresCharging(settings.chargingOnly)
            .setRequiresBatteryNotLow(true)
            .build()
    }
}
