// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.indexing.NasIndexBinding
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OriginalReaderTest {
    private val path = "/photo/a.jpg"
    private val nas = FakeNas().apply { put(path, byteArrayOf(1, 2, 3)) }
    private val settings = NasSettings(listOf(NasAddress("nas.local")), "w", "p", photoBaseDir = "/photo")
    private val binding = NasIndexBinding("scope", "/photo", "/photo", 0)
    private val scope = CoroutineScope(SupervisorJob())
    private val release = CountDownLatch(1)

    @After
    fun tearDown() {
        release.countDown()
        scope.cancel()
    }

    /** A connection whose reads give no byte until it is closed when [hangingRead]. */
    private inner class Connection(private val base: RemoteFs, private val hangingRead: Boolean = false) : RemoteFs by base {
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)

        override fun lstat(path: String) =
            base.stat(path)?.let { RemoteNode(if (it.isDirectory) RemoteNodeType.DIRECTORY else RemoteNodeType.FILE, it.size, it.modifiedAt) }

        override fun openRead(path: String, offset: Long): InputStream {
            if (!hangingRead) return base.openRead(path, offset)
            reading.countDown()
            closed.await()
            throw RemoteFsException("connection closed")
        }

        override fun close() {
            closed.countDown()
            base.close()
        }
    }

    private fun reader(stallMs: Long = 60_000, connect: () -> RemoteFs) =
        OriginalReader(NasSessionProvider({ settings }, scope, { connect }, connectLimitMillis = 500), { true }, stallMs, pollMs = 10)

    private suspend fun inTime(reader: OriginalReader): Result<OriginalContent?>? {
        val read = scope.async { runCatching { reader.read(binding, path) } }
        return withTimeoutOrNull(10_000) { read.await() }
    }

    @Test
    fun `the content is read and the connection is closed`() = runBlocking {
        val connection = Connection(nas.connect())
        val content = reader { connection }.read(binding, path)!!
        assertEquals(path to 3L, content.path to content.size)
        assertTrue(connection.closed.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun `regression - a connect without an answer ends in time and approves nothing`() = runBlocking {
        val result = inTime(reader { release.await(); Connection(nas.connect()) })
        assertNotNull(result)
        assertNull(result!!.getOrThrow())
    }

    @Test
    fun `a connect that fails approves nothing`() = runBlocking {
        assertNull(reader { throw RemoteFsException("offline") }.read(binding, path))
    }

    @Test
    fun `a read that stalls is closed and approves nothing`() = runBlocking {
        val result = inTime(reader(stallMs = 100) { Connection(nas.connect(), hangingRead = true) })
        assertNotNull(result)
        assertNull(result!!.getOrThrow())
    }

    @Test
    fun `a caller that stops closes a read that hangs`() = runBlocking {
        val connection = Connection(nas.connect(), hangingRead = true)
        val read = scope.async { reader { connection }.read(binding, path) }
        assertTrue(connection.reading.await(10, TimeUnit.SECONDS))
        withTimeout(10_000) { read.cancelAndJoin() }
        assertEquals(0L, connection.closed.count)
    }
}
