// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.WorkInfo
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.backup.BackupWorker
import io.github.dewitweb.nasbackup.app.backup.NasCheck
import io.github.dewitweb.nasbackup.app.backup.CompleteNasCheck
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.data.StatusCount
import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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

    private fun vm() = StatusViewModel(
        settings, counts, failed, works, { started += it }, { retried++ }, { NasCheck(verifyResult) }, computeDispatcher = UnconfinedTestDispatcher(),
    )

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
            NasCheck(answer.await())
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
    fun `excluded files are left out of the counts, the failed files and the reported missing files`() = runTest {
        fun row(id: Int, status: BackupStatus) = BackupFileEntity("media:$id", "media", "u", "$id.jpg", "$id.jpg", 1, 1, 1, status)
        val excluded = MutableStateFlow(listOf(row(1, BackupStatus.PENDING), row(2, BackupStatus.FAILED), row(3, BackupStatus.NAS_GONE)))
        val vm = StatusViewModel(
            settings, counts, failed, works, { started += it }, { retried++ }, { nasCheck(9, row(3, BackupStatus.NAS_GONE), row(5, BackupStatus.NAS_GONE), row(6, BackupStatus.NAS_GONE)) },
            excluded = excluded, gone = flowOf(GoneFiles(listOf(3, 5, 6).map { row(it, BackupStatus.NAS_GONE) }, excluded = setOf("media:3"))),
            computeDispatcher = UnconfinedTestDispatcher(),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        counts.value = listOf(
            count(BackupStatus.DONE, 6), count(BackupStatus.PENDING, 4), count(BackupStatus.FAILED, 2),
            count(BackupStatus.NAS_GONE, 1), count(BackupStatus.BOTH_GONE, 2),
        )
        failed.value = listOf(row(2, BackupStatus.FAILED), row(4, BackupStatus.FAILED))
        vm.verifyNas()

        val s = vm.state.value
        assertEquals(listOf(6, 3, 1, 2, 2, 1), listOf(s.done, s.pending, s.failed, s.missing, s.excluded, s.excludedNasGone))
        assertEquals(listOf("media:4"), s.failedFiles.map { it.key })
        assertEquals(VerifyLosses(missing = 2, excluded = 1), s.verifyLosses)
        assertEquals(6, s.onNasAtVerification)

        excluded.value = emptyList()
        assertEquals(listOf(4, 2, 3, 0), vm.state.value.run { listOf(pending, this.failed, missing, this.excluded) })
    }

    @Test
    fun `regression - an excluded file in an earlier NAS folder is not counted as one the next backup copies`() = runTest {
        fun row(id: Int, path: String) = BackupFileEntity("media:$id", "media", "u", "$id.jpg", "$id.jpg", 1, 1, 1, BackupStatus.DONE, "s", path)
        val excluded = MutableStateFlow(listOf(row(1, "/old/2026/1.jpg"), row(2, "/photo/2026/2.jpg")))
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { NasCheck(verifyResult) }, excluded = excluded, computeDispatcher = UnconfinedTestDispatcher())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        counts.value = listOf(count(BackupStatus.DONE, 5), count(BackupStatus.DONE, 3, "/old/2026/1.jpg"))
        fun shown() = vm.state.value.run { listOf(done, inOtherFolder, excludedInOtherFolder, this.excluded) }

        assertEquals(listOf(5, 2, 1, 0), shown())
        excluded.value = emptyList()
        assertEquals(listOf(5, 3, 0, 0), shown())
    }

    private fun goneRow(id: Int, status: BackupStatus, lastError: String? = null) =
        BackupFileEntity("media:$id", "media", "u", "$id.jpg", "$id.jpg", 1, 1, 1, status, "s", "/photo/$id.jpg", lastError = lastError)

    /** A check of [checked] files that did not find [absent], with their status right after it. */
    private fun nasCheck(checked: Int, vararg absent: BackupFileEntity) = NasCheck(
        VerifyResult.Checked(checked, absent.size),
        absent.map { NasFact(it.key, it.remotePath ?: "/photo/${it.name}", it.sha256, it.status, present = false) } +
            NasFact("media:found", "/photo/found.jpg", "s", BackupStatus.DONE, present = true),
    )

    private val gone = MutableStateFlow(GoneFiles())

    private fun checking(check: NasCheck) =
        StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { check }, gone = gone, computeDispatcher = UnconfinedTestDispatcher())

    @Test
    fun `only files this check did not find count, by what they are now`() {
        val check = nasCheck(
            9, goneRow(1, BackupStatus.NAS_GONE), goneRow(2, BackupStatus.NAS_GONE), goneRow(3, BackupStatus.BOTH_GONE), goneRow(4, BackupStatus.BOTH_GONE),
        )
        // 5 was missing before and is in a folder this check did not reach; 4 is confirmed, so not listed.
        val rows = listOf(goneRow(1, BackupStatus.NAS_GONE), goneRow(2, BackupStatus.NAS_GONE), goneRow(3, BackupStatus.BOTH_GONE), goneRow(5, BackupStatus.NAS_GONE))
        assertEquals(VerifyLosses(missing = 1, excluded = 1, bothGone = 1), VerifyLosses.of(check, GoneFiles(rows, excluded = setOf("media:1", "media:5"))))
        assertTrue(VerifyLosses.of(check, GoneFiles()).isEmpty)
        assertTrue(VerifyLosses.of(check, GoneFiles(listOf(goneRow(1, BackupStatus.PHONE_GONE)))).isEmpty)
    }

    @Test
    fun `a lost file that moved on the phone to a new key still counts`() {
        val moved = goneRow(1, BackupStatus.NAS_GONE).copy(key = "media:8")
        assertEquals(VerifyLosses(missing = 1), VerifyLosses.of(nasCheck(5, goneRow(1, BackupStatus.BOTH_GONE)), GoneFiles(listOf(moved))))
    }

    @Test
    fun `regression - a loss the user cannot confirm, or that changed during the check, is not named but not hidden`() {
        val unsettled = goneRow(1, BackupStatus.BOTH_GONE, IMPORT_UNSETTLED)
        assertEquals(VerifyLosses(unnamed = 1), VerifyLosses.of(nasCheck(5, unsettled), GoneFiles(listOf(unsettled))))
        assertEquals(VerifyLosses(unnamed = 2), VerifyLosses.of(NasCheck(VerifyResult.Checked(checked = 5, missing = 2)), GoneFiles()))
    }

    @Test
    fun `regression - files gone from both are told until the user confirms them, without a new check`() = runTest {
        val rows = List(522) { goneRow(it, BackupStatus.BOTH_GONE) }
        val vm = checking(nasCheck(1099, *rows.toTypedArray()))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        gone.value = GoneFiles(rows)
        vm.verifyNas()
        assertEquals(VerifyLosses(bothGone = 522), vm.state.value.verifyLosses)

        gone.value = GoneFiles()
        assertTrue(vm.state.value.verifyLosses.isEmpty)
        assertEquals(VerifyResult.Checked(checked = 1099, missing = 522), vm.state.value.verifyResult)
    }

    @Test
    fun `regression - files gone from both that come back to the phone after the check are told as missing on the NAS`() = runTest {
        val vm = checking(nasCheck(10, *Array(3) { goneRow(it, BackupStatus.BOTH_GONE) }))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        gone.value = GoneFiles(List(3) { goneRow(it, BackupStatus.BOTH_GONE) })
        vm.verifyNas()

        gone.value = GoneFiles(List(3) { goneRow(it, BackupStatus.NAS_GONE) })
        assertEquals(VerifyLosses(missing = 3), vm.state.value.verifyLosses)
    }

    @Test
    fun `regression - a missing file that leaves the phone after the check is no longer told as one to back up`() = runTest {
        val rows = List(3) { goneRow(it, BackupStatus.NAS_GONE) }
        val vm = checking(nasCheck(10, *rows.toTypedArray()))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        gone.value = GoneFiles(rows)
        vm.verifyNas()
        assertEquals(VerifyLosses(missing = 3), vm.state.value.verifyLosses)

        // 0 is deleted by another app, 1 in the app or queued again.
        gone.value = GoneFiles(listOf(goneRow(0, BackupStatus.BOTH_GONE), rows[2]))
        assertEquals(VerifyLosses(missing = 1, bothGone = 1), vm.state.value.verifyLosses)
    }

    @Test
    fun `regression - a check that found none of its files says nothing once its missing files are queued again`() = runTest {
        val rows = List(3) { goneRow(it, BackupStatus.NAS_GONE) }
        val vm = checking(nasCheck(3, *rows.toTypedArray()))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        gone.value = GoneFiles(rows)
        vm.verifyNas()
        assertEquals(VerifyLosses(missing = 3), vm.state.value.verifyLosses)

        // The user queues all three again: they are no longer lost, so nothing is left to tell about them.
        gone.value = GoneFiles()
        assertEquals(VerifyResult.Checked(checked = 3, missing = 3), vm.state.value.verifyResult)
        assertTrue(vm.state.value.verifyLosses.isEmpty)
        assertFalse(vm.state.value.verifyAllBothGone)
    }

    @Test
    fun `a check of files gone from both that the user confirmed still says there is nothing to check`() = runTest {
        val rows = List(3) { goneRow(it, BackupStatus.BOTH_GONE) }
        val vm = checking(nasCheck(3, *rows.toTypedArray()))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        gone.value = GoneFiles(rows)
        vm.verifyNas()

        gone.value = GoneFiles()
        assertTrue(vm.state.value.verifyLosses.isEmpty)
        assertTrue(vm.state.value.verifyAllBothGone)
    }

    @Test
    fun `the result is not shown before the missing files are read`() = runTest {
        val read = MutableSharedFlow<GoneFiles>()
        val lost = goneRow(1, BackupStatus.NAS_GONE)
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { nasCheck(5, lost) }, gone = read, computeDispatcher = UnconfinedTestDispatcher())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.verifyNas()
        assertNull(vm.state.value.verifyResult)
        assertTrue(vm.state.value.verifying)

        read.emit(GoneFiles(listOf(lost)))
        assertEquals(VerifyResult.Checked(checked = 5, missing = 1), vm.state.value.verifyResult)
        assertEquals(VerifyLosses(missing = 1), vm.state.value.verifyLosses)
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
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { NasCheck(answer.await()) })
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
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { NasCheck(verifyResult) }, conditions = devices)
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
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { NasCheck(verifyResult) }, conditions = devices)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        settings.value = complete.copy(wifiOnly = false, chargingOnly = false)
        works.value = listOf(work(WorkInfo.State.ENQUEUED, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW), constraints = constraints(NetworkType.UNMETERED)))

        assertEquals(listOf(WaitingReason.NoWifi), vm.state.value.waitingReasons)
    }

    @Test
    fun `Wi-Fi reason is not shown when the queued work accepts any network`() = runTest {
        val devices = MutableStateFlow(DeviceConditions(unmeteredNetwork = false, anyNetwork = true))
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { NasCheck(verifyResult) }, conditions = devices)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        settings.value = complete.copy(wifiOnly = true)
        works.value = listOf(work(WorkInfo.State.ENQUEUED, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW), constraints = constraints(NetworkType.CONNECTED)))

        assertTrue(vm.state.value.waitingReasons.isEmpty())
    }

    @Test
    fun `charging reason follows the queued work when the settings do not require charging`() = runTest {
        val devices = MutableStateFlow(DeviceConditions(charging = false, unmeteredNetwork = false, anyNetwork = true))
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { NasCheck(verifyResult) }, conditions = devices)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        settings.value = complete.copy(wifiOnly = false, chargingOnly = false)
        works.value = listOf(work(WorkInfo.State.ENQUEUED, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW), constraints = constraints(NetworkType.CONNECTED, charging = true)))

        assertEquals(listOf(WaitingReason.NotCharging), vm.state.value.waitingReasons)
    }

    @Test
    fun `no charging reason when the queued work does not require charging, even if the settings do`() = runTest {
        val devices = MutableStateFlow(DeviceConditions(charging = false, unmeteredNetwork = true, anyNetwork = true))
        val vm = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { NasCheck(verifyResult) }, conditions = devices)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        settings.value = complete.copy(chargingOnly = true)
        works.value = listOf(work(WorkInfo.State.ENQUEUED, setOf(BackupScheduler.TAG, BackupScheduler.TAG_NOW), constraints = constraints(NetworkType.CONNECTED)))

        assertTrue(vm.state.value.waitingReasons.isEmpty())
    }

    private val folder = BackupFolder("content://tree/docs", "Docs")

    @Test
    fun `regression - waiting and failed files of a removed folder do not count until the folder is added again`() = runTest {
        fun failedRow(source: String) = BackupFileEntity("$source:1", source, "u", "a", "a", 1, 1, 1, BackupStatus.FAILED)
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        counts.value = listOf(
            count(BackupStatus.PENDING, 3, null), count(BackupStatus.FAILED, 1, null),
            count(BackupStatus.PENDING, 40, null, folder.source), count(BackupStatus.FAILED, 1, null, folder.source),
            count(BackupStatus.DONE, 5, "/docs/Docs/a.pdf", folder.source),
        )
        failed.value = listOf(failedRow("media"), failedRow(folder.source))
        fun shown() = vm.state.value.run { listOf(pending, this.failed, failedFiles.size, done) }

        settings.value = complete.copy(folderBaseDir = "/docs")
        assertEquals(listOf(3, 1, 1, 5), shown())
        settings.value = complete.copy(folderBaseDir = "/docs", folders = listOf(folder))
        assertEquals(listOf(43, 2, 2, 5), shown())
    }

    @Test
    fun `waiting and failed files are unknown while the settings are not read`() = runTest {
        val read = MutableSharedFlow<NasSettings>(replay = 1)
        val vm = StatusViewModel(read, counts, failed, works, { started += it }, { retried++ }, { NasCheck(verifyResult) })
        assertNull(vm.state.value.pending)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        counts.value = listOf(count(BackupStatus.PENDING, 3, null), count(BackupStatus.FAILED, 2, null))
        assertEquals(listOf(null, null), vm.state.value.run { listOf(pending, this.failed) })
        read.emit(complete)
        assertEquals(listOf(3, 2), vm.state.value.run { listOf(pending, this.failed) })
    }

    private val queued = mutableListOf<List<String>>()

    private fun asking(ask: suspend (NasSettings) -> BackupQuestion?, queue: suspend (List<String>) -> Int? = { queued += it; it.size }) =
        StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { NasCheck(verifyResult) }, askFirst = ask, backUpAgain = queue)

    private val question = BackupQuestion(listOf("media:1", "media:2"))

    @Test
    fun `back up now asks first and a recreated screen shows the same question without starting`() = runTest {
        val vm = asking({ question })
        vm.backupNow()
        vm.backupNow()
        repeat(2) { assertEquals(question, vm.question.first()) }
        assertTrue(started.isEmpty() && queued.isEmpty())

        vm.answer(BackupAnswer.CANCEL)
        assertNull(vm.question.value)
        assertTrue(started.isEmpty() && queued.isEmpty())
    }

    @Test
    fun `back up everything queues the files before it starts one backup, also after a double tap`() = runTest {
        val release = CompletableDeferred<Unit>()
        val vm = asking({ question }, { keys -> release.await(); assertTrue(started.isEmpty()); queued += keys; keys.size })
        vm.backupNow()
        vm.answer(BackupAnswer.EVERYTHING)
        BackupAnswer.entries.forEach(vm::answer)
        vm.backupNow()
        assertTrue(started.isEmpty())

        release.complete(Unit)
        BackupAnswer.entries.forEach(vm::answer)
        assertEquals(listOf(question.keys), queued)
        assertEquals(listOf(complete), started)
        assertNull(vm.question.value)
    }

    @Test
    fun `only new files starts one backup and queues nothing`() = runTest {
        val vm = asking({ question })
        vm.backupNow()
        repeat(2) { vm.answer(BackupAnswer.ONLY_NEW) }
        assertEquals(listOf(complete), started)
        assertTrue(queued.isEmpty())
    }

    @Test
    fun `unreadable exclusions keep the question open and start nothing by itself`() = runTest {
        var readable = false
        val vm = asking({ question }, { keys -> if (readable) { queued += keys; keys.size } else null })
        vm.backupNow()
        vm.answer(BackupAnswer.EVERYTHING)
        assertEquals(question.copy(blocked = true), vm.question.value)
        assertTrue(started.isEmpty())

        readable = true
        vm.answer(BackupAnswer.EVERYTHING)
        assertEquals(listOf(question.keys), queued)
        assertEquals(1, started.size)
    }

    @Test
    fun `a double tap while the app looks for missing files asks once, and retry failed does not ask`() = runTest {
        val found = CompletableDeferred<BackupQuestion?>()
        var asked = 0
        val vm = asking({ asked++; found.await() })
        repeat(2) { vm.backupNow() }
        found.complete(question)
        assertEquals(1, asked)
        assertEquals(question, vm.question.value)

        vm.answer(BackupAnswer.CANCEL)
        vm.retryFailedFiles()
        assertEquals(1, asked)
        assertEquals(1, started.size)
    }

    @Test
    fun `regression - waiting and failed videos do not count while videos are off, also next to excluded files`() = runTest {
        fun row(id: Int, status: BackupStatus) = BackupFileEntity("media:$id", "media", "u", "$id.mp4", "$id.mp4", 1, 1, 1, status)
        val notTaken = MutableStateFlow(listOf(row(1, BackupStatus.PENDING), row(2, BackupStatus.FAILED)))
        val vm = StatusViewModel(
            settings, counts, failed, works, { started += it }, { retried++ }, { NasCheck(verifyResult) },
            excluded = flowOf(listOf(row(3, BackupStatus.PENDING))), notTaken = notTaken,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        counts.value = listOf(count(BackupStatus.PENDING, 5, null), count(BackupStatus.FAILED, 1, null))
        failed.value = listOf(row(2, BackupStatus.FAILED))
        fun shown() = vm.state.value.run { listOf(pending, this.failed, failedFiles.size) }

        assertEquals(listOf(3, 0, 0), shown())
        notTaken.value = emptyList()
        assertEquals(listOf(4, 1, 1), shown())
    }

    private val shared = MutableStateFlow<CompleteNasCheck?>(null)

    private fun complete(checked: Int, number: Long, of: NasSettings = complete) =
        CompleteNasCheck(NasCheck(VerifyResult.Checked(checked, 0)), of.deleteScope(), number, endedAt = number * 1_000)

    private fun sharing(verify: suspend (NasSettings) -> NasCheck) =
        StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, verify, computeDispatcher = UnconfinedTestDispatcher(), checks = shared)

    @Test
    fun `a check started by anything is shown, also one from before the screen opened, but not for other settings`() = runTest {
        shared.value = complete(5, 1)
        settings.value = complete
        val vm = sharing { error("not asked") }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        assertEquals(5, vm.state.value.onNasAtVerification)

        shared.value = complete(6, 2)
        assertEquals(6, vm.state.value.onNasAtVerification)
        assertEquals(VerifyResult.Checked(6, 0), vm.state.value.verifyResult)

        val other = complete.copy(photoBaseDir = "/other")
        shared.value = complete(7, 3, other)
        assertEquals(6, vm.state.value.onNasAtVerification)
        shared.value = complete(8, 4)
        settings.value = other
        assertNull(vm.state.value.onNasAtVerification)
        settings.value = complete
        assertNull(vm.state.value.verifyResult)
    }

    @Test
    fun `regression - a complete check is shown with the time it ended, a failure without a time`() = runTest {
        shared.value = complete(5, 1)
        settings.value = complete
        var next: () -> NasCheck = { NasCheck(VerifyResult.Unreachable) }
        val vm = sharing { next() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        assertEquals(1_000L, vm.state.value.verifiedAt)

        vm.verifyNas()
        assertEquals(VerifyResult.Unreachable, vm.state.value.verifyResult)
        assertNull(vm.state.value.verifiedAt)

        next = { complete(6, 2).also { shared.value = it }.check }
        vm.verifyNas()
        assertEquals(VerifyResult.Checked(6, 0), vm.state.value.verifyResult)
        assertEquals(2_000L, vm.state.value.verifiedAt)
        shared.value = complete(7, 3)
        assertEquals(3_000L, vm.state.value.verifiedAt)
        settings.value = complete.copy(photoBaseDir = "/other")
        assertNull(vm.state.value.verifiedAt)
    }

    @Test
    fun `a failure of the button is told until the next complete check, and no older one replaces the newest`() = runTest {
        settings.value = complete
        val answers = ArrayDeque<CompletableDeferred<NasCheck>>()
        val vm = sharing { CompletableDeferred<NasCheck>().also(answers::add).await() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.verifyNas()
        shared.value = complete(5, 1)
        assertNull(vm.state.value.verifyResult)
        answers.removeFirst().complete(NasCheck(VerifyResult.Unreachable))
        assertEquals(VerifyResult.Unreachable, vm.state.value.verifyResult)
        assertNull(vm.state.value.onNasAtVerification)
        shared.value = complete(6, 3)
        assertEquals(VerifyResult.Checked(6, 0), vm.state.value.verifyResult)

        vm.verifyNas()
        shared.value = complete(9, 5)
        answers.removeFirst().complete(NasCheck(VerifyResult.Checked(8, 0)))
        assertEquals(9, vm.state.value.onNasAtVerification)
        assertFalse(vm.state.value.verifying)
    }
}
