// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import android.annotation.SuppressLint
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.dewitweb.nasbackup.app.NasBackupApp
import io.github.dewitweb.nasbackup.app.backup.BackupNotifications
import java.util.concurrent.TimeUnit

/**
 * Daily check for a newer release. It only reads release information from GitHub, saves it and notifies once per new
 * version; it never downloads or installs. Nothing happens before the risk warning is accepted or when the user turned
 * the daily check off.
 */
class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as NasBackupApp).container
        if (!container.awaitRiskAccepted()) return Result.success()
        val release = container.updates.backgroundCheck() ?: return Result.success()
        notify(release)
        return Result.success()
    }

    @SuppressLint("MissingPermission")
    private fun notify(release: ReleaseInfo) {
        val manager = NotificationManagerCompat.from(applicationContext)
        if (manager.areNotificationsEnabled()) {
            manager.notify(BackupNotifications.ID_UPDATE, BackupNotifications.updateAvailable(applicationContext, release.versionName))
        }
    }

    companion object {
        const val UNIQUE_WORK = "update-check"

        /** Schedules the daily check when [enabled], otherwise removes it. */
        fun schedule(workManager: WorkManager, enabled: Boolean) {
            if (!enabled) {
                workManager.cancelUniqueWork(UNIQUE_WORK)
                return
            }
            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            workManager.enqueueUniquePeriodicWork(UNIQUE_WORK, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
