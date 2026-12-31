// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.github.dewitweb.nasbackup.app.MainActivity
import io.github.dewitweb.nasbackup.app.R

/** Notification channels and builders for backup and restore progress and problems that need the user. */
object BackupNotifications {
    const val CHANNEL_PROGRESS = "backup_progress"
    const val CHANNEL_ATTENTION = "backup_attention"
    const val ID_PROGRESS = 1
    const val ID_ATTENTION = 2
    const val ID_RESTORE_PROGRESS = 3
    const val ID_RESTORE_DONE = 4
    const val ID_RESTORE_WAITING = 5

    /** Database backup failed, or a database backup on the NAS waits for the user's restore choice. */
    const val ID_DB_BACKUP = 6

    /** A newer app version is available; see [io.github.dewitweb.nasbackup.app.update.UpdateCheckWorker]. */
    const val ID_UPDATE = 7

    /** Queued NAS deletes run; see [io.github.dewitweb.nasbackup.app.delete.NasDeleteWorker]. */
    const val ID_NAS_DELETE = 8

    /** Copies to the shared folder; see [io.github.dewitweb.nasbackup.app.sharedcopy.ShareWorker]. 9 is the NAS index. */
    const val ID_SHARED_COPY_PROGRESS = 10
    const val ID_SHARED_COPY_RESULT = 11
    const val CHANNEL_UPDATES = "app_updates"

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, context.getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ATTENTION, context.getString(R.string.channel_attention), NotificationManager.IMPORTANCE_DEFAULT),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_UPDATES, context.getString(R.string.channel_updates), NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    /** Tapping opens the app, which offers the update; nothing is downloaded before the user agrees there. */
    fun updateAvailable(context: Context, versionName: String) =
        NotificationCompat.Builder(context, CHANNEL_UPDATES)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(context.getString(R.string.update_notification_title))
            .setContentText(context.getString(R.string.update_notification_text, versionName))
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .build()

    fun progress(
        context: Context,
        done: Int,
        total: Int,
        currentName: String?,
        title: Int = R.string.backup_running,
        icon: Int = android.R.drawable.stat_sys_upload,
    ) =
        NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(icon)
            .setContentTitle(context.getString(title))
            .setContentText(currentName ?: context.resources.getQuantityString(R.plurals.backup_progress_count, total, done, total))
            .setProgress(total, done, total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(context))
            .build()

    fun attention(context: Context, text: String) =
        NotificationCompat.Builder(context, CHANNEL_ATTENTION)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.backup_needs_attention))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .build()

    fun restoreFinished(context: Context, text: String) =
        NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(context.getString(R.string.restore_finished_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .build()

    /** The one result of copying to the shared folder; a newer one replaces it. */
    fun sharedCopyResult(context: Context, text: String) =
        NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(context.getString(R.string.shared_copy_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .build()

    /** A restore could not start in the background; tapping opens the app, which continues it. */
    fun restoreWaiting(context: Context, text: String = context.getString(R.string.restore_waiting)) =
        NotificationCompat.Builder(context, CHANNEL_ATTENTION)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(context.getString(R.string.restore_waiting_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp(context, MainActivity.ACTION_RESUME_RESTORE))
            .build()

    private fun openApp(context: Context, action: String? = null): PendingIntent = PendingIntent.getActivity(
        context,
        if (action == null) 0 else 1,
        Intent(context, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )
}
