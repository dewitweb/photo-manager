// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.media.RecycleBin
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RecycleBinLookupTest {
    private val path = "/home/Photos/a.jpg"
    private val nas = FakeNas().apply { dirs += "/home/#recycle" }
    private val settings = NasSettings(listOf(NasAddress("nas.local")), "w", "p", photoBaseDir = "/home/Photos")
    private val scope = CoroutineScope(SupervisorJob())
    private val release = CountDownLatch(1)

    @After
    fun tearDown() {
        release.countDown()
        scope.cancel()
    }

    /** With [hanging], a stat gives no answer until the connection is closed, or with [ignoresClose] not even then. */
    private inner class Connection(
        private val base: RemoteFs,
        private val hanging: Boolean = false,
        private val ignoresClose: Boolean = false,
    ) : RemoteFs by base {
        val asked = CountDownLatch(1)
        val closed = CountDownLatch(1)

        override fun stat(path: String) = if (!hanging) {
            base.stat(path)
        } else {
            asked.countDown()
            (if (ignoresClose) release else closed).await()
            throw RemoteFsException("connection closed")
        }

        override fun close() {
            closed.countDown()
            base.close()
        }
    }

    private fun sessions(connect: () -> RemoteFs) = NasSessionProvider({ settings }, scope, { connect })

    private suspend fun find(limitMs: Long, connect: () -> RemoteFs) =
        withTimeout(10_000) { RecycleBinLookup(sessions(connect), scope, limitMs).find(path) }

    @Test
    fun `the lookup uses its own connection and closes it`() = runBlocking {
        val connections = mutableListOf<Connection>()
        val sessions = sessions { Connection(nas.connect()).also { connections += it } }
        sessions.use { it.stat("/") }
        assertEquals(RecycleBin.FOUND, RecycleBinLookup(sessions, scope).find(path))
        assertEquals(2, connections.size)
        assertTrue(connections[1].closed.await(10, TimeUnit.SECONDS))
        assertEquals(1L, connections[0].closed.count)
    }

    @Test
    fun `a NAS that cannot be reached is unknown`() = runBlocking {
        assertEquals(RecycleBin.UNKNOWN, find(5_000) { throw RemoteFsException("offline") })
    }

    @Test
    fun `a connect without an answer is unknown in time and is closed when it comes`() = runBlocking {
        val late = Connection(nas.connect())
        assertEquals(RecycleBin.UNKNOWN, find(100) { release.await(); late })
        release.countDown()
        assertTrue(late.closed.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun `a stat without an answer is unknown in time and its connection is closed`() = runBlocking {
        val connection = Connection(nas.connect(), hanging = true)
        assertEquals(RecycleBin.UNKNOWN, find(100) { connection })
        assertTrue(connection.closed.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun `a stat that ignores the closed connection is left behind`() = runBlocking {
        assertEquals(RecycleBin.UNKNOWN, find(100) { Connection(nas.connect(), hanging = true, ignoresClose = true) })
    }

    @Test
    fun `a caller that stops does not wait and closes the connection`() = runBlocking {
        val connection = Connection(nas.connect(), hanging = true, ignoresClose = true)
        val find = scope.async { find(60_000) { connection } }
        assertTrue(connection.asked.await(10, TimeUnit.SECONDS))
        withTimeout(10_000) { find.cancelAndJoin() }
        assertTrue(connection.closed.await(10, TimeUnit.SECONDS))
    }
}
