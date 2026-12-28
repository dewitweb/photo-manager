// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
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
    }

    private fun worker(factory: WorkerFactory? = null): BackupWorker {
        val builder = TestListenableWorkerBuilder<BackupWorker>(context)
            .setForegroundUpdater { _, _, _ -> foregroundStarts++; error("foreground started") }
        factory?.let(builder::setWorkerFactory)
        return builder.build()
    }

    private var foregroundStarts = 0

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
    fun `host key change message does not tell the user to just accept it`() {
        val text = BackupWorker.attentionText(context, BackupOutcome.NeedsUser.HostKeyChanged("a", "b"))!!
        assertEquals(true, text.contains("gestopt"))
    }
}
