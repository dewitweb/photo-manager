// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.work.Data
import androidx.work.WorkInfo
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.backup.BackupWorker
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.StatusCount
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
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

    private fun vm() = StatusViewModel(settings, counts, failed, works, { started += it }, { retried++ }, { verifyResult to 0 })

    private fun work(state: WorkInfo.State, tags: Set<String> = setOf(BackupScheduler.TAG), progress: Data = Data.EMPTY) =
        WorkInfo(UUID.randomUUID(), state, tags, progress = progress)

    @Test
    fun `shows counts per status and failed files`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        counts.value = listOf(StatusCount(BackupStatus.DONE, 10), StatusCount(BackupStatus.PENDING, 3), StatusCount(BackupStatus.FAILED, 1))
        val file = BackupFileEntity("media:1", "media", "u", "a.jpg", "a.jpg", 1, 1, 1, BackupStatus.FAILED, lastError = "x")
        failed.value = listOf(file)

        val s = vm.state.value
        assertTrue(s.configured)
        assertEquals(Triple(10, 3, 1), Triple(s.done, s.pending, s.failed))
        assertEquals(14, s.total)
        assertEquals(listOf(file), s.failedFiles)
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
        counts.value = listOf(StatusCount(BackupStatus.DONE, 3), StatusCount(BackupStatus.PHONE_GONE, 4))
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
            answer.await() to 0
        })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.verifyNas()
        assertTrue(vm.state.value.verifying)
        settings.value = complete.copy(addresses = listOf(NasAddress("other")))
        settings.value = complete
        answer.complete(VerifyResult.Checked(checked = 7, missing = 1))

        assertEquals(listOf(complete), checkedSettings)
        assertNull(vm.state.value.onNasAtVerification)
        assertEquals(VerifyResult.Checked(checked = 7, missing = 1), vm.state.value.verifyResult)
        assertFalse(vm.state.value.verifying)
    }

    @Test
    fun `excluded files are left out of the counts, the failed files and the reported missing files`() = runTest {
        fun row(id: Int, status: BackupStatus) = BackupFileEntity("media:$id", "media", "u", "$id.jpg", "$id.jpg", 1, 1, 1, status)
        val excluded = MutableStateFlow(listOf(row(1, BackupStatus.PENDING), row(2, BackupStatus.FAILED), row(3, BackupStatus.NAS_GONE)))
        val vm = StatusViewModel(
            settings, counts, failed, works, { started += it }, { retried++ }, { VerifyResult.Checked(checked = 9, missing = 3) to 1 },
            excluded = excluded,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        counts.value = listOf(
            StatusCount(BackupStatus.DONE, 6), StatusCount(BackupStatus.PENDING, 4), StatusCount(BackupStatus.FAILED, 2),
            StatusCount(BackupStatus.NAS_GONE, 1), StatusCount(BackupStatus.BOTH_GONE, 2),
        )
        failed.value = listOf(row(2, BackupStatus.FAILED), row(4, BackupStatus.FAILED))
        vm.verifyNas()

        val s = vm.state.value
        assertEquals(listOf(6, 3, 1, 2, 3), listOf(s.done, s.pending, s.failed, s.missing, s.excluded))
        assertEquals(listOf("media:4"), s.failedFiles.map { it.key })
        assertEquals(1, s.verifyExcluded)
        assertEquals(6, s.onNasAtVerification)

        excluded.value = emptyList()
        assertEquals(listOf(4, 2, 3, 0), vm.state.value.run { listOf(pending, this.failed, missing, this.excluded) })
    }

    @Test
    fun `regression - only excluded files that this check found missing are taken out of its missing files`() {
        fun row(id: Int, status: BackupStatus) =
            BackupFileEntity("media:$id", "media", "u", "$id.jpg", "$id.jpg", 1, 1, 1, status, "s", "/photo/$id.jpg")
        fun fact(id: Int, status: BackupStatus, present: Boolean) = NasFact("media:$id", "/photo/$id.jpg", "s", status, present)
        val facts = listOf(
            fact(1, BackupStatus.NAS_GONE, false), fact(2, BackupStatus.NAS_GONE, false),
            fact(3, BackupStatus.BOTH_GONE, false), fact(4, BackupStatus.DONE, true),
        )
        // 1 is excluded and missing, 5 was missing before and is in a folder this check did not reach.
        assertEquals(1, excludedMissing(facts, listOf(row(1, BackupStatus.NAS_GONE), row(5, BackupStatus.NAS_GONE), row(6, BackupStatus.PENDING))))
    }
}
