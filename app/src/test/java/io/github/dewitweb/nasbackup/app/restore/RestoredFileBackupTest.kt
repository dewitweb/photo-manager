// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.backup.BackupCoordinator
import io.github.dewitweb.nasbackup.app.backup.BackupOutcome
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.RoomUploadIndex
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.MediaCategory
import io.github.dewitweb.nasbackup.core.backup.RetryPolicy
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** A photo restored from the NAS must show as backed up and must not be uploaded again, whatever the backup does meanwhile. */
@RunWith(AndroidJUnit4::class)
class RestoredFileBackupTest {
    private lateinit var db: BackupDatabase
    private val nas = FakeNas()
    private val phone = FakePhoneMediaStore()
    private val lock = Mutex()
    private val path = "/photo/Phone/Camera/2026/03/IMG_1.jpg"
    private val data = Random(5).nextBytes(5_000)
    private val march = Instant.parse("2026-03-15T10:00:00Z").toEpochMilli()
    private val settings = NasSettings(
        addresses = listOf(NasAddress("192.168.1.10")),
        username = "user",
        password = "secret",
        hostKeyFingerprint = "SHA256:x",
        photoBaseDir = "/photo/Phone",
    )

    /** What the backup scan reads; by default the phone as it is at that moment. */
    private var scanMedia: () -> List<ScannedFile> = { phone.scanAll() }
    private var recordBackedUp: suspend (BackupFileEntity) -> Unit = { db.files().upsert(listOf(it)) }

    private fun restorer() = PhoneRestorer(
        phone, settings.photoBaseDir, db.files()::urisFor, RoomUploadIndex(db.contentIndex()),
        knownCapturedAt = db.contentIndex()::knownCapturedAt,
        recordBackedUp = { recordBackedUp(it) },
        mediaScanLock = lock,
        zone = ZoneId.of("UTC"),
    )

    private fun coordinator() = BackupCoordinator(
        dao = db.files(),
        index = RoomUploadIndex(db.contentIndex()),
        scanMedia = { scanMedia() },
        scanFolder = { emptyList() },
        openFile = { e ->
            val bytes = phone.files.getValue(e.relativePath)
            TestFile(e.name, bytes, Instant.ofEpochMilli(e.capturedAt), e.relativePath, e.key, MediaCategory.of(e.relativePath))
        },
        connector = { nas::connect },
        zone = ZoneId.of("UTC"),
        retry = RetryPolicy(initialBackoffMillis = 0, maxBackoffMillis = 0),
        mediaScanLock = lock,
    )

    private suspend fun restore(from: String = path) = nas.connect().use { restorer().restore(it, from) }

    /** Restores [from] with a known capture date, then the phone loses its DATE_TAKEN (date becomes the restore time). */
    private suspend fun restoreAndLoseDate(from: String) {
        nas.put(from, data)
        RoomUploadIndex(db.contentIndex()).record(Sha256.of(data), from, data.size.toLong(), march)
        restore(from)
        phone.datesTaken.clear()
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        nas.put(path, data)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun assertBackedUpOnce() {
        val row = db.files().bySource("media").single()
        assertEquals(BackupStatus.DONE, row.status)
        assertEquals(path, row.remotePath)
        assertEquals(setOf(path), nas.files.keys)
    }

    @Test
    fun `regression - the next scan finds nothing to change for a restored photo`() = runTest {
        restore()
        val before = db.files().bySource("media")

        assertEquals(0, db.files().applyScan("media", phone.scanAll()) { true })
        assertEquals(before, db.files().bySource("media"))
        assertBackedUpOnce()
    }

    @Test
    fun `regression - a backup after the restore uploads nothing`() = runTest {
        restore()
        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(settings))
        assertBackedUpOnce()
    }

