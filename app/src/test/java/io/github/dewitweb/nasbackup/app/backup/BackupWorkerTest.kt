// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.NasBackupApp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.update.UpdateHold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlinx.coroutines.runBlocking

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class BackupWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private val needsUser = listOf(
        BackupOutcome.NeedsUser.WrongPassword,
        BackupOutcome.NeedsUser.UnknownHostKey("SHA256:x"),
        BackupOutcome.NeedsUser.HostKeyChanged("a", "b"),
        BackupOutcome.NoMediaPermission,
        BackupOutcome.NotConfigured(listOf(NasSettings.Problem.NO_ADDRESS)),
    )

    @Test
    fun `finished runs succeed and unreachable NAS is retried later`() {
        assertTrue(BackupWorker.toResult(BackupOutcome.Finished(1, 2, 3)) is Result.Success)
        assertTrue(BackupWorker.toResult(BackupOutcome.Unreachable(5, 0)) is Result.Retry)
    }

    @Test
    fun `regression - problems that need the user are not retried endlessly`() {
        needsUser.forEach { assertTrue(it.toString(), BackupWorker.toResult(it) is Result.Failure) }
    }

    @Test
    fun `the user is notified exactly when action is needed`() {
        needsUser.forEach { assertNotNull(it.toString(), BackupWorker.attentionText(context, it)) }
        assertNull(BackupWorker.attentionText(context, BackupOutcome.Finished(1, 0, 1)))
        assertNull(BackupWorker.attentionText(context, BackupOutcome.Unreachable(1, 0)))
        val folderText = BackupWorker.attentionText(
            context, BackupOutcome.Finished(0, 0, 0, listOf(BackupFolder("content://t", "WhatsApp"))),
        )
        assertTrue(folderText!!.contains("WhatsApp"))
        assertNotNull(BackupWorker.attentionText(context, BackupOutcome.Finished(0, 0, 0, mediaUnreadable = true)))
        assertNotNull(BackupWorker.attentionText(context, BackupOutcome.Finished(1, 0, 0, exclusionsUnreadable = true)))
        val notCopied = BackupWorker.attentionText(context, BackupOutcome.Finished(1, 0, 3, notCopied = 2))
        assertTrue("$notCopied", notCopied!!.startsWith("2 bestanden met een kopie in een eerdere NAS-map"))
    }

    private fun worker(factory: WorkerFactory? = null): BackupWorker {
        val builder = TestListenableWorkerBuilder<BackupWorker>(context)
            .setForegroundUpdater { _, _, _ -> foregroundStarts++; error("foreground started") }
        factory?.let(builder::setWorkerFactory)
        return builder.build()
    }

    private var foregroundStarts = 0

    private fun done() = CallbackToFutureAdapter.getFuture<Void> { it.set(null) }

    @Test
    fun `without an accepted risk warning a backup starts nothing and is not retried`() {
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                BackupWorker(appContext, workerParameters, riskAccepted = { false })
        }
        val result = runBlocking { worker(factory).doWork() }

        assertTrue(result is Result.Failure)
        assertEquals(BackupWorker.OUTCOME_RISK_NOT_ACCEPTED, result.outputData.getString(BackupWorker.KEY_OUTCOME))
        assertEquals(0, foregroundStarts)
    }

    @Test
    fun `while an app update is pending a backup starts nothing and runs later`() {
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                BackupWorker(appContext, workerParameters, riskAccepted = { true })
        }
        val operations = (context.applicationContext as NasBackupApp).container.operations
        assertNotNull(operations.tryHold(UpdateHold.Kind.GRANT, 0))
        try {
            val result = runBlocking { worker(factory).doWork() }
            assertTrue(result is Result.Retry)
            assertEquals(0, foregroundStarts)
            val shown = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(BackupNotifications.ID_ATTENTION)
            assertEquals(context.getString(R.string.update_pending_work_waiting), shown.extras.getString(Notification.EXTRA_TEXT))
            assertFalse(operations.busy)
        } finally {
            operations.releaseGrant()
        }
    }

    @Test
    fun `when the restored Wi-Fi or charging rules do not hold a backup starts nothing and reports it`() {
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                BackupWorker(appContext, workerParameters, riskAccepted = { true }, conditionsMet = { false })
        }
        val operations = (context.applicationContext as NasBackupApp).container.operations
        val result = runBlocking { worker(factory).doWork() }

        assertTrue(result is Result.Failure)
        assertEquals(BackupWorker.OUTCOME_CONDITIONS_NOT_MET, result.outputData.getString(BackupWorker.KEY_OUTCOME))
        assertEquals(0, foregroundStarts)
        assertFalse(operations.busy)
    }

    @Test
    fun `regression - a run whose NAS folder changes starts again with the new settings and all checks`() {
        val container = (context.applicationContext as NasBackupApp).container
        // Without a password no run connects; tests have no Keystore to store one.
        val old = NasSettings(addresses = listOf(NasAddress("127.0.0.1", 1)), username = "u", photoBaseDir = "/old")
        runBlocking { container.settings.save(old) }
        val checked = mutableListOf<String>()
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                BackupWorker(appContext, workerParameters, riskAccepted = { true }, conditionsMet = {
                    checked += it.photoBaseDir
                    if (checked.count { dir -> dir == "/old" } == 2) {
                        // The run started: the user saves another folder, and the run gets time to notice it.
                        runBlocking { container.settings.save(old.copy(photoBaseDir = "/new")) }
                        Thread.sleep(1_000)
                    }
                    it.photoBaseDir == "/old"
                })
        }
        val worker = TestListenableWorkerBuilder<BackupWorker>(context)
            .setWorkerFactory(factory)
            .setProgressUpdater { _, _, data ->
                checked += "progress ${data.getInt(BackupWorker.KEY_DONE, -1)}/${data.getInt(BackupWorker.KEY_TOTAL, -1)}"
                done()
            }
            .setForegroundUpdater { _, _, info ->
                val extras = info.notification.extras
                checked += "notification ${extras.getInt(Notification.EXTRA_PROGRESS)}/${extras.getInt(Notification.EXTRA_PROGRESS_MAX)}"
                done()
            }
            .build()

        val result = runBlocking { worker.doWork() }

        // The progress of the stopped run is reset before the checks for the new target.
        assertEquals(listOf("/old", "notification 0/0", "/old", "progress 0/0", "notification 0/0", "/new"), checked)
        assertEquals(BackupWorker.OUTCOME_CONDITIONS_NOT_MET, result.outputData.getString(BackupWorker.KEY_OUTCOME))
        assertFalse(container.dbBackup.runLock.isLocked)
    }

    @Test
    fun `host key change message does not tell the user to just accept it`() {
        val text = BackupWorker.attentionText(context, BackupOutcome.NeedsUser.HostKeyChanged("a", "b"))!!
        assertEquals(true, text.contains("gestopt"))
    }

    @Test
    fun `the end of a run that put photos on the NAS is told once, also when it did not succeed`() {
        val container = (context.applicationContext as NasBackupApp).container
        val changes = container.nasPhotoChanges
        var checks = 0
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                // The second check is inside the run, which then ends with a failure.
                BackupWorker(appContext, workerParameters, riskAccepted = { true }, conditionsMet = { ++checks % 2 == 1 })
        }
        fun run() = runBlocking {
            TestListenableWorkerBuilder<BackupWorker>(context).setWorkerFactory(factory)
                .setForegroundUpdater { _, _, _ -> done() }.build().doWork()
        }
        val before = changes.runs.value
        changes.onFile()
        changes.onFile()
        assertEquals(before, changes.runs.value)

        assertTrue(run() is Result.Failure)
        assertEquals(before + 1, changes.runs.value)
        run()
        assertEquals(before + 1, changes.runs.value)
    }
}
