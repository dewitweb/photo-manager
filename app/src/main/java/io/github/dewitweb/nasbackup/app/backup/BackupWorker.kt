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
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupResult
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupService
import io.github.dewitweb.nasbackup.app.dbbackup.RestoreGate
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.textRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Runs one backup as a foreground (data sync) job and maps the outcome to a WorkManager result.
 * [riskAccepted] tells whether the user accepted the risk warning; WorkManager uses the app's own check.
 */
class BackupWorker(
    context: Context,
    params: WorkerParameters,
    private val riskAccepted: suspend () -> Boolean,
    /** Whether the Wi-Fi / charging rules hold now; see [BackupScheduler.conditionsMet]. */
    private val conditionsMet: (NasSettings) -> Boolean = { BackupScheduler.conditionsMet(context, it) },
) : CoroutineWorker(context, params) {
    constructor(context: Context, params: WorkerParameters) :
        this(context, params, { (context.applicationContext as NasBackupApp).container.awaitRiskAccepted() })

    private val container get() = (applicationContext as NasBackupApp).container

    /**
     * Holds the database backup lock for the whole run, so a database restore never runs during a backup. Before the
     * first upload to a NAS the user chooses whether to restore a database backup found there; until then nothing is
     * uploaded. After a finished backup the database itself is backed up, at most once a day.
     * Without an accepted risk warning nothing starts (no foreground service, no connection) and the run is not retried;
     * the periodic backup checks again at its next run. While an app update is being installed it does not start either
     * and is retried later; see [io.github.dewitweb.nasbackup.app.update.OperationGate]. After a successful run the
     * queued NAS deletes are started, after the backup lock is free. When the user changes the NAS or a NAS folder during
     * the run, it stops and starts again for the new target, with the same checks; see [runForCurrentTarget].
     */
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!riskAccepted()) {
            notify(BackupNotifications.ID_ATTENTION, applicationContext.getString(R.string.risk_consent_needed))
            return@withContext Result.failure(workDataOf(KEY_OUTCOME to OUTCOME_RISK_NOT_ACCEPTED))
        }
        // An app update is being installed and may stop the app: the backup starts later (retry), it is not lost.
        val ticket = container.operations.tryEnter() ?: run {
            notify(BackupNotifications.ID_ATTENTION, applicationContext.getString(R.string.update_pending_work_waiting))
            return@withContext Result.retry()
        }
        ticket.use {
            // Scheduled with older rules (e.g. before restored settings): skipped, not retried; the next periodic run checks again.
            if (!conditionsMet(container.settings.current())) return@withContext conditionsNotMet()
            setForeground(foregroundInfo(0, 0, null))
            val dbBackup = container.dbBackup
            var loggedIn = false
            val result = runForCurrentTarget(
                dbBackup.runLock, container.settings.settings,
                // The progress of the stopped run says nothing about the new target.
                onRestart = { showProgress(0, 0, null) },
            ) { settings ->
                loggedIn = false
                backUp(dbBackup, settings) { loggedIn = it }
            }
            // The NAS may be reachable: queued NAS deletes and shared copies may go on now (nothing starts when none is queued).
            if (result is Result.Success) {
                container.kickNasDeletes()
                if (loggedIn) container.sharedCopiesNasReached() else container.resumeSharedCopies()
            }
            result
        }
    }

    /** [loggedIn] gets whether this run proved that the NAS accepts [settings]; not called when it did not get that far. */
    private suspend fun backUp(dbBackup: DbBackupService, settings: NasSettings, loggedIn: (Boolean) -> Unit): Result {
        // Checked again with the settings this run uses, before any connection: they may have changed while it waited.
        if (!conditionsMet(settings)) return conditionsNotMet()
        if (settings.problems().isEmpty()) {
            when (val gate = dbBackup.gate(settings)) {
                RestoreGate.Decided -> Unit
                is RestoreGate.Found -> {
                    notify(BackupNotifications.ID_DB_BACKUP, applicationContext.getString(R.string.db_restore_offer_notification))
                    return Result.success(workDataOf(KEY_OUTCOME to OUTCOME_RESTORE_CHOICE))
                }
                // The choice could not be saved: nothing is uploaded, and the next run asks again.
                is RestoreGate.NotSaved -> return Result.retry()
                // Unknown whether backups are there: nothing is uploaded. Wrong password or host key: asks the user, as a backup does.
                is RestoreGate.Failed -> {
                    val outcome = gate.outcome ?: return Result.retry()
                    attentionText(applicationContext, outcome)?.let { notify(BackupNotifications.ID_ATTENTION, it) }
                    return toResult(outcome)
                }
            }
        }
        val reconciled = dbBackup.reconcileLocked(settings)
        if (reconciled.unmatchedExclusions.isNotEmpty()) {
            notify(BackupNotifications.ID_DB_BACKUP, applicationContext.getString(R.string.db_restore_unmatched_notification))
        }
        val held = dbBackup.held(reconciled.compared)
        var lastUpdate = 0L
        val outcome = container.backupCoordinator().run(settings, held) { done, total, name, _, _ ->
            val now = System.currentTimeMillis()
            if (now - lastUpdate >= PROGRESS_INTERVAL_MS || done == total) {
                lastUpdate = now
                showProgress(done, total, name)
            }
        }
        // Looks for NAS copies removed by another app; it only records them, nothing is uploaded without the user's consent.
        if (outcome is BackupOutcome.Finished) {
            loggedIn(provesLogin(outcome, container.nasVerifier().verify(settings)))
            val db = dbBackup.backupIfDueLocked(settings)
            if (db is DbBackupResult.Failed) notify(BackupNotifications.ID_DB_BACKUP, applicationContext.getString(R.string.db_backup_failed_notification))
            if (db is DbBackupResult.ConfigFailed || db is DbBackupResult.PublishedWithoutConfig) {
                notify(BackupNotifications.ID_DB_BACKUP, applicationContext.getString(R.string.config_backup_failed_notification))
            }
        }
        attentionText(applicationContext, outcome)?.let { notify(BackupNotifications.ID_ATTENTION, it) }
        return toResult(outcome)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0, 0, null)

    private fun showProgress(done: Int, total: Int, name: String?) {
        setProgressAsync(workDataOf(KEY_DONE to done, KEY_TOTAL to total))
        try {
            setForegroundAsync(foregroundInfo(done, total, name))
        } catch (_: IllegalStateException) {
            // Updating the notification is best effort; the backup itself continues.
        }
    }

    private fun conditionsNotMet() = Result.failure(workDataOf(KEY_OUTCOME to OUTCOME_CONDITIONS_NOT_MET))

    private fun foregroundInfo(done: Int, total: Int, name: String?) = ForegroundInfo(
        BackupNotifications.ID_PROGRESS,
        BackupNotifications.progress(applicationContext, done, total, name),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    @android.annotation.SuppressLint("MissingPermission")
    private fun notify(id: Int, text: String) {
        val manager = NotificationManagerCompat.from(applicationContext)
        if (manager.areNotificationsEnabled()) {
            manager.notify(id, BackupNotifications.attention(applicationContext, text))
        }
    }

    companion object {
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_OUTCOME = "outcome"
        const val OUTCOME_RESTORE_CHOICE = "RestoreChoice"
        const val OUTCOME_RISK_NOT_ACCEPTED = "RiskNotAccepted"

        /** The Wi-Fi / charging rules of the settings did not hold: nothing was done. */
        const val OUTCOME_CONDITIONS_NOT_MET = "ConditionsNotMet"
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

        /**
         * Whether a finished backup and the NAS check after it ([verified]) prove that the NAS accepted the login. A backup
         * without anything to upload never connects, and a check that was refused is the newest answer of the NAS.
         */
        fun provesLogin(outcome: BackupOutcome.Finished, verified: VerifyResult): Boolean = when (verified) {
            is VerifyResult.Checked -> true
            VerifyResult.NeedsUser -> false
            VerifyResult.Unreachable -> outcome.uploaded + outcome.alreadyPresent > 0
        }

        /** Text for a notification asking the user to act, or null when nothing is needed. */
        fun attentionText(context: Context, outcome: BackupOutcome): String? = when (outcome) {
            is BackupOutcome.NeedsUser.WrongPassword -> context.getString(R.string.attention_wrong_password)
            is BackupOutcome.NeedsUser.UnknownHostKey -> context.getString(R.string.attention_unknown_host_key)
            is BackupOutcome.NeedsUser.HostKeyChanged -> context.getString(R.string.attention_host_key_changed)
            BackupOutcome.NoMediaPermission -> context.getString(R.string.attention_no_media_permission)
            is BackupOutcome.NotConfigured ->
                context.getString(NasSettings.onlySharedDirProblem(outcome.problems)?.textRes() ?: R.string.attention_not_configured)
            is BackupOutcome.Finished -> listOfNotNull(
                context.getString(R.string.attention_media_unreadable).takeIf { outcome.mediaUnreadable },
                outcome.unreadableFolders.takeIf { it.isNotEmpty() }
                    ?.let { folders -> context.getString(R.string.attention_folder_unreadable, folders.joinToString { it.name }) },
                outcome.notCopied.takeIf { it > 0 }
                    ?.let { context.resources.getQuantityString(R.plurals.attention_not_copied, it, it) },
            ).joinToString(" ").ifEmpty { null }
            is BackupOutcome.Unreachable -> null
        }
    }
}
