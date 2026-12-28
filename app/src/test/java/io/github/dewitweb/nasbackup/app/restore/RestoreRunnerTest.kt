// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.core.backup.InMemoryUploadIndex
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import kotlin.random.Random

class RestoreRunnerTest {
    private val nas = FakeNas()
    private val phone = FakePhoneMediaStore()
    private val restorer = PhoneRestorer(phone, "/photo", { emptyList() }, InMemoryUploadIndex())
    private val a = "/photo/Camera/2026/03/a.jpg"
    private val b = "/photo/Camera/2026/03/b.mp4"
    private val c = "/photo/Screenshots/2026/03/c.png"

    init {
        nas.put(a, Random(1).nextBytes(150_000))
        nas.put(b, Random(2).nextBytes(150_000))
        nas.put(c, Random(3).nextBytes(1_000))
    }

    @Test
    fun `a failing file does not stop the others`() = runTest {
        phone.files["Pictures/Screenshots/c.png"] = nas.files.getValue(c).copyOf()
        val missing = "/photo/Camera/2026/03/gone.jpg"
        val notMedia = "/photo/Camera/2026/03/notes.txt"
        nas.put(notMedia, byteArrayOf(1))

        val confirmed = mutableListOf<String>()

        val report = RestoreRunner(nas::connect, restorer, onRestored = { confirmed += it }).run(listOf(missing, a, notMedia, b, c))

        assertEquals(2, report.restored)
        assertEquals(1, report.alreadyOnPhone)
        assertEquals(listOf(missing, notMedia), report.failed)
        assertNull(report.stoppedBy)
        assertArrayEquals(nas.files.getValue(a), phone.files["DCIM/Camera/a.jpg"])
        assertArrayEquals(nas.files.getValue(b), phone.files["DCIM/Camera/b.mp4"])
        // Only files confirmed on the phone may end the queued NAS deletes of their NAS file.
        assertEquals(listOf(a, b, c), confirmed)
    }

    @Test
    fun `regression - reconnects when the connection drops and completes the file`() = runTest {
        var connects = 0
        val connect = { if (connects++ == 0) DyingRemoteFs(nas.connect(), afterBytes = 100_000) else nas.connect() }

        val report = RestoreRunner(connect, restorer).run(listOf(a, b))

        assertEquals(2, report.restored)
        assertTrue(report.failed.isEmpty())
        assertArrayEquals(nas.files.getValue(a), phone.files["DCIM/Camera/a.jpg"])
    }

    @Test
    fun `stops and keeps the rest when the NAS cannot be reached`() = runTest {
        var connects = 0
        val connect = {
            if (connects++ == 0) DyingRemoteFs(nas.connect(), afterBytes = 160_000) else throw RemoteFsException("unreachable")
        }

        val report = RestoreRunner(connect, restorer).run(listOf(a, b, c))

        assertEquals(1, report.restored)
        assertEquals(listOf(b, c), report.notProcessed)
        assertTrue(report.stoppedBy is RemoteFsException)
        assertTrue(phone.pendingItems.isEmpty())
    }

    /** A connection that dies completely after [afterBytes] bytes were read. */
    private class DyingRemoteFs(private val fs: RemoteFs, private val afterBytes: Int) : RemoteFs by fs {
        private var read = 0

        private fun check() {
            if (read >= afterBytes) throw RemoteFsException("connection lost")
        }

        override fun stat(path: String): RemoteEntry? = check().let { fs.stat(path) }

        override fun openRead(path: String, offset: Long): InputStream {
            check()
            val inner = fs.openRead(path, offset)
            return object : InputStream() {
                override fun read(): Int = throw UnsupportedOperationException()

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    check()
                    val n = inner.read(b, off, minOf(len, afterBytes - read))
                    if (n > 0) read += n
                    return n
                }
            }
        }
    }
}
