// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.backup.BackupNotifications
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.backup.InMemoryUploadIndex
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class RestoreWorkerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val nas = FakeNas()
    private val phone = FakePhoneMediaStore()
    private lateinit var queue: RestoreQueue
    private lateinit var workManager: WorkManager

    /** Connections handed out per run, in order; afterwards the fake NAS. */
    private val connections = ArrayDeque<() -> RemoteFs>()
    private var foregroundAllowed = true
    private var riskAccepted = true
    private var runnersMade = 0
    private var foregroundStarts = 0
    private var updatePending = false
    private var workOpen = 0

    private val deps = object : RestoreWorker.Dependencies {
        override val queue get() = this@RestoreWorkerTest.queue

        override suspend fun settings() =
            NasSettings(addresses = listOf(NasAddress("nas")), username = "u", password = "p", photoBaseDir = "/photo")

        override suspend fun riskAccepted() = riskAccepted

        override fun runner(settings: NasSettings): RestoreRunner {
            runnersMade++
            return RestoreRunner(
                connect = { (connections.removeFirstOrNull() ?: nas::connect)() },
                restorer = PhoneRestorer(phone, settings.photoBaseDir, { emptyList() }, InMemoryUploadIndex()),
            )
        }

        override fun tryEnterWork(): AutoCloseable? = if (updatePending) null else AutoCloseable { workOpen-- }.also { workOpen++ }

        override suspend fun startForeground(worker: CoroutineWorker, info: ForegroundInfo) {
            foregroundStarts++
            if (!foregroundAllowed) throw IllegalStateException("ForegroundServiceStartNotAllowedException")
        }
    }

    private val factory = object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
            RestoreWorker(appContext, workerParameters, deps)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        queue = RestoreQueue(tmp.root.resolve("restore"))
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(factory).build(),
        )
        workManager = WorkManager.getInstance(context)
        nas.put("/photo/Camera/2026/03/a.jpg", byteArrayOf(1, 2, 3))
        nas.put("/photo/Camera/2026/03/b.jpg", byteArrayOf(4, 5, 6))
    }

    @Test
    fun `guarded restore does not schedule when reservation is refused`() = runBlocking {
        val result = RestoreWorker.startGuarded(workManager, queue, "/photo/a.jpg") { null }
        assertEquals(null, result)
        assertTrue(queue.ids().isEmpty())
        assertTrue(workManager.getWorkInfosForUniqueWork(RestoreWorker.UNIQUE_WORK).get().isEmpty())
    }

    @Test
    fun `guarded restore reserves and schedules one list`() = runBlocking {
        val result = RestoreWorker.startGuarded(workManager, queue, "/photo/a.jpg") {
            queue.add(listOf("/photo/a.jpg"))
        }!!
        assertEquals(1, result.queued)
        assertTrue(result.workId != null)
        assertEquals(1, queue.ids().size)
        assertEquals(1, workManager.getWorkInfosForUniqueWork(RestoreWorker.UNIQUE_WORK).get().size)
        assertEquals(0, RestoreWorker.startGuarded(workManager, queue, "/photo/a.jpg") { error("duplicate") }!!.queued)
    }

    private fun run(id: UUID): WorkInfo {
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(id)
        repeat(500) {
            val info = workManager.getWorkInfoById(id).get()!!
            if (info.state.isFinished || (info.state == WorkInfo.State.ENQUEUED && info.runAttemptCount > 0)) return info
            Thread.sleep(10)
        }
        error("work $id did not run")
    }

    @Test
    fun `regression - without an accepted risk warning a queued restore keeps its list and continues after acceptance`() {
        riskAccepted = false
        val paths = listOf("/photo/Camera/2026/03/a.jpg")
        val request = queue.add(paths)
        val waited = run(RestoreWorker.enqueue(workManager, request))

        assertEquals(WorkInfo.State.SUCCEEDED, waited.state)
        assertEquals(0, runnersMade + foregroundStarts)
        assertEquals(listOf(request), queue.ids())
        assertEquals(paths, queue.load(request))
        assertTrue(phone.files.isEmpty())
        // Not reported as a finished restore.
        assertEquals(null, RestoreWorker.lastSummary(workManager.getWorkInfosByTag(RestoreWorker.TAG).get()))

        riskAccepted = true
        val resumed = runBlocking { RestoreWorker.resumeAll(workManager, queue) }
        assertEquals(WorkInfo.State.SUCCEEDED, run(resumed.single()).state)
        assertArrayEquals(byteArrayOf(1, 2, 3), phone.files["DCIM/Camera/a.jpg"])
        assertTrue(queue.ids().isEmpty())
    }

    @Test
    fun `a restore does not start while an app update is pending and runs afterwards with its list`() {
        updatePending = true
        val paths = listOf("/photo/Camera/2026/03/a.jpg")
        val request = queue.add(paths)
        val id = RestoreWorker.enqueue(workManager, request)
        val waited = run(id)

        assertEquals(WorkInfo.State.ENQUEUED, waited.state)
        assertEquals(0, runnersMade + foregroundStarts)
        assertEquals(paths, queue.load(request))
        assertTrue(phone.files.isEmpty())
        val shown = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(BackupNotifications.ID_RESTORE_WAITING)
        assertEquals(context.getString(R.string.update_pending_work_waiting), shown.extras.getString(Notification.EXTRA_TEXT))

        updatePending = false
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        driver.setInitialDelayMet(id)
        driver.setAllConstraintsMet(id)
        var waits = 0
        while (!workManager.getWorkInfoById(id).get()!!.state.isFinished && waits++ < 500) Thread.sleep(10)
        assertEquals(WorkInfo.State.SUCCEEDED, workManager.getWorkInfoById(id).get()!!.state)
        assertArrayEquals(byteArrayOf(1, 2, 3), phone.files["DCIM/Camera/a.jpg"])
        assertEquals(0, workOpen)
    }

    @Test
    fun `regression - waiting for an app update does not use up the attempts for an unreachable NAS`() {
        val paths = listOf("/photo/Camera/2026/03/a.jpg", "/photo/Camera/2026/03/b.jpg")
        val request = queue.add(paths)
        fun attempt(count: Int) = runBlocking {
            TestListenableWorkerBuilder<RestoreWorker>(context)
                .setInputData(workDataOf(RestoreWorker.KEY_REQUEST to request))
                .setWorkerFactory(factory)
                .setRunAttemptCount(count)
                .build()
                .doWork()
        }

        updatePending = true
        repeat(7) { assertTrue(attempt(it) is Result.Retry) }
        assertEquals(7, queue.updateWaits(request))
        assertEquals(0, runnersMade)

        // The first real attempt after the waits finds the NAS unreachable: retried, the list stays.
        updatePending = false
        connections += { throw RemoteFsException("timeout") }
        assertTrue(attempt(7) is Result.Retry)
        assertEquals(paths, queue.load(request))

        // The genuine budget still ends: after the last real attempt the restore gives up and reports it.
        connections += { throw RemoteFsException("timeout") }
        assertTrue(attempt(7 + 4) is Result.Success)
        assertTrue(queue.ids().isEmpty())
        assertEquals(0, queue.updateWaits(request))
        assertEquals(0, workOpen)
    }

    @Test
    fun `regression - a restore that cannot log in does not fail the restores queued behind it`() {
        connections += { throw AuthenticationFailedException("wrong password") }
        val first = RestoreWorker.enqueue(workManager, queue.add(listOf("/photo/Camera/2026/03/a.jpg")))
        val second = RestoreWorker.enqueue(workManager, queue.add(listOf("/photo/Camera/2026/03/b.jpg")))

        assertEquals(WorkInfo.State.SUCCEEDED, run(first).state)
        assertEquals(WorkInfo.State.SUCCEEDED, run(second).state)
        assertArrayEquals(byteArrayOf(4, 5, 6), phone.files["DCIM/Camera/b.jpg"])
        assertTrue(queue.ids().isEmpty())

        // The outcome is visible in the app too, also when notifications are off.
        fun summary(id: UUID) = workManager.getWorkInfoById(id).get()!!.outputData.getString(RestoreWorker.KEY_SUMMARY).orEmpty()
        assertTrue(summary(first), summary(first).contains("Kan niet inloggen"))
        assertTrue(summary(second), summary(second).contains("Teruggezet: 1"))
        val last = RestoreWorker.lastSummary(workManager.getWorkInfosByTag(RestoreWorker.TAG).get())
        assertTrue(last?.text in listOf(summary(first), summary(second)))
    }

    @Test
    fun `regression - a refused foreground start retries later without leaving phone items or being queued twice`() {
        foregroundAllowed = false
        val request = queue.add(listOf("/photo/Camera/2026/03/a.jpg"))
        val waiting = run(RestoreWorker.enqueue(workManager, request))

        assertEquals(WorkInfo.State.ENQUEUED, waiting.state)
        assertEquals(listOf(request), queue.ids())
        assertTrue(phone.pendingItems.isEmpty() && phone.files.isEmpty())
        assertTrue(runBlocking { RestoreWorker.resumeAll(workManager, queue) }.isEmpty())
    }

    @Test
    fun `regression - a list kept by a restore that gave up is restarted when the app opens`() {
        foregroundAllowed = false
        val request = queue.add(listOf("/photo/Camera/2026/03/a.jpg"))
        val gaveUp = TestListenableWorkerBuilder<RestoreWorker>(context)
            .setInputData(workDataOf(RestoreWorker.KEY_REQUEST to request))
            .setWorkerFactory(factory)
            .setRunAttemptCount(10)
            .build()
        assertTrue(runBlocking { gaveUp.doWork() } is Result.Success)

        foregroundAllowed = true
        var resumed = emptyList<UUID>()
        RestoreViewModel(resumeKept = { resumed = RestoreWorker.resumeAll(workManager, queue) }).resume()
        assertEquals(WorkInfo.State.SUCCEEDED, run(resumed.single()).state)
        assertArrayEquals(byteArrayOf(1, 2, 3), phone.files["DCIM/Camera/a.jpg"])
        assertTrue(queue.ids().isEmpty())
    }

    @Test
    fun `regression - a list whose restore ended without running is not shown as restoring and is queued again once, also without notifications`() = runBlocking {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val a = "/photo/Camera/2026/03/a.jpg"
        foregroundAllowed = false
        val first = RestoreWorker.start(workManager, queue, listOf(a)).workId!!
        assertEquals(WorkInfo.State.ENQUEUED, run(first).state)
        workManager.cancelWorkById(first).result.get()
        val kept = queue.ids().single()
        val active = { RestoreWorker.activeRequests(workManager.getWorkInfosForUniqueWork(RestoreWorker.UNIQUE_WORK).get()) }
        assertTrue(queue.pathsOf(active()).isEmpty())

        // A new request for the same file queues the kept list again instead of only counting it as queued.
        assertEquals(RestoreQueued(queued = 0, alreadyQueued = 1, workId = null), RestoreWorker.start(workManager, queue, listOf(a)))
        assertEquals(setOf(kept), active())
        // Returning to the app again queues nothing twice.
        assertTrue(RestoreWorker.resumeAll(workManager, queue).isEmpty())

        foregroundAllowed = true
        val resumed = workManager.getWorkInfosForUniqueWork(RestoreWorker.UNIQUE_WORK).get().single { !it.state.isFinished }
        assertEquals(WorkInfo.State.SUCCEEDED, run(resumed.id).state)
        assertArrayEquals(byteArrayOf(1, 2, 3), phone.files["DCIM/Camera/a.jpg"])
        assertTrue(queue.ids().isEmpty())
    }

    @Test
    fun `a list kept after its restore ended is queued again once when the app returns to the foreground`() = runBlocking {
        foregroundAllowed = false
        val first = RestoreWorker.start(workManager, queue, listOf("/photo/Camera/2026/03/a.jpg")).workId!!
        run(first)
        workManager.cancelWorkById(first).result.get()

        assertEquals(1, RestoreWorker.resumeAll(workManager, queue).size)
        assertTrue(RestoreWorker.resumeAll(workManager, queue).isEmpty())
    }

    @Test
    fun `regression - a refused foreground start stops retrying after a few attempts but keeps the list for resuming`() {
        foregroundAllowed = false
        val request = queue.add(listOf("/photo/Camera/2026/03/a.jpg"))
        val worker = TestListenableWorkerBuilder<RestoreWorker>(context)
            .setInputData(workDataOf(RestoreWorker.KEY_REQUEST to request))
            .setWorkerFactory(factory)
        assertTrue(runBlocking { worker.setRunAttemptCount(0).build().doWork() } is Result.Retry)
        assertTrue(runBlocking { worker.setRunAttemptCount(10).build().doWork() } is Result.Success)
        assertEquals(listOf(request), queue.ids())
        assertTrue(phone.pendingItems.isEmpty() && phone.files.isEmpty())
    }

    @Test
    fun `regression - starting restores while the app resumes kept lists queues each list once`() = runBlocking {
        repeat(20) { i ->
            val starting = async(Dispatchers.IO) { RestoreWorker.start(workManager, queue, listOf("/photo/$i.jpg")) }
            val resuming = async(Dispatchers.IO) { RestoreWorker.resumeAll(workManager, queue) }
            starting.await()
            resuming.await()
        }
        val perList = workManager.getWorkInfosForUniqueWork(RestoreWorker.UNIQUE_WORK).get()
            .flatMap { info -> info.tags.filter { it.startsWith("restore-request:") } }
            .groupingBy { it }.eachCount()
        assertEquals(20, perList.size)
        assertTrue(perList.toString(), perList.values.all { it == 1 })
    }

    @Test
    fun `regression - a list that cannot be queued is removed, so trying again does not restore it twice`() = runBlocking {
        val failed = runCatching {
            RestoreWorker.start(workManager, queue, listOf("/photo/Camera/2026/03/a.jpg")) { _, _ -> throw IllegalStateException("no") }
        }
        assertTrue(failed.isFailure)
        assertTrue(queue.ids().isEmpty())
        assertTrue(RestoreWorker.resumeAll(workManager, queue).isEmpty())
    }

    @Test
    fun `a file already in an unfinished restore list is not queued again, and nothing is queued when all are`() = runBlocking {
        val a = "/photo/Camera/2026/03/a.jpg"
        val b = "/photo/Camera/2026/03/b.jpg"
        val first = RestoreWorker.start(workManager, queue, listOf(a, a))
        assertEquals(RestoreQueued(queued = 1, alreadyQueued = 0, workId = first.workId), first)

        val second = RestoreWorker.start(workManager, queue, listOf(a, b))
        assertEquals(1, second.queued)
        assertEquals(1, second.alreadyQueued)
        assertEquals(setOf(listOf(a), listOf(b)), queue.ids().mapTo(HashSet()) { queue.load(it) })

        val third = RestoreWorker.start(workManager, queue, listOf(b, a))
        assertEquals(RestoreQueued(queued = 0, alreadyQueued = 2, workId = null), third)
        assertEquals(2, queue.ids().size)
        assertEquals(2, workManager.getWorkInfosForUniqueWork(RestoreWorker.UNIQUE_WORK).get().size)
    }

    @Test
    fun `a restore started while another is queued waits behind it and both lists are restored`() = runBlocking {
        val first = RestoreWorker.start(workManager, queue, listOf("/photo/Camera/2026/03/a.jpg")).workId!!
        val second = RestoreWorker.start(workManager, queue, listOf("/photo/Camera/2026/03/b.jpg")).workId!!
        assertEquals(WorkInfo.State.BLOCKED, workManager.getWorkInfoById(second).get()!!.state)

        assertEquals(WorkInfo.State.SUCCEEDED, run(first).state)
        assertEquals(WorkInfo.State.SUCCEEDED, run(second).state)
        assertEquals(2, phone.files.size)
        assertTrue(queue.ids().isEmpty())
    }

    @Test
    fun `an unreachable NAS is retried a few times, other problems end the restore with a notification`() {
        val unreachable = RestoreReport(0, 0, emptyList(), listOf("/x.jpg"), RemoteFsException("timeout"))
        assertTrue(RestoreWorker.toResult(unreachable, attempt = 0) is Result.Retry)
        assertTrue(RestoreWorker.toResult(unreachable, attempt = 10) is Result.Success)
        assertTrue(RestoreWorker.toResult(unreachable.copy(stoppedBy = AuthenticationFailedException("no")), 0) is Result.Success)
        assertTrue(RestoreWorker.toResult(RestoreReport(1, 1, listOf("/x.jpg")), attempt = 0) is Result.Success)
    }

    @Test
    fun `the summary counts files that were not restored as failed`() {
        val text = RestoreWorker.summaryText(context, RestoreReport(3, 2, listOf("/a.jpg"), listOf("/b.jpg"), RemoteFsException("x")))
        assertTrue(text, text.contains("3") && text.contains("2") && text.contains("Mislukt: 2"))
    }
}
