// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ConflatedRunsTest {
    private var started = 0
    private val failures = mutableListOf<Exception>()

    @Test
    fun `at most one runs and one waits, however often it is asked for`() = runTest {
        val first = CompletableDeferred<Unit>()
        val runs = ConflatedRuns(backgroundScope, { failures += it }) {
            started++
            first.await()
        }
        runs.request()
        runCurrent()
        repeat(20) {
            runs.request()
            runCurrent()
        }
        assertEquals(1, started)

        first.complete(Unit)
        runCurrent()
        assertEquals(2, started)
        runs.request()
        runCurrent()
        assertEquals(3, started)
    }

    @Test
    fun `a failure is reported and does not end later runs`() = runTest {
        val runs = ConflatedRuns(backgroundScope, { failures += it }) {
            started++
            throw IOException("no")
        }
        repeat(2) {
            runs.request()
            runCurrent()
        }
        assertEquals(2, started)
        assertEquals(2, failures.size)
    }
}
