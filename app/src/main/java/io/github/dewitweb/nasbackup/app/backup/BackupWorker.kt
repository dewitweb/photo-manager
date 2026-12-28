// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.dewitweb.nasbackup.app.NasBackupApp
import io.github.dewitweb.nasbackup.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Runs one backup as a foreground (data sync) job and maps the outcome to a WorkManager result. */
class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val container get() = (applicationContext as NasBackupApp).container

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        setForeground(foregroundInfo(0, 0, null))
        val settings = container.settings.current()
        var lastUpdate = 0L
        val outcome = container.backupCoordinator().run(settings) { done, total, name, _, _ ->
            val now = System.currentTimeMillis()
            if (now - lastUpdate >= PROGRESS_INTERVAL_MS || done == total) {
                lastUpdate = now
                setProgressAsync(workDataOf(KEY_DONE to done, KEY_TOTAL to total))
                try {
                    setForegroundAsync(foregroundInfo(done, total, name))
                } catch (_: IllegalStateException) {
                    // Updating the notification is best effort; the backup itself continues.
                }
            }
        }
        // Looks for NAS copies removed by another app; it only records them, nothing is uploaded without the user's consent.
        if (outcome is BackupOutcome.Finished) container.nasVerifier().verify(settings)
        attentionText(applicationContext, outcome)?.let(::notifyAttention)
        toResult(outcome)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0, 0, null)

    private fun foregroundInfo(done: Int, total: Int, name: String?) = ForegroundInfo(
        BackupNotifications.ID_PROGRESS,
        BackupNotifications.progress(applicationContext, done, total, name),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    @android.annotation.SuppressLint("MissingPermission")
    private fun notifyAttention(text: String) {
        val manager = NotificationManagerCompat.from(applicationContext)
        if (manager.areNotificationsEnabled()) {
            manager.notify(BackupNotifications.ID_ATTENTION, BackupNotifications.attention(applicationContext, text))
        }
    }

    companion object {
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_OUTCOME = "outcome"
        private const val PROGRESS_INTERVAL_MS = 1_000L

        /** Unreachable NAS → retry later with backoff; problems needing the user → failure; otherwise success. */
        fun toResult(outcome: BackupOutcome): Result {
            val data = workDataOf(KEY_OUTCOME to outcome.javaClass.simpleName)
            return when (outcome) {
                is BackupOutcome.Finished -> Result.success(data)
                is BackupOutcome.Unreachable -> Result.retry()
                is BackupOutcome.NotConfigured, BackupOutcome.NoMediaPermission, is BackupOutcome.NeedsUser -> Result.failure(data)
            }
        }

        /** Text for a notification asking the user to act, or null when nothing is needed. */
        fun attentionText(context: Context, outcome: BackupOutcome): String? = when (outcome) {
            is BackupOutcome.NeedsUser.WrongPassword -> context.getString(R.string.attention_wrong_password)
            is BackupOutcome.NeedsUser.UnknownHostKey -> context.getString(R.string.attention_unknown_host_key)
            is BackupOutcome.NeedsUser.HostKeyChanged -> context.getString(R.string.attention_host_key_changed)
            BackupOutcome.NoMediaPermission -> context.getString(R.string.attention_no_media_permission)
            is BackupOutcome.NotConfigured -> context.getString(R.string.attention_not_configured)
            is BackupOutcome.Finished -> listOfNotNull(
                context.getString(R.string.attention_media_unreadable).takeIf { outcome.mediaUnreadable },
                outcome.unreadableFolders.takeIf { it.isNotEmpty() }
                    ?.let { folders -> context.getString(R.string.attention_folder_unreadable, folders.joinToString { it.name }) },
            ).joinToString(" ").ifEmpty { null }
            is BackupOutcome.Unreachable -> null
        }
    }
}