    @Test
    fun `regression - a scan read before the restore published does not drop the restored photo`() {
        val scanned = CountDownLatch(1)
        val restored = CountDownLatch(1)
        scanMedia = {
            val snapshot = phone.scanAll()
            scanned.countDown()
            // Without the shared lock the restore would finish here and the stale snapshot would forget its record.
            restored.await(500, TimeUnit.MILLISECONDS)
            snapshot
        }
        val restoring = thread {
            scanned.await()
            runBlocking { restore() }
            restored.countDown()
        }
        val outcome = runBlocking { coordinator().run(settings) }
        restoring.join()

        assertEquals(BackupOutcome.Finished(0, 0, 0), outcome)
        runBlocking {
            assertEquals(0, db.files().applyScan("media", phone.scanAll()) { true })
            assertBackedUpOnce()
        }
    }

    @Test
    fun `a photo removed by another app stays missing until its restore succeeds`() = runTest {
        recordBackedUp = { db.files().recordRestored(it) }
        val gone = BackupFileEntity(
            "media:99", "media", "content://media/external_primary/file/99", "IMG_1.jpg", "DCIM/Camera/IMG_1.jpg",
            data.size.toLong(), 1, march, BackupStatus.PHONE_GONE, Sha256.of(data), path,
        )
        db.files().upsert(listOf(gone))

        val failed = runCatching {
            nas.connect().use { remote ->
                restorer().restore(object : RemoteFs by remote { override fun openRead(path: String, offset: Long) = throw RemoteFsException("lost") }, path)
            }
        }
        assertTrue(failed.isFailure)
        assertEquals(gone, db.files().get("media:99"))

        assertEquals(RestoreOutcome.RESTORED, restore())
        assertEquals(null, db.files().get("media:99"))
        assertBackedUpOnce()
    }

    @Test
    fun `regression - a restored photo keeps its lock, and stays unlocked in the next backup once the user unlocks it`() = runTest {
        recordBackedUp = { db.files().recordRestored(it) }
        db.files().upsert(
            listOf(
                BackupFileEntity(
                    "media:99", "media", "content://media/external_primary/file/99", "IMG_1.jpg", "DCIM/Camera/IMG_1.jpg",
                    data.size.toLong(), 1, march, BackupStatus.PHONE_GONE, Sha256.of(data), path,
                ),
            ),
        )
        db.locks().lock(LockEntity(LockScope.PHONE, "media:99"))

        restore()
        val restored = db.files().bySource("media").single().key
        assertEquals(listOf(restored), db.locks().locked(LockScope.PHONE).first())

        db.locks().unlock(LockScope.PHONE, restored)
        coordinator().run(settings)
        assertEquals(emptyList<String>(), db.locks().locked(LockScope.PHONE).first())
    }

    @Test
    fun `regression - after a crash before the backup record the next backup recognizes the restored photo`() = runTest {
        recordBackedUp = { throw IllegalStateException("process killed") }
        assertEquals(RestoreOutcome.RESTORED, restore())
        assertTrue(db.files().bySource("media").isEmpty())

        assertEquals(BackupOutcome.Finished(uploaded = 0, alreadyPresent = 1, failed = 0), coordinator().run(settings))
        assertBackedUpOnce()
    }

    @Test
    fun `regression - a restored photo that lost its phone date stays in its NAS month and keeps its known date`() = runTest {
        restoreAndLoseDate(path)

        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(settings))
        assertBackedUpOnce()
        assertEquals(march, db.contentIndex().find(Sha256.of(data))!!.capturedAt)
    }

    @Test
    fun `regression - moving to the folder per app layout keeps the NAS month and the known date`() = runTest {
        nas.files.clear()
        restoreAndLoseDate("/photo/Phone/2026/03/IMG_1.jpg")

        val outcome = coordinator().run(settings) as BackupOutcome.Finished

        assertEquals(1, outcome.relocated)
        val moved = nas.files.keys.single()
        assertTrue(moved, moved.endsWith("/2026/03/IMG_1.jpg") && moved != "/photo/Phone/2026/03/IMG_1.jpg")
        assertEquals(march, db.contentIndex().find(Sha256.of(data))!!.capturedAt)
    }

    @Test
    fun `regression - a NAS file without a year and month folder is never moved`() = runTest {
        nas.files.clear()
        restoreAndLoseDate("/photo/Phone/Camera/IMG_1.jpg")

        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(settings))
        assertEquals(setOf("/photo/Phone/Camera/IMG_1.jpg"), nas.files.keys)
    }
}
