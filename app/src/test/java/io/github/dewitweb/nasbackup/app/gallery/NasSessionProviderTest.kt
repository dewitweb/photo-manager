// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.media.NasDeleter
import io.github.dewitweb.nasbackup.core.media.RemoveResultUnknown
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NasSessionProviderTest {
    private val nas = FakeNas()
    private var settings = NasSettings(addresses = listOf(NasAddress("nas")), username = "u", password = "p", hostKeyFingerprint = "SHA256:a")

    @Test
    fun `reuses the connection while the settings stay the same and reconnects after they change`() = runTest {
        val provider = NasSessionProvider({ settings }, backgroundScope, { { nas.connect() } }, StandardTestDispatcher(testScheduler))
        provider.use { it.stat("/") }
        provider.use { it.stat("/") }
        assertEquals(1, nas.connects)

        settings = settings.copy(hostKeyFingerprint = "SHA256:b")
        provider.use { it.stat("/") }
        assertEquals(2, nas.connects)
    }

    @Test
    fun `incomplete settings are reported without connecting`() = runTest {
        val provider = NasSessionProvider({ NasSettings() }, backgroundScope, { { nas.connect() } }, StandardTestDispatcher(testScheduler))
        assertTrue(runCatching { provider.use { } }.exceptionOrNull() is NasNotConfiguredException)
        assertEquals(0, nas.connects)
    }

    @Test
    fun `regression - a remove whose answer is lost is never sent again to a file that is new by then`() = runTest {
        nas.put("/p/a.jpg", byteArrayOf(1))
        val removed = mutableListOf<String>()
        val connect = {
            val base = nas.connect()
            object : RemoteFs by base {
                override fun removeFile(path: String) {
                    base.removeFile(path)
                    removed += path
                    // The NAS did it, a new file takes the name, and the answer is lost with the connection.
                    nas.put(path, byteArrayOf(2))
                    base.close()
                    throw RemoteFsException("connection dropped")
                }
            }
        }
        val provider = NasSessionProvider({ settings }, backgroundScope, { connect }, StandardTestDispatcher(testScheduler))
        // The shared connection is in use already, so it would reconnect and repeat.
        provider.use { it.stat("/") }

        val error = runCatching { provider.useOwn { NasDeleter().delete(it, "/p/a.jpg") } }.exceptionOrNull()

        assertTrue("$error", error is RemoveResultUnknown)
        assertEquals(listOf("/p/a.jpg"), removed)
        assertArrayEquals(byteArrayOf(2), nas.files["/p/a.jpg"])
    }

    @Test
    fun `a connect that hangs ends in time, runs nothing and is closed when it comes`() = runBlocking {
        val answer = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val connect = {
            answer.await()
            val base = nas.connect()
            object : RemoteFs by base {
                override fun close() {
                    base.close()
                    closed.countDown()
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob())
        val provider = NasSessionProvider({ settings }, scope, { connect }, connectLimitMillis = 50)
        var ran = false

        val error = runCatching { provider.useOwn { ran = true } }.exceptionOrNull()

        assertTrue("$error", error is RemoteFsException)
        answer.countDown()
        assertTrue(closed.await(10, TimeUnit.SECONDS))
        assertFalse(ran)
        scope.cancel()
    }
}
