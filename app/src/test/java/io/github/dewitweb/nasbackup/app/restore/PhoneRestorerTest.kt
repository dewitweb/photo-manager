package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.core.backup.DateTargetStrategy
import io.github.dewitweb.nasbackup.core.backup.InMemoryUploadIndex
import io.github.dewitweb.nasbackup.core.backup.LocalFileException
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.backup.UploadEngine
import io.github.dewitweb.nasbackup.core.backup.UploadResult
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

class PhoneRestorerTest {
    private val nas = FakeNas()
    private val phone = FakePhoneMediaStore()
    private val index = InMemoryUploadIndex()
    private val backedUp = mutableMapOf<String, List<String>>()
    private val restorer = PhoneRestorer(phone, "/photo/Telefoon", { backedUp[it].orEmpty() }, index)
    private val path = "/photo/Telefoon/WhatsApp/2026/03/IMG-1.jpg"
    private val data = Random(3).nextBytes(200_000)

    private suspend fun restore(fs: RemoteFs = nas.connect(), progress: (Long, Long) -> Unit = { _, _ -> }) =
        fs.use { restorer.restore(it, path, progress) }

    @Test
    fun `restores a NAS photo into its original folder and records it in the content index`() = runTest {
        nas.put(path, data)
        assertEquals(RestoreOutcome.RESTORED, restore())
        assertArrayEquals(data, phone.files["Pictures/WhatsApp/IMG-1.jpg"])
        assertTrue(phone.pendingItems.isEmpty())
        assertEquals(path, index.findPath(Sha256.of(data)))
    }

    @Test
    fun `regression - restoring keeps the capture date recorded at backup time`() = runTest {
        nas.put(path, data)
        index.record(Sha256.of(data), path, data.size.toLong(), 7_000)
        assertEquals(RestoreOutcome.RESTORED, restore())
        assertEquals(7_000L, index.capturedAt(Sha256.of(data)))
    }

    @Test
    fun `skips a file whose backed-up original is still on the phone, but not when that original is gone`() = runTest {
        nas.put(path, data)
        backedUp[path] = listOf("content://media/1")
        phone.existingUris += "content://media/1"
        assertEquals(RestoreOutcome.ALREADY_ON_PHONE, restore())
        assertTrue(phone.files.isEmpty())

        phone.existingUris.clear()
        assertEquals(RestoreOutcome.RESTORED, restore())
    }

    @Test
    fun `skips a file when the target folder has one with the same name and size`() = runTest {
        nas.put(path, data)
        phone.files["Pictures/WhatsApp/IMG-1.jpg"] = data.copyOf()
        assertEquals(RestoreOutcome.ALREADY_ON_PHONE, restore())
        assertTrue(phone.pendingItems.isEmpty())

        phone.files["Pictures/WhatsApp/IMG-1.jpg"] = data.copyOf(10)
        assertEquals(RestoreOutcome.RESTORED, restore())
    }

    @Test
    fun `regression - restoring the same NAS file twice yields one phone file when MediaStore renamed it`() = runTest {
        nas.put(path, data)
        phone.files["Pictures/WhatsApp/IMG-1.jpg"] = byteArrayOf(1, 2, 3)

        assertEquals(RestoreOutcome.RESTORED, restore())
        assertArrayEquals(data, phone.files["Pictures/WhatsApp/IMG-1 (1).jpg"])
        assertEquals(RestoreOutcome.ALREADY_ON_PHONE, restore())
        assertEquals(setOf("Pictures/WhatsApp/IMG-1.jpg", "Pictures/WhatsApp/IMG-1 (1).jpg"), phone.files.keys)
    }

    @Test
    fun `renamed names are recognized only for the MediaStore clash pattern`() {
        assertTrue(MediaStoreNames.isSameOrRenamed("IMG-1 (12).jpg", "IMG-1.jpg"))
        assertTrue(MediaStoreNames.isSameOrRenamed("clip (1)", "clip"))
        assertFalse(MediaStoreNames.isSameOrRenamed("IMG-1 (a).jpg", "IMG-1.jpg"))
        assertFalse(MediaStoreNames.isSameOrRenamed("IMG-1 ().jpg", "IMG-1.jpg"))
        assertFalse(MediaStoreNames.isSameOrRenamed("IMG-10.jpg", "IMG-1.jpg"))
        assertFalse(MediaStoreNames.isSameOrRenamed("IMG-1 (1).png", "IMG-1.jpg"))
    }

    @Test
    fun `regression - a failed write removes the unfinished phone item`() = runTest {
        nas.put(path, data)
        phone.failWriteAt = 50_000
        try {
            restore()
            fail("expected a failure")
        } catch (_: LocalFileException) {
        }
        assertTrue(phone.pendingItems.isEmpty())
        assertTrue(phone.files.isEmpty())
        assertNull(index.findPath(Sha256.of(data)))
    }

    @Test
    fun `regression - a broken NAS connection removes the unfinished phone item`() = runTest {
        nas.put(path, data)
        try {
            restore(breakingReads(nas.connect(), after = 70_000))
            fail("expected a failure")
        } catch (_: RemoteFsException) {
        }
        assertTrue(phone.pendingItems.isEmpty())
        assertTrue(phone.files.isEmpty())
    }

    @Test
    fun `a stopped restore keeps its data and the next run resumes it`() = runTest {
        nas.put(path, data)
        try {
            restore { received, _ -> if (received >= 100_000) throw CancellationException("stopped") }
            fail("expected cancellation")
        } catch (_: CancellationException) {
        }
        assertTrue(phone.pendingItems.values.single().size >= 100_000)

        var first = -1L
        restore { received, _ -> if (first < 0) first = received }
        assertTrue("resumed from $first", first >= 100_000)
        assertArrayEquals(data, phone.files["Pictures/WhatsApp/IMG-1.jpg"])
    }

    @Test
    fun `a restored file is not uploaded again by the next backup`() = runTest {
        nas.put(path, data)
        restore()
        val filesOnNas = nas.files.keys.toSet()

        // The restored copy gets a new capture date on the phone, so its planned NAS path differs from the original.
        val restored = TestFile("IMG-1.jpg", phone.files.getValue("Pictures/WhatsApp/IMG-1.jpg"), Instant.parse("2027-01-05T10:00:00Z"), category = "WhatsApp")
        val plan = DateTargetStrategy("/photo/Telefoon", ZoneId.of("UTC")).plan(restored)
        val result = nas.connect().use { UploadEngine(index).upload(it, restored, plan) }

        assertTrue(result is UploadResult.AlreadyPresent)
        assertEquals(path, result.remotePath)
        assertEquals(filesOnNas, nas.files.keys)
    }

    private fun breakingReads(fs: RemoteFs, after: Int) = object : RemoteFs by fs {
        override fun openRead(path: String, offset: Long): InputStream {
            val inner = fs.openRead(path, offset)
            return object : InputStream() {
                private var read = 0

                override fun read(): Int = throw UnsupportedOperationException()

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (read >= after) throw RemoteFsException("connection dropped")
                    val n = inner.read(b, off, minOf(len, after - read))
                    if (n > 0) read += n
                    return n
                }
            }
        }
    }
}
