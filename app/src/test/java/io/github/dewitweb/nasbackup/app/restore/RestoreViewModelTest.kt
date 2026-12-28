// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RestoreViewModelTest {
    private val running = MutableStateFlow<RestoreProgress?>(null)
    private val finished = MutableStateFlow<RestoreSummary?>(null)

    /** Stands in for the saved dismissal, shared by view models as after an app restart. */
    private val savedDismissedAt = MutableStateFlow(Long.MIN_VALUE)

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = RestoreViewModel(
        running = running,
        finished = finished,
        dismissedAt = savedDismissedAt,
        setDismissedAt = { savedDismissedAt.value = it },
    )

    @Test
    fun `regression - opening the app or returning to it resumes kept restore lists without any restore page and shows progress`() = runTest {
        var resumed = 0
        val vm = RestoreViewModel(running = running, resumeKept = { resumed++ })
        assertEquals(0, resumed)
        vm.resume()
        vm.resume()
        assertEquals(2, resumed)
        running.value = RestoreProgress(1, 2)
        assertEquals(RestoreProgress(1, 2), vm.state.value.running)
    }

    @Test
    fun `regression - a dismissed restore result stays hidden after a restart, and a later one shows again`() = runTest {
        val vm = vm()
        finished.value = RestoreSummary("Teruggezet: 0. Stond al op de telefoon: 2. Mislukt: 0.", 10)
        assertEquals(10L, vm.state.value.finished?.finishedAt)

        vm.dismissFinished()
        assertNull(vm.state.value.finished)
        assertEquals(10L, savedDismissedAt.value)

        val restarted = vm()
        assertNull(restarted.state.value.finished)

        finished.value = RestoreSummary("Teruggezet: 1. Stond al op de telefoon: 0. Mislukt: 0.", 20)
        assertEquals(20L, restarted.state.value.finished?.finishedAt)
    }
}
