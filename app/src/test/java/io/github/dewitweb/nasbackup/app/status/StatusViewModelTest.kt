// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.WorkInfo
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.backup.BackupWorker
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.StatusCount
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareSummary
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareWait
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class StatusViewModelTest {
    private val complete = NasSettings(
        addresses = listOf(NasAddress("nas")), username = "u", password = "p", photoBaseDir = "/photo",
    )
    private val settings = MutableStateFlow(complete)
    private val counts = MutableStateFlow(listOf<StatusCount>())
    private val failed = MutableStateFlow(listOf<BackupFileEntity>())
    private val works = MutableStateFlow(listOf<WorkInfo>())
    private val started = mutableListOf<NasSettings>()
    private var retried = 0
    private var verifyResult: VerifyResult = VerifyResult.Checked(checked = 5, missing = 0)

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { verifyResult })

    private fun count(status: BackupStatus, count: Int, path: String? = "/photo/2026/a.jpg", source: String = "media") =
        StatusCount(status, source, path, count)

    private fun constraints(network: NetworkType = NetworkType.CONNECTED, charging: Boolean = false, batteryNotLow: Boolean = true) =
        Constraints.Builder()
            .setRequiredNetworkType(network)
            .setRequiresCharging(charging)
            .setRequiresBatteryNotLow(batteryNotLow)
            .build()

    private fun work(
        state: WorkInfo.State,
        tags: Set<String> = setOf(BackupScheduler.TAG),
        progress: Data = Data.EMPTY,
        constraints: Constraints = BackupScheduler.constraints(complete),
    ) = WorkInfo(UUID.randomUUID(), state, tags, Data.EMPTY, progress, 0, 0, constraints)

    @Test
    fun `waiting shared copies name the missing network when nothing else is known, and failed ones are retried only when asked`() = runTest {
        val shared = MutableStateFlow(ShareSummary(waiting = 2, failed = 1))
        val device = MutableStateFlow(DeviceConditions(anyNetwork = true, unmeteredNetwork = false))
        var retries = 0
        val vm = StatusViewModel(
            settings, counts, failed, works, { started += it }, { retried++ }, { verifyResult },
            conditions = device, sharedCopies = shared, retryShared = { retries++ },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        fun wait() = vm.state.value.sharedCopies.wait
        assertEquals(ShareWait.NEEDS_WIFI, wait())
        settings.value = complete.copy(wifiOnly = false)
        assertNull(wait())
        device.value = DeviceConditions(anyNetwork = false, unmeteredNetwork = false)
        assertEquals(ShareWait.OFFLINE, wait())
        shared.value = ShareSummary(waiting = 2, wait = ShareWait.NEEDS_USER)
        assertEquals(ShareWait.NEEDS_USER, wait())
        assertEquals(0, retries)
        vm.retrySharedCopies()
        assertEquals(1, retries)
        assertTrue(started.isEmpty())
    }

    @Test
    fun `shows counts per status and failed files`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        counts.value = listOf(count(BackupStatus.DONE, 10), count(BackupStatus.PENDING, 3, null), count(BackupStatus.FAILED, 1, null))
        val file = BackupFileEntity("media:1", "media", "u", "a.jpg", "a.jpg", 1, 1, 1, BackupStatus.FAILED, lastError = "x")
        failed.value = listOf(file)

        val s = vm.state.value
        assertTrue(s.configured)
        assertEquals(Triple(10, 3, 1), Triple(s.done, s.pending, s.failed))
        assertEquals(14, s.total)
        assertEquals(listOf(file), s.failedFiles)
    }

    @Test
    fun `regression - files in another NAS folder than the one set up now are not counted as safe`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        counts.value = listOf(
            count(BackupStatus.DONE, 10), count(BackupStatus.DONE, 5, "/photo/2025/b.jpg"), count(BackupStatus.DONE, 4, "/photoB/c.jpg"),
            count(BackupStatus.DONE, 2, "/photo/d.pdf", source = "folder:x"), count(BackupStatus.PENDING, 3, null),
        )
        fun shown() = vm.state.value.let { Triple(it.done, it.inOtherFolder, it.pending) }
        assertEquals(Triple(15, 6, 3), shown())

        settings.value = complete.copy(photoBaseDir = "/photoB")
        assertEquals(Triple(4, 17, 3), shown())
        settings.value = complete.copy(folderBaseDir = "/photo")
        assertEquals(Triple(17, 4, 3), shown())
    }

    @Test
    fun `shows progress of a running backup and a waiting on-demand backup`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        works.value = listOf(work(WorkInfo.State.ENQUEUED, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW)))
        assertTrue(vm.state.value.waiting)
        assertNull(vm.state.value.running)

        val progress = Data.Builder().putInt(BackupWorker.KEY_DONE, 4).putInt(BackupWorker.KEY_TOTAL, 9).build()
        works.value = listOf(work(WorkInfo.State.RUNNING, progress = progress))
        assertEquals(4 to 9, vm.state.value.running)
        assertFalse(vm.state.value.waiting)
    }

    @Test
    fun `periodic work waiting in the queue is not shown as waiting`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        works.value = listOf(work(WorkInfo.State.ENQUEUED))
        assertFalse(vm.state.value.waiting)
    }

    @Test
    fun `backup now only starts when configured`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.backupNow()
        settings.value = NasSettings()
        vm.backupNow()
        assertEquals(listOf(complete), started)
        assertFalse(vm.state.value.configured)
    }

    @Test
    fun `a backup stopped by the shared folder tells that reason`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        assertNull(vm.state.value.sharedDirProblem)
        settings.value = complete.copy(sharedDir = "/photo/Family")
        assertFalse(vm.state.value.configured)
        assertEquals(NasSettings.Problem.SHARED_DIR_OVERLAP, vm.state.value.sharedDirProblem)
        settings.value = NasSettings()
        assertNull(vm.state.value.sharedDirProblem)
    }

    @Test
    fun `retry failed resets them and starts a backup`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.retryFailedFiles()
        assertEquals(1, retried)
        assertEquals(listOf(complete), started)
    }

    @Test
    fun `verify shows the result and never starts a backup without the user's consent`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.verifyNas()
        assertEquals(verifyResult, vm.state.value.verifyResult)
        assertTrue(started.isEmpty())

        verifyResult = VerifyResult.Checked(checked = 5, missing = 2)
        vm.verifyNas()
        assertEquals(verifyResult, vm.state.value.verifyResult)
        assertFalse(vm.state.value.verifying)
        assertTrue(started.isEmpty())
    }

    @Test
    fun `verified count includes phone gone records and excludes missing records`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        counts.value = listOf(count(BackupStatus.DONE, 3), count(BackupStatus.PHONE_GONE, 4))
        assertNull(vm.state.value.onNasAtVerification)

        verifyResult = VerifyResult.Checked(checked = 9, missing = 2)
        vm.verifyNas()
        assertEquals(3, vm.state.value.done)
        assertEquals(7, vm.state.value.onNasAtVerification)

        verifyResult = VerifyResult.Unreachable
        vm.verifyNas()
        assertNull(vm.state.value.onNasAtVerification)
        assertEquals(VerifyResult.Unreachable, vm.state.value.verifyResult)
    }

    @Test
    fun `verified count is invalidated when the NAS scope changes`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        val changes = listOf(
            complete.copy(addresses = listOf(NasAddress("other", 2222))),
            complete.copy(username = "other"),
            complete.copy(hostKeyFingerprint = "different"),
            complete.copy(photoBaseDir = "/other"),
            complete.copy(folderBaseDir = "/other"),
            NasSettings(),
        )
        for (changed in changes) {
            settings.value = complete
            vm.verifyNas()
            assertEquals(5, vm.state.value.onNasAtVerification)
            settings.value = changed
            assertNull(vm.state.value.onNasAtVerification)
            settings.value = complete
            assertNull(vm.state.value.onNasAtVerification)
        }
    }

    @Test
    fun `in flight verification is not attributed after scope changes back`() = runTest {
        val answer = CompletableDeferred<VerifyResult>()
        val checkedSettings = mutableListOf<NasSettings>()
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, {
            checkedSettings += it
            answer.await()
        })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.verifyNas()
        assertTrue(vm.state.value.verifying)
        settings.value = complete.copy(addresses = listOf(NasAddress("other")))
        settings.value = complete
        answer.complete(VerifyResult.Checked(checked = 7, missing = 1))

        assertEquals(listOf(complete), checkedSettings)
        assertNull(vm.state.value.onNasAtVerification)
        assertNull(vm.state.value.verifyResult)
        assertFalse(vm.state.value.verifying)
    }

    @Test
    fun `regression - the NAS check result is cleared when the NAS folder changes`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.verifyNas()
        assertEquals(VerifyResult.Checked(checked = 5, missing = 0), vm.state.value.verifyResult)

        settings.value = complete.copy(photoBaseDir = "/other")
        assertNull(vm.state.value.verifyResult)
        assertNull(vm.state.value.onNasAtVerification)
    }

    @Test
    fun `a check that ends after the NAS folder changed stores no result and stops running`() = runTest {
        val answer = CompletableDeferred<VerifyResult>()
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { answer.await() })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.verifyNas()
        settings.value = complete.copy(photoBaseDir = "/other")
        answer.complete(VerifyResult.Checked(checked = 7, missing = 1))

        assertNull(vm.state.value.verifyResult)
        assertNull(vm.state.value.onNasAtVerification)
        assertFalse(vm.state.value.verifying)
    }

    @Test
    fun `waiting reasons are shown only while a backup waits`() = runTest {
        val devices = MutableStateFlow(DeviceConditions(batteryLow = true, batteryPercent = 1, charging = true, unmeteredNetwork = true, anyNetwork = true))
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { verifyResult }, conditions = devices)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        assertTrue(vm.state.value.waitingReasons.isEmpty())

        works.value = listOf(work(WorkInfo.State.ENQUEUED, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW)))
        assertEquals(listOf(WaitingReason.BatteryLow(1)), vm.state.value.waitingReasons)

        works.value = listOf(work(WorkInfo.State.RUNNING, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW)))
        assertTrue(vm.state.value.waitingReasons.isEmpty())
    }

    @Test
    fun `waiting reasons follow the queued work and not the current settings`() = runTest {
        val devices = MutableStateFlow(DeviceConditions(charging = false, unmeteredNetwork = false, anyNetwork = true))
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { verifyResult }, conditions = devices)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        settings.value = complete.copy(wifiOnly = false, chargingOnly = false)
        works.value = listOf(work(WorkInfo.State.ENQUEUED, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW), constraints = constraints(NetworkType.UNMETERED)))

        assertEquals(listOf(WaitingReason.NoWifi), vm.state.value.waitingReasons)
    }

    @Test
    fun `Wi-Fi reason is not shown when the queued work accepts any network`() = runTest {
        val devices = MutableStateFlow(DeviceConditions(unmeteredNetwork = false, anyNetwork = true))
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { verifyResult }, conditions = devices)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        settings.value = complete.copy(wifiOnly = true)
        works.value = listOf(work(WorkInfo.State.ENQUEUED, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW), constraints = constraints(NetworkType.CONNECTED)))

        assertTrue(vm.state.value.waitingReasons.isEmpty())
    }

    @Test
    fun `charging reason follows the queued work when the settings do not require charging`() = runTest {
        val devices = MutableStateFlow(DeviceConditions(charging = false, unmeteredNetwork = false, anyNetwork = true))
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { verifyResult }, conditions = devices)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        settings.value = complete.copy(wifiOnly = false, chargingOnly = false)
        works.value = listOf(work(WorkInfo.State.ENQUEUED, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW), constraints = constraints(NetworkType.CONNECTED, charging = true)))

        assertEquals(listOf(WaitingReason.NotCharging), vm.state.value.waitingReasons)
    }

    @Test
    fun `no charging reason when the queued work does not require charging, even if the settings do`() = runTest {
        val devices = MutableStateFlow(DeviceConditions(charging = false, unmeteredNetwork = true, anyNetwork = true))
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { verifyResult }, conditions = devices)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        settings.value = complete.copy(chargingOnly = true)
        works.value = listOf(work(WorkInfo.State.ENQUEUED, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW), constraints = constraints(NetworkType.CONNECTED)))

        assertTrue(vm.state.value.waitingReasons.isEmpty())
    }
}
