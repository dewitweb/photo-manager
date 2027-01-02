// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class NasCheckTriggerTest {
    private val busy = MutableStateFlow(false)
    private var started = 0L
    private var complete = 0L
    private var allowed = true
    private var checks = 0
    private val failures = mutableListOf<Exception>()
    private var check: suspend () -> Unit = {}

    private fun TestScope.trigger(pauseMs: Long = 0) = NasCheckTrigger(
        backgroundScope, busy, started = { started }, completeAfter = { complete > it }, allowed = { allowed },
        check = {
            val number = ++started
            checks++
            check()
            complete = number
        },
        onFailed = { failures += it }, quietMs = 3_000, pauseMs = pauseMs,
    ).also { runCurrent() }

    @Test
    fun `ten deletes shortly after each other give one check, when it is quiet`() = runTest {
        val trigger = trigger()
        repeat(10) {
            trigger.request()
            advanceTimeBy(2_000)
        }
        assertEquals(0, checks)
        advanceTimeBy(1_001)
        assertEquals(1, checks)
        advanceTimeBy(600_000)
        assertEquals(1, checks)
    }

    @Test
    fun `a delete every 15 seconds does not give a check each, and the last one is still checked`() = runTest {
        val trigger = trigger(pauseMs = 60_000)
        trigger.request()
        advanceTimeBy(3_001)
        assertEquals(1, checks)
        repeat(12) {
            advanceTimeBy(15_000)
            trigger.request()
        }
        assertTrue("$checks", checks in 3..4)

        val before = checks
        advanceTimeBy(63_001)
        assertEquals(before + 1, checks)
        advanceTimeBy(600_000)
        assertEquals(before + 1, checks)
    }

    @Test
    fun `without a delete nothing is checked`() = runTest {
        trigger()
        busy.value = true
        busy.value = false
        advanceTimeBy(600_000)
        assertEquals(0, checks)
    }

    @Test
    fun `a check waits for deletes and backups that are not ready, and again for the deletes they report`() = runTest {
        val trigger = trigger()
        busy.value = true
        trigger.request()
        advanceTimeBy(600_000)
        assertEquals(0, checks)

        trigger.request()
        busy.value = false
        advanceTimeBy(2_999)
        assertEquals(0, checks)
        advanceTimeBy(3_002)
        assertEquals(1, checks)
    }

    @Test
    fun `a delete during a check gives one more check after it`() = runTest {
        val first = CompletableDeferred<Unit>()
        check = { first.await() }
        val trigger = trigger()
        trigger.request()
        advanceTimeBy(3_001)
        repeat(3) {
            trigger.request()
            advanceTimeBy(5_000)
        }
        assertEquals(1, checks)

        first.complete(Unit)
        advanceTimeBy(60_000)
        assertEquals(2, checks)
    }

    @Test
    fun `a complete check by something else that started after the delete is enough`() = runTest {
        val trigger = trigger()
        busy.value = true
        trigger.request()
        advanceTimeBy(10_000)
        complete = ++started
        busy.value = false
        advanceTimeBy(60_000)
        assertEquals(0, checks)
    }

    @Test
    fun `a check that started before the delete, or that failed, is not enough`() = runTest {
        val trigger = trigger()
        val before = ++started
        trigger.request()
        complete = before
        started++
        advanceTimeBy(60_000)
        assertEquals(1, checks)
    }

    @Test
    fun `when the NAS may not be contacted the request ends, and the next delete asks again`() = runTest {
        allowed = false
        val trigger = trigger()
        trigger.request()
        advanceTimeBy(60_000)
        allowed = true
        advanceTimeBy(60_000)
        assertEquals(0, checks)

        trigger.request()
        advanceTimeBy(3_001)
        assertEquals(1, checks)
    }

    @Test
    fun `an unexpected error does not end later checks`() = runTest {
        check = { throw IOException("no") }
        val trigger = trigger()
        trigger.request()
        advanceTimeBy(60_000)
        trigger.request()
        advanceTimeBy(60_000)
        assertEquals(2, checks)
        assertEquals(2, failures.size)
    }
}
