// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.core.backup.DateTargetStrategy
import io.github.dewitweb.nasbackup.core.backup.InMemoryUploadIndex
import io.github.dewitweb.nasbackup.core.backup.LocalFileException
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.backup.UploadEngine
import io.github.dewitweb.nasbackup.core.backup.UploadResult
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.media.MediaKind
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
import java.time.LocalDateTime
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
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val recorded = mutableListOf<BackupFileEntity>()
    private val warnings = mutableListOf<String>()
    private val knownDates = mutableMapOf<String, Long>()

    /** A restorer as the app builds it: known dates by content hash, backup records and DATE_TAKEN in [zone]. */
    private fun recordingRestorer(store: PhoneMediaStore = phone) = PhoneRestorer(
        store, "/photo/Telefoon", { backedUp[it].orEmpty() }, index,
        knownCapturedAt = { sha256, _ -> knownDates[sha256] },
        recordBackedUp = { recorded += it },
        zone = zone,
        clock = { 42 },
        warn = { warnings += it },
    )

    private fun local(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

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
    fun `regression - a restored file is recorded as backed up with the values the next scan reports`() = runTest {
        nas.put(path, data)
        nas.connect().use { recordingRestorer().restore(it, path) }

        val scanned = phone.scanAll().single()
        val row = recorded.single()
        assertEquals(scanned.key, row.key)
        assertEquals(scanned.uri, row.uri)
        assertEquals(scanned.relativePath, row.relativePath)
        assertEquals(scanned.modifiedAt, row.modifiedAt)
        assertEquals(scanned.capturedAt, row.capturedAt)
        assertEquals(BackupStatus.DONE, row.status)
        assertEquals(Sha256.of(data), row.sha256)
        assertEquals(path, row.remotePath)
        assertEquals(42L, row.backedUpAt)
    }

    @Test
    fun `a restored file whose size on the phone differs is not recorded as backed up`() = runTest {
        nas.put(path, data)
        val resized = object : PhoneMediaStore by phone {
            override fun scanOne(id: Long) = phone.scanOne(id)?.copy(size = 1)
        }
        assertEquals(RestoreOutcome.RESTORED, nas.connect().use { recordingRestorer(resized).restore(it, path) })
        assertTrue(recorded.isEmpty())
        assertEquals(1, warnings.size)
    }

    @Test
    fun `regression - the content index knows the restored file before it becomes visible`() = runTest {
        nas.put(path, data)
        var indexedAtPublish: String? = null
        val checking = object : PhoneMediaStore by phone {
            override fun pending(folder: String, name: String, kind: MediaKind): PendingMedia {
                val target = phone.pending(folder, name, kind)
                return object : PendingMedia by target {
                    override fun commit() {
                        indexedAtPublish = index.findPath(Sha256.of(data))
                        target.commit()
                    }
                }
            }
        }
        nas.connect().use { recordingRestorer(checking).restore(it, path) }
        assertEquals(path, indexedAtPublish)
    }

    @Test
    fun `regression - a restored photo without its own date gets the known capture date`() = runTest {
        nas.put(path, data)
        knownDates[Sha256.of(data)] = 7_000
        nas.connect().use { recordingRestorer().restore(it, path) }

        assertEquals(7_000L, phone.datesTaken.values.single())
        assertEquals(7_000L, recorded.single().capturedAt)
        assertEquals(7_000L, index.capturedAt(Sha256.of(data)))
    }

    @Test
    fun `regression - without a known date the name, else the NAS folder, gives the date in local time and is not indexed`() = runTest {
        val named = "/photo/Telefoon/Camera/2026/03/IMG_20260310_101530.jpg"
        val plain = "/photo/Telefoon/Camera/2026/03/holiday.jpg"
        nas.put(named, data)
        nas.put(plain, data.copyOf(1000))
        nas.connect().use { recordingRestorer().restore(it, named) }
        nas.connect().use { recordingRestorer().restore(it, plain) }

        assertEquals(listOf(local("2026-03-10T10:15:30"), local("2026-03-01T00:00:00")), recorded.map { it.capturedAt })
        assertNull(index.capturedAt(Sha256.of(data)))
        assertNull(index.capturedAt(Sha256.of(data.copyOf(1000))))
    }

    @Test
    fun `regression - a date the phone already has is never replaced`() = runTest {
        nas.put(path, data)
        knownDates[Sha256.of(data)] = 7_000
        phone.dateTakenOnPublish = 5_000
        nas.connect().use { recordingRestorer().restore(it, path) }
        assertEquals(5_000L, phone.datesTaken.values.single())
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun `a DATE_TAKEN that does not stick is reported`() = runTest {
        nas.put(path, data)
        knownDates[Sha256.of(data)] = 7_000
        phone.ignoresDateTakenWrites = true
        assertEquals(RestoreOutcome.RESTORED, nas.connect().use { recordingRestorer().restore(it, path) })
        assertTrue(warnings.single().contains("DATE_TAKEN"))
        assertEquals(BackupStatus.DONE, recorded.single().status)
    }

    @Test
    fun `skips a file whose backed-up original is still on the phone, but not when that original is gone`() = runTest {
        nas.put(path, data)
        backedUp[path] = listOf("content://media/1")
        phone.existingUris["content://media/1"] = data.size.toLong()
        assertEquals(RestoreOutcome.ALREADY_ON_PHONE, restore())
        assertTrue(phone.files.isEmpty())

        // The saved URI now points to other media (e.g. after the media database was rebuilt).
        phone.existingUris["content://media/1"] = 5
        assertEquals(RestoreOutcome.RESTORED, restore())
        phone.files.clear()

        phone.existingUris.clear()
        assertEquals(RestoreOutcome.RESTORED, restore())
    }

    @Test
    fun `regression - a phone that cannot be asked fails the file instead of restoring or skipping it`() = runTest {
        nas.put(path, data)
        backedUp[path] = listOf("content://media/1")
        val failing = object : PhoneMediaStore by phone {
            override fun exists(uri: String, size: Long): Boolean = throw java.io.IOException("provider unavailable")
        }
        try {
            nas.connect().use { recordingRestorer(failing).restore(it, path) }
            fail("expected the failed query to fail the restore")
        } catch (_: java.io.IOException) {
        }
        assertTrue(phone.files.isEmpty() && phone.pendingItems.isEmpty())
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
