// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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

@OptIn(ExperimentalCoroutinesApi::class)
class RestoreViewModelTest {
    private val nas = FakeNas()
    private var failure: Exception? = null
    private val started = mutableListOf<List<String>>()
    private val running = MutableStateFlow<RestoreProgress?>(null)

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = RestoreViewModel(
        walk = { walker -> failure?.let { throw it } ?: nas.connect().use { walker.next(it, minMedia = 1) } },
        startRestore = { started += it },
        running = running,
    )

    @Test
    fun `tapping files selects and deselects them`() = runTest {
        val vm = vm()
        vm.toggle("/photo/Camera/2026/03/a.jpg")
        vm.toggle("/photo/Camera/2026/03/b.jpg")
        assertEquals(2, vm.state.value.count)
        vm.toggle("/photo/Camera/2026/03/a.jpg")
        assertEquals(setOf("/photo/Camera/2026/03/b.jpg"), vm.state.value.selected)
    }

    @Test
    fun `selecting a whole folder adds all media in it and its subfolders`() = runTest {
        nas.put("/photo/Camera/2026/03/a.jpg", byteArrayOf(1))
        nas.put("/photo/Camera/2026/04/b.mp4", byteArrayOf(2))
        nas.put("/photo/Camera/2026/04/notes.txt", byteArrayOf(3))
        nas.put("/photo/Camera/c.jpg", byteArrayOf(4))
        nas.put("/photo/WhatsApp/2026/03/w.jpg", byteArrayOf(5))
        val vm = vm()
        vm.toggle("/photo/WhatsApp/2026/03/w.jpg")

        vm.selectFolder("/photo/Camera")

        assertEquals(
            setOf("/photo/Camera/2026/03/a.jpg", "/photo/Camera/2026/04/b.mp4", "/photo/Camera/c.jpg", "/photo/WhatsApp/2026/03/w.jpg"),
            vm.state.value.selected,
        )
        assertEquals(4, vm.state.value.count)
        assertFalse(vm.state.value.collecting)
    }

    @Test
    fun `an unreachable NAS while selecting a folder keeps the selection and reports it`() = runTest {
        val vm = vm()
        vm.toggle("/photo/a.jpg")
        failure = RemoteFsException("timeout")
        vm.selectFolder("/photo")
        assertTrue(vm.state.value.collectFailed)
        assertEquals(setOf("/photo/a.jpg"), vm.state.value.selected)
    }

    @Test
    fun `starting hands the selection to the background restore and clears it`() = runTest {
        val vm = vm()
        vm.start()
        assertTrue(started.isEmpty())

        vm.toggle("/photo/b.jpg")
        vm.toggle("/photo/a.jpg")
        vm.start()
        assertEquals(listOf(listOf("/photo/a.jpg", "/photo/b.jpg")), started)
        assertEquals(0, vm.state.value.count)
        assertEquals(2, vm.state.value.started)

        running.value = RestoreProgress(1, 2)
        assertEquals(RestoreProgress(1, 2), vm.state.value.running)
        vm.dismissStarted()
        assertNull(vm.state.value.started)
    }
}
