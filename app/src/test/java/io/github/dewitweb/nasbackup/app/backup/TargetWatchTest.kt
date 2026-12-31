// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class TargetWatchTest {
    private val old = NasSettings(
        addresses = listOf(NasAddress("nas")), username = "u", password = "p", hostKeyFingerprint = "SHA256:x", photoBaseDir = "/old",
    )
    private val new = old.copy(photoBaseDir = "/new")
    private val settings = MutableStateFlow(old)
    private val lock = Mutex()
    private val runs = mutableListOf<NasSettings>()

    @Test
    fun `another target stops the run, frees the lock for who waits and starts again with the new settings`() = runTest(UnconfinedTestDispatcher()) {
        val order = mutableListOf<String>()
        val result = async {
            runForCurrentTarget(lock, settings, onRestart = { order += "restart" }) { used ->
                order += "run ${used.photoBaseDir}"
                try {
                    if (used == old) awaitCancellation()
                } finally {
                    order += "end ${used.photoBaseDir}"
                }
                "done"
            }
        }
        launch { lock.withLock { order += "restore" } }

        settings.value = new

        assertEquals("done", result.await())
        assertEquals(listOf("run /old", "end /old", "restart", "restore", "run /new", "end /new"), order)
        assertFalse(lock.isLocked)
    }

    @Test
    fun `other changed settings do not stop a run and its normal end frees the lock`() = runTest(UnconfinedTestDispatcher()) {
        val finish = CompletableDeferred<String>()
        val result = async { runForCurrentTarget(lock, settings) { runs += it; finish.await() } }

        settings.value = old.copy(wifiOnly = false)
        settings.value = old.copy(includeVideos = false, folders = listOf(BackupFolder("content://t", "T")), photoBaseDir = "/old/")
        assertTrue(result.isActive)
        finish.complete("done")

        assertEquals("done", result.await())
        assertEquals(listOf(old), runs)
        assertFalse(lock.isLocked)
    }

    @Test
    fun `a changed shared folder stops the run and starts it again with the new settings`() = runTest(UnconfinedTestDispatcher()) {
        val shared = old.copy(sharedDir = "/old/Shared")
        val result = async { runForCurrentTarget(lock, settings) { runs += it; if (it == old) awaitCancellation() else "done" } }

        settings.value = shared

        assertEquals("done", result.await())
        assertEquals(listOf(old, shared), runs)
        assertFalse(lock.isLocked)
    }

    @Test
    fun `a new target that is not valid also stops the run and does not loop`() = runTest(UnconfinedTestDispatcher()) {
        val result = async { runForCurrentTarget(lock, settings) { runs += it; if (it == old) awaitCancellation() else "not configured" } }

        settings.value = old.copy(photoBaseDir = "/a/../b")

        assertEquals("not configured", result.await())
        assertEquals(2, runs.size)
    }

    @Test
    fun `a stop from outside ends the run without starting again, also right after a target change`() = runTest(UnconfinedTestDispatcher()) {
        for (changeFirst in listOf(false, true)) {
            settings.value = old
            runs.clear()
            val stopping = CompletableDeferred<Unit>()
            val job = launch {
                runForCurrentTarget(lock, settings) {
                    runs += it
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { stopping.await() }
                    }
                }
            }
            if (changeFirst) settings.value = new
            job.cancel()
            assertTrue("the lock is kept until the run ended", lock.isLocked)
            stopping.complete(Unit)
            job.join()

            assertEquals(listOf(old), runs)
            assertTrue(job.isCancelled)
            assertFalse(lock.isLocked)
        }
    }

    @Test
    fun `a failing run passes its error on and frees the lock`() = runTest(UnconfinedTestDispatcher()) {
        val failed = runCatching { runForCurrentTarget<String>(lock, settings) { throw IOException("gone") } }
        assertEquals("gone", failed.exceptionOrNull()?.message)
        assertFalse(lock.isLocked)
    }
}
