// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.ZoneId
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class BackupRunnerTest {
    private val nas = FakeNas()
    private val photos = DateTargetStrategy("/photo", ZoneId.of("UTC"))
    private val retry = RetryPolicy(maxAttemptsPerFile = 3, maxReconnects = 2, initialBackoffMillis = 1_000, maxBackoffMillis = 8_000)
    private val runner = BackupRunner(nas::connect, UploadEngine(), retry)

    private fun item(name: String, size: Int = 50_000, seed: Int = name.hashCode()): BackupItem {
        val file = TestFile(name, Random(seed).nextBytes(size))
        return BackupItem(file, photos.plan(file))
    }

    private fun stored(item: BackupItem) = nas.files["/photo/2026/03/${item.file.name}"]

    @Test
    fun `backs up all items over a single connection`() = runTest {
        val items = listOf(item("a.jpg"), item("b.jpg"), item("c.jpg"))
        val report = runner.run(items)

        assertTrue(report.isComplete)
        assertEquals(3, report.uploaded.size)
        assertEquals(1, nas.connects)
        items.forEach { assertArrayEquals((it.file as TestFile).data, stored(it)) }
    }

    @Test
    fun `already present items are reported separately`() = runTest {
        val a = item("a.jpg")
        nas.put("/photo/2026/03/a.jpg", (a.file as TestFile).data.copyOf())
        val report = runner.run(listOf(a, item("b.jpg")))
        assertEquals(1, report.alreadyPresent.size)
        assertEquals(1, report.uploaded.size)
    }

    @Test
    fun `regression - one unreadable file does not stop the rest`() = runTest {
        val bad = item("bad.jpg").also { (it.file as TestFile).unreadable = true }
        val report = runner.run(listOf(item("a.jpg"), bad, item("c.jpg")))

        assertEquals(2, report.uploaded.size)
        assertEquals(listOf(bad), report.failed.map { it.first })
        assertTrue(report.failed.single().second is LocalFileException)
        assertNull(report.stopReason)
        assertTrue(!report.isComplete)
    }

    @Test
    fun `regression - unexpected errors fail only that file and the run continues`() = runTest {
        val noAccess = BackupItem(object : LocalFile by TestFile("denied.jpg", ByteArray(10)) {
            override fun open(): InputStream = throw SecurityException("permission revoked")
        }, photos.plan(TestFile("denied.jpg", ByteArray(10))))
        val badClose = BackupItem(object : LocalFile by TestFile("close.jpg", ByteArray(10)) {
            private var opens = 0
            override fun open(): InputStream = object : ByteArrayInputStream(ByteArray(10)) {
                override fun close() {
                    if (++opens > 1) throw IOException("close failed")
                }
            }
        }, photos.plan(TestFile("close.jpg", ByteArray(10))))
        val libraryBug = item("bug.jpg")
        val connect = {
            val inner = nas.connect()
            object : RemoteFs by inner {
                override fun mkdirs(path: String) = inner.mkdirs(path)
                override fun openWrite(path: String, offset: Long): OutputStream =
                    if (path.contains(Sha256.of((libraryBug.file as TestFile).data).take(16))) throw IllegalStateException("library bug")
                    else inner.openWrite(path, offset)
            }
        }
        val ok = item("ok.jpg")

        val report = BackupRunner(connect, UploadEngine(), retry).run(listOf(noAccess, badClose, libraryBug, ok))

        assertEquals(listOf(ok), report.uploaded.map { it.first })
        assertEquals(listOf(noAccess, badClose, libraryBug), report.failed.map { it.first })
        assertTrue(report.failed[0].second is LocalFileException)
        assertTrue(report.failed[1].second is LocalFileException)
        assertNull(report.stopReason)
    }

    @Test
    fun `regression - reconnects after a dropped connection and resumes the same file`() = runTest {
        val big = item("video.mp4", size = 400_000)
        nas.dropAfterBytes = 150_000
        val failures = mutableListOf<Boolean>()
        val listener = object : BackupListener {
            override fun onItemFailed(item: BackupItem, error: Exception, willRetry: Boolean) {
                failures += willRetry
            }
        }

        val report = runner.run(listOf(big, item("after.jpg")), listener)

        assertTrue(report.isComplete)
        assertEquals(listOf(true), failures)
        assertEquals(2, nas.connects)
        assertEquals(150_000L, report.uploaded.first().second.resumedFrom)
        assertArrayEquals((big.file as TestFile).data, stored(big))
        assertEquals(1_000L, currentTime, "waits one backoff before retrying")
    }

    @Test
    fun `gives up on a file after max attempts and continues with the next`() = runTest {
        val alwaysFailing = item("x.jpg")
        val next = item("y.jpg")
        val connect = {
            val inner = nas.connect()
            object : RemoteFs by inner {
                override fun openWrite(path: String, offset: Long) =
                    if (path.contains(Sha256.of((alwaysFailing.file as TestFile).data).take(16))) throw RemoteFsException("disk full")
                    else inner.openWrite(path, offset)
            }
        }
        val report = BackupRunner(connect, UploadEngine(), retry).run(listOf(alwaysFailing, next))

        assertEquals(listOf(alwaysFailing), report.failed.map { it.first })
        assertEquals(listOf(next), report.uploaded.map { it.first })
        assertEquals(1_000L + 2_000L, currentTime, "exponential backoff between attempts")
    }

    @Test
    fun `stops as unreachable when reconnecting keeps failing and keeps the rest pending`() = runTest {
        nas.failConnects = 10
        val items = listOf(item("a.jpg"), item("b.jpg"))
        val report = runner.run(items)

        assertTrue(report.stopReason is StopReason.Unreachable)
        assertEquals(items, report.notProcessed)
        assertEquals(3, nas.connects, "initial attempt + maxReconnects")
        assertEquals(1_000L + 2_000L, currentTime)
    }

    @Test
    fun `recovers when the NAS becomes reachable again`() = runTest {
        nas.failConnects = 2
        val report = runner.run(listOf(item("a.jpg")))
        assertTrue(report.isComplete)
    }

    @Test
    fun `regression - wrong password stops immediately without retries`() = runTest {
        val items = listOf(item("a.jpg"), item("b.jpg"))
        var attempts = 0
        val report = BackupRunner({ attempts++; throw AuthenticationFailedException("bad password") }, UploadEngine(), retry).run(items)

        assertTrue(report.stopReason is StopReason.NeedsUser)
        assertEquals(1, attempts)
        assertEquals(items, report.notProcessed)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `host key mismatch stops immediately`() = runTest {
        val report = BackupRunner({ throw HostKeyMismatchException("a", "b") }, UploadEngine(), retry).run(listOf(item("a.jpg")))
        assertTrue((report.stopReason as StopReason.NeedsUser).error is HostKeyMismatchException)
    }

    @Test
    fun `cancelling aborts the run and keeps partial data for resume`() = runTest {
        val big = item("video.mp4", size = 400_000)
        val gate = object : BackupListener {
            var job: kotlinx.coroutines.Job? = null
            override fun onProgress(item: BackupItem, sent: Long, total: Long) {
                if (sent >= 128_000) job?.cancel()
            }
        }
        val deferred = async { runner.run(listOf(big, item("next.jpg")), gate) }
        gate.job = deferred
        advanceTimeBy(1)
        assertThrows<CancellationException> { deferred.await() }

        assertTrue(nas.files.keys.any { it.endsWith(".part") })
        assertNull(stored(big))
        assertTrue(nas.files.keys.none { it.endsWith("next.jpg") })
    }

    @Test
    fun `retry policy backoff doubles up to the maximum`() {
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L), (1..5).map(retry::backoff))
    }

    @Test
    fun `a skipped item is not started, needs no connection and does not stop the others`() = runTest {
        val a = item("a.jpg")
        val b = item("b.jpg")
        val events = mutableListOf<String>()
        val listener = object : BackupListener {
            override fun onItemStarted(item: BackupItem, index: Int, total: Int) { events += "start ${item.file.name}" }
            override fun onItemSkipped(item: BackupItem) { events += "skip ${item.file.name}" }
        }
        val none = runner.run(listOf(a), listener) { true }
        assertEquals(0, nas.connects)
        assertTrue(none.isComplete)

        val report = runner.run(listOf(a, b), listener) { it == a }
        assertEquals(listOf(b), report.uploaded.map { it.first })
        assertEquals(listOf("skip a.jpg", "skip a.jpg", "start b.jpg"), events)
        assertNull(stored(a))
    }

    @Test
    fun `an item skipped while the NAS cannot be reached is not uploaded once it can`() = runTest {
        val a = item("a.jpg")
        nas.failConnects = 1
        val report = runner.run(listOf(a, item("b.jpg")), skip = { it == a && currentTime >= 500 })
        assertEquals(listOf("b.jpg"), report.uploaded.map { it.first.file.name })
        assertTrue(report.failed.isEmpty())
        assertNull(stored(a))
    }

    @Test
    fun `an item skipped while the connection is made is not uploaded`() = runTest {
        val a = item("a.jpg")
        var skip = false
        val connect = { nas.connect().also { skip = true } }
        val report = BackupRunner(connect, UploadEngine(), retry).run(listOf(a), skip = { skip })
        assertTrue(report.isComplete && report.uploaded.isEmpty())
        assertNull(stored(a))
    }

    @Test
    fun `an item skipped before its retry is not failed, and a started upload finishes`() = runTest {
        val big = item("video.mp4", size = 400_000)
        nas.dropAfterBytes = 150_000
        val finals = mutableListOf<Boolean>()
        val listener = object : BackupListener {
            override fun onItemFailed(item: BackupItem, error: Exception, willRetry: Boolean) { finals += willRetry }
        }
        val report = runner.run(listOf(big), listener) { currentTime >= 500 }
        assertEquals(listOf(true), finals)
        assertTrue(report.isComplete && report.uploaded.isEmpty())
        assertNull(stored(big))

        var sent = false
        val progress = object : BackupListener {
            override fun onProgress(item: BackupItem, sent_: Long, total: Long) { sent = true }
        }
        assertEquals(1, runner.run(listOf(item("s.jpg")), progress) { sent }.uploaded.size)
    }
}
