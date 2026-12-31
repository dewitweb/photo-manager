// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.backup.BackupNotifications
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class ShareWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val f = ShareFixture()
    private var wifi = true
    private var updatePending = false
    private var foregroundAllowed = true
    private var foregroundStarts = 0
    private var open = 0
    private val later = mutableListOf<Int>()
    private val waits = mutableListOf<ShareWait?>()
    private var failure: Exception? = null
    private val refused = mutableListOf<NasSettings?>()
    private var recordFailure: IOException? = null
    private var deleteKicks = 0

    private val deps = object : ShareWorker.Dependencies {
        override suspend fun hasWork() = failure?.let { throw it } ?: (f.copies.nextPending() != null)

        override suspend fun riskAccepted() = f.riskAccepted

        override suspend fun needsWifi() = !wifi

        override fun tryEnterWork() = if (updatePending) null else AutoCloseable { open-- }.also { open++ }

        override fun runner() = f.runner()

        override fun later(attempt: Int) {
            later += attempt
        }

        override fun waiting(reason: ShareWait?) {
            waits += reason
        }

        override suspend fun needsUser(refused: NasSettings?) {
            recordFailure?.let { throw it }
            this@ShareWorkerTest.refused += refused
        }

        override fun kickNasDeletes() {
            assertFalse(f.nasLock.isLocked)
            deleteKicks++
        }

        override suspend fun startForeground(worker: CoroutineWorker, info: ForegroundInfo) {
            foregroundStarts++
            if (!foregroundAllowed) throw IllegalStateException("not from the background")
        }
    }

    private val factory = object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
            ShareWorker(appContext, workerParameters, deps)
    }

    @Before
    fun setUp() = WorkManagerTestInitHelper.initializeTestWorkManager(
        context, Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(factory).build(),
    )

    @After
    fun tearDown() = f.db.close()

    private fun worker(attempt: Int = 0) = TestListenableWorkerBuilder<ShareWorker>(context)
        .setInputData(workDataOf(ShareWorker.KEY_ATTEMPT to attempt)).setWorkerFactory(factory).build()

    private fun work(attempt: Int = 0) = runBlocking { assertTrue(worker(attempt).doWork() is Result.Success) }

    private fun result(): String? = shadowOf(context.getSystemService(NotificationManager::class.java))
        .getNotification(BackupNotifications.ID_SHARED_COPY_RESULT)?.extras?.getString(Notification.EXTRA_TEXT)

    @Test
    fun `waiting copies are made and reported in one notification`() = runBlocking<Unit> {
        f.approved(1)
        f.approved(2)
        f.phone.content.remove("content://media/2")
        f.loseBackup(2)
        work()
        assertEquals("Gekopieerd: 1. Niet gekopieerd: 1. Wacht nog: 0. " + context.getString(R.string.shared_copy_problem_source_missing), result())
        assertEquals(emptyList<Int>() to 0, later to open)
        assertNull(waits.last())
        assertEquals(1, foregroundStarts)
    }

    @Test
    fun `without waiting copies nothing starts or is shown`() {
        work()
        assertEquals(0, foregroundStarts)
        assertNull(result())
    }

    @Test
    fun `an update, no Wi-Fi, a refused start, an unreachable NAS or an error leaves the copies waiting for a later start`() = runBlocking<Unit> {
        f.approved(1)
        val cases = listOf<Pair<ShareWait, () -> Unit>>(
            ShareWait.UPDATE_PENDING to { updatePending = true },
            ShareWait.NEEDS_WIFI to { wifi = false },
            ShareWait.LATER to { foregroundAllowed = false },
            ShareWait.OFFLINE to { f.nas.failConnects = 1 },
            ShareWait.LATER to { failure = IllegalStateException("database") },
        )
        for ((wait, case) in cases) {
            updatePending = false; wifi = true; foregroundAllowed = true; failure = null
            later.clear()
            case()
            work(attempt = 2)
            assertEquals("$wait", listOf(3) to wait, later.toList() to waits.last())
            assertEquals(SharedCopyState.PENDING, f.state(1))
            assertEquals(0, open)
        }
        assertNull(result())
        assertTrue(f.shared().isEmpty())
    }

    @Test
    fun `a problem for the user is shown and plans no later start`() = runBlocking<Unit> {
        f.approved(1)
        f.riskAccepted = false
        work()
        assertEquals(context.getString(R.string.risk_consent_needed), result())
        assertEquals(0 to 0, foregroundStarts to f.nas.connects)
        assertEquals(SharedCopyState.PENDING, f.state(1))

        f.riskAccepted = true
        f.settings = f.settings.copy(password = "")
        work()
        assertTrue("${result()}", result()!!.startsWith("Gekopieerd: 0. Niet gekopieerd: 0. Wacht nog: 1."))
        assertEquals(emptyList<Int>() to ShareWait.NEEDS_USER, later to waits.last())
        val refused = ShareRun(0, 0, 1, ShareWait.NEEDS_USER, needsUser = AuthenticationFailedException("no"))
        assertTrue(ShareWorker.resultText(context, refused).endsWith(context.getString(R.string.attention_wrong_password)))
    }

    @Test
    fun `a stopped worker ends its copy, gives everything back and leaves it waiting`() = runBlocking<Unit> {
        f.approved(1, ShareFixture.data(1, 300_000))
        val inCall = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.before = { op, _, _ -> if (op == "write") { inCall.countDown(); release.await() } }
        val job = launch(Dispatchers.IO) { worker().doWork() }
        inCall.await()
        job.cancel()
        release.countDown()
        job.join()
        assertFalse(f.runLock.isLocked || f.nasLock.isLocked)
        assertEquals(0, open)
        assertEquals(SharedCopyState.PENDING, f.state(1))
        assertEquals(emptyList<Int>(), later)

        f.before = { _, _, _ -> }
        work()
        assertEquals(setOf("${ShareFixture.DAY}/1.jpg"), f.shared().keys)
    }

    @Test
    fun `a run waits for the network of the settings and resuming adds none while one waits`() {
        val workManager = WorkManager.getInstance(context)
        fun infos() = workManager.getWorkInfosForUniqueWork(ShareWorker.UNIQUE_WORK).get()
        ShareWorker.resume(workManager, unmetered = true)
        ShareWorker.resume(workManager, unmetered = true)
        assertEquals(listOf(NetworkType.UNMETERED), infos().map { it.constraints.requiredNetworkType })
        assertEquals(WorkInfo.State.ENQUEUED, infos().single().state)

        // One that waits reads the queue when it starts, so a new approval needs no second one.
        ShareWorker.enqueue(workManager, unmetered = true)
        assertEquals(1, infos().size)

        ShareWorker.later(workManager, 1)
        ShareWorker.later(workManager, 2)
        val planned = workManager.getWorkInfosForUniqueWork(ShareWorker.UNIQUE_LATER).get().filterNot { it.state.isFinished }
        assertEquals(30 * 60_000L, planned.single().initialDelayMillis)
    }

    @Test
    fun `no text of sharing names a household`() {
        val texts = (ShareProblem.entries.map { it.text } + R.string.shared_copy_title + R.string.diff_note_in_shared_folder).map(context::getString)
        texts.forEach { assertFalse(it, Regex("gezin|famil", RegexOption.IGNORE_CASE).containsMatchIn(it)) }
    }

    private fun infos() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(ShareWorker.UNIQUE_WORK).get()

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue("timeout", System.nanoTime() < end)
            Thread.sleep(10)
        }
    }

    @Test
    fun `regression - a waiting run takes over a changed network rule`() {
        val workManager = WorkManager.getInstance(context)
        fun networks() = infos().map { it.state to it.constraints.requiredNetworkType }
        ShareWorker.resume(workManager, unmetered = true)
        ShareWorker.resume(workManager, unmetered = false)
        assertEquals(listOf(WorkInfo.State.ENQUEUED to NetworkType.CONNECTED), networks())
        ShareWorker.enqueue(workManager, unmetered = true)
        assertEquals(listOf(WorkInfo.State.ENQUEUED to NetworkType.UNMETERED), networks())
        // Also when no new run may start now.
        ShareWorker.resume(workManager, unmetered = false, start = false)
        assertEquals(listOf(WorkInfo.State.ENQUEUED to NetworkType.CONNECTED), networks())
    }

    @Test
    fun `a run that starts while the network rule changes is not stopped and a new approval follows it`() = runBlocking<Unit> {
        f.approved(1)
        val inCall = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.before = { op, _, _ -> if (op == "write") { inCall.countDown(); release.await() } }
        val workManager = WorkManager.getInstance(context)
        ShareWorker.enqueue(workManager, unmetered = true)
        val id = infos().single().id
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(id)
        inCall.await()

        // As when it was still waiting at the check.
        assertTrue(ShareWorker.setNetwork(workManager, id, unmetered = false, attempt = 0))
        assertEquals(WorkInfo.State.RUNNING, infos().single().state)
        f.approved(2)
        ShareWorker.enqueue(workManager, unmetered = false)
        ShareWorker.enqueue(workManager, unmetered = true)
        assertEquals(setOf(WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED), infos().map { it.state }.toSet())
        assertEquals(2, infos().size)
        assertEquals(NetworkType.UNMETERED, infos().single { it.id != id }.constraints.requiredNetworkType)

        release.countDown()
        await { infos().single { it.id == id }.state.isFinished }
        assertEquals(WorkInfo.State.SUCCEEDED, infos().single { it.id == id }.state)
        assertEquals(SharedCopyState.DONE, f.state(1))
        assertEquals(WorkInfo.State.ENQUEUED, infos().single { it.id != id }.state)
        // It ended, so it takes no other network any more.
        assertFalse(ShareWorker.setNetwork(workManager, id, unmetered = true, attempt = 0))
    }

    @Test
    fun `regression - after a run the queued NAS deletes may go on, except with settings the NAS refuses`() = runBlocking<Unit> {
        f.approved(1)
        f.settings = f.settings.copy(password = "")
        work()
        assertEquals(0 to listOf<NasSettings?>(f.settings), deleteKicks to refused.toList())

        // A record that fails plans no early retry.
        recordFailure = IOException("disk full")
        work()
        assertEquals(emptyList<Int>() to ShareWait.NEEDS_USER, later to waits.last())
        recordFailure = null

        f.settings = f.settings.copy(password = "p")
        work()
        assertEquals(1 to null, deleteKicks to refused.last())
    }

    @Test
    fun `a delayed run that starts just before it is replaced leaves its copy waiting for the new run`() = runBlocking<Unit> {
        val data = f.approved(1, ShareFixture.data(1, 300_000))
        val inCall = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.before = { op, _, _ -> if (op == "write") { inCall.countDown(); release.await() } }
        val workManager = WorkManager.getInstance(context)
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        ShareWorker.enqueue(workManager, unmetered = true)
        driver.setAllConstraintsMet(infos().single().id)
        inCall.await()

        // An explicit start that sees it running queues behind it.
        ShareWorker.enqueue(workManager, unmetered = true, explicit = true)
        assertEquals(setOf(WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED), infos().map { it.state }.toSet())

        // As when it was still waiting at the check.
        ShareWorker.replace(workManager, unmetered = true, attempt = 0)
        val next = infos().single { !it.state.isFinished }.id
        driver.setAllConstraintsMet(next)
        assertEquals(SharedCopyState.PENDING, f.state(1))
        release.countDown()
        await { infos().single { it.id == next }.state.isFinished }
        assertEquals(SharedCopyState.DONE, f.state(1))
        assertEquals(setOf("${ShareFixture.DAY}/1.jpg"), f.shared().keys)
        assertTrue(data.contentEquals(f.shared().values.single()))
    }
}
