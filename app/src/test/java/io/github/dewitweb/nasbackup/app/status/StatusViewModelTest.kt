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
    fun `verify shows the result and only starts a backup when files were missing`() = runTest {
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.verifyNas()
        assertEquals(verifyResult, vm.state.value.verifyResult)
        assertTrue(started.isEmpty())

        verifyResult = VerifyResult.Checked(checked = 5, missing = 2)
        vm.verifyNas()
        assertEquals(verifyResult, vm.state.value.verifyResult)
        assertFalse(vm.state.value.verifying)
        assertEquals(listOf(complete), started)
    }
}
