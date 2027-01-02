// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NasCheckRunsTest {
    private val home = NasSettings(addresses = listOf(NasAddress("nas")), username = "u", password = "p", photoBaseDir = "/photo")
    private val other = home.copy(photoBaseDir = "/other")
    private val settings = MutableStateFlow(home)
    private val good = NasCheck(VerifyResult.Checked(5, 0))
    private var answer: suspend () -> NasCheck = { good }

    private var now = 1_000L

    private fun TestScope.runs() =
        NasCheckRuns(settings, CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)), clock = { now }) { answer() }

    @Test
    fun `a failed check goes to its caller only and keeps the last complete one`() = runTest {
        val runs = runs()
        runs.run(home)
        for (failed in listOf(VerifyResult.Unreachable, VerifyResult.NeedsUser)) {
            answer = { NasCheck(failed) }
            assertEquals(failed, runs.run(home).result)
            assertSame(good, runs.latest.value!!.check)
        }
        assertFalse(runs.completeAfter(1))
    }

    @Test
    fun `a check of other settings, or during which they changed and changed back, is not kept`() = runTest {
        val runs = runs()
        runs.run(other)
        assertNull(runs.latest.value)

        answer = {
            settings.value = other
            settings.value = home
            good
        }
        runs.run(home)
        assertNull(runs.latest.value)
        answer = { good }
        runs.run(home)
        settings.value = home.copy(wifiOnly = false)
        assertSame(good, runs.latest.value!!.check)
        settings.value = other
        assertNull(runs.latest.value)
    }

    @Test
    fun `a complete check keeps the time it ended, also after a later one that failed`() = runTest {
        val runs = runs()
        answer = { now = 5_000; good }
        runs.run(home)
        assertEquals(5_000L, runs.latest.value!!.endedAt)

        answer = { now = 9_000; NasCheck(VerifyResult.Unreachable) }
        runs.run(home)
        assertEquals(5_000L, runs.latest.value!!.endedAt)
    }

    @Test
    fun `checks run one at a time, so the newest one stays`() = runTest(UnconfinedTestDispatcher()) {
        val runs = runs()
        val first = CompletableDeferred<NasCheck>()
        answer = { first.await() }
        val slow = launch { runs.run(home) }
        val newer = NasCheck(VerifyResult.Checked(4, 1))
        answer = { newer }
        val fast = async { runs.run(home) }
        assertEquals(1, runs.started)
        assertFalse(fast.isCompleted)

        first.complete(good)
        slow.join()
        fast.await()
        assertSame(newer, runs.latest.value!!.check)
        assertTrue(runs.completeAfter(1))
        assertFalse(runs.completeAfter(2))
    }
}
