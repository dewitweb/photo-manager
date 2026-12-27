// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.RoomUploadIndex
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.source.MediaCategory
import io.github.dewitweb.nasbackup.core.backup.RetryPolicy
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class BackupCoordinatorTest {
    private lateinit var db: BackupDatabase
    private val nas = FakeNas()
    private val download = BackupFolder("content://tree/download", "Download")
    private val march = Instant.parse("2026-03-15T10:00:00Z").toEpochMilli()

    private val settings = NasSettings(
        addresses = listOf(NasAddress("192.168.1.10")),
        username = "user",
        password = "secret",
        hostKeyFingerprint = "SHA256:x",
        photoBaseDir = "/photo/Phone",
        folderBaseDir = "/backup/Phone",
        folders = listOf(download),
    )

    /** Local "phone" content by key. */
    private val localData = mutableMapOf<String, ByteArray>()
    private var mediaFiles = mutableListOf<ScannedFile>()
    private var folderFiles = mutableListOf<ScannedFile>()
    private var mediaPermission = true
    private var folderReadable = true
    private var connect: () -> RemoteFs = nas::connect

    private fun photo(id: Int, size: Int = 1000): ScannedFile {
        val f = ScannedFile("media:$id", "media", "content://media/$id", "IMG_$id.jpg", "DCIM/Camera/IMG_$id.jpg", size.toLong(), 1, march)
        localData[f.key] = Random(id).nextBytes(size)
        mediaFiles += f
        return f
    }

    private fun doc(id: Int, path: String): ScannedFile {
        val f = ScannedFile("${download.source}:$id", download.source, "content://docs/$id", path.substringAfterLast('/'), path, 50, 1, 1)
        localData[f.key] = Random(100 + id).nextBytes(50)
        folderFiles += f
        return f
    }

    private fun coordinator() = BackupCoordinator(
        dao = db.files(),
        index = RoomUploadIndex(db.contentIndex()),
        scanMedia = { if (!mediaPermission) throw SecurityException("no permission") else mediaFiles.toList() },
        scanFolder = { if (!folderReadable) throw SecurityException("revoked") else folderFiles.toList() },
        openFile = { e ->
            val category = if (e.source == "media") MediaCategory.of(e.relativePath) else null
            TestFile(e.name, localData.getValue(e.key), Instant.ofEpochMilli(e.capturedAt), e.relativePath, e.key, category)
        },
        connector = { { connect() } },
        zone = ZoneId.of("UTC"),
        retry = RetryPolicy(maxAttemptsPerFile = 2, maxReconnects = 1, initialBackoffMillis = 0, maxBackoffMillis = 0),
        clock = { 42 },
        onMoved = { from, to -> db.locks().move(LockScope.NAS, from, to) },
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `incomplete settings are reported without scanning`() = runTest {
        val outcome = coordinator().run(NasSettings())
        assertTrue(outcome is BackupOutcome.NotConfigured)
        assertTrue(db.files().pending().isEmpty())
    }

    @Test
    fun `backs up photos by date and folders mirrored, then records them as done`() = runTest {
        photo(1)
        doc(1, "Work/report.pdf")

        val outcome = coordinator().run(settings)

        assertEquals(BackupOutcome.Finished(uploaded = 2, alreadyPresent = 0, failed = 0), outcome)
        assertArrayEquals(localData["media:1"], nas.files["/photo/Phone/Camera/2026/03/IMG_1.jpg"])
        assertArrayEquals(localData["${download.source}:1"], nas.files["/backup/Phone/Download/Work/report.pdf"])
        val entity = db.files().get("media:1")!!
        assertEquals(BackupStatus.DONE, entity.status)
        assertEquals("/photo/Phone/Camera/2026/03/IMG_1.jpg", entity.remotePath)
        assertEquals(42L, entity.backedUpAt)
    }

    @Test
    fun `second run with nothing new transfers nothing`() = runTest {
        photo(1)
        coordinator().run(settings)
        val written = nas.bytesWritten

        val outcome = coordinator().run(settings)

        assertEquals(BackupOutcome.Finished(0, 0, 0), outcome)
        assertEquals(written, nas.bytesWritten)
    }

    @Test
    fun `regression - a failing file is marked failed and the others are backed up`() = runTest {
        photo(1)
        photo(2)
        val broken = mediaFiles.first { it.key == "media:2" }
        val coordinator = BackupCoordinator(
            dao = db.files(), index = RoomUploadIndex(db.contentIndex()),
            scanMedia = { mediaFiles }, scanFolder = { emptyList() },
            openFile = { e ->
                object : io.github.dewitweb.nasbackup.core.backup.LocalFile by TestFile(e.name, localData.getValue(e.key), Instant.ofEpochMilli(e.capturedAt), e.relativePath, e.key) {
                    override fun open() = if (e.key == broken.key) throw java.io.IOException("unreadable") else localData.getValue(e.key).inputStream()
                }
            },
            connector = { { nas.connect() } }, zone = ZoneId.of("UTC"),
            retry = RetryPolicy(initialBackoffMillis = 0, maxBackoffMillis = 0),
        )

        val outcome = coordinator.run(settings.copy(folders = emptyList()))

        assertEquals(BackupOutcome.Finished(1, 0, 1), outcome)
        assertEquals(BackupStatus.FAILED, db.files().get("media:2")!!.status)
        assertTrue(db.files().get("media:2")!!.lastError!!.contains("unreadable"))
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `unreachable NAS leaves files pending for a later retry`() = runTest {
        photo(1)
        photo(2)
        nas.failConnects = 10

        val outcome = coordinator().run(settings.copy(folders = emptyList()))

        assertEquals(BackupOutcome.Unreachable(remaining = 2, uploaded = 0), outcome)
        assertEquals(2, db.files().pending().count { it.status == BackupStatus.PENDING })
    }

    @Test
    fun `wrong password and unknown host key need the user`() = runTest {
        photo(1)
        connect = { throw AuthenticationFailedException("bad") }
        assertEquals(BackupOutcome.NeedsUser.WrongPassword, coordinator().run(settings))

        connect = { throw UnknownHostKeyException("SHA256:new") }
        assertEquals(BackupOutcome.NeedsUser.UnknownHostKey("SHA256:new"), coordinator().run(settings))
        assertEquals(BackupStatus.PENDING, db.files().get("media:1")!!.status)
    }

    @Test
    fun `missing media permission is reported`() = runTest {
        mediaPermission = false
        assertEquals(BackupOutcome.NoMediaPermission, coordinator().run(settings))
    }

    @Test
    fun `regression - an unreadable folder is reported and photos are still backed up`() = runTest {
        photo(1)
        doc(1, "a.pdf")
        coordinator().run(settings.copy(folders = emptyList()))
        folderReadable = false

        val outcome = coordinator().run(settings) as BackupOutcome.Finished

        assertEquals(listOf(download), outcome.unreadableFolders)
        assertTrue(nas.files.keys.none { it.startsWith("/backup/") })
    }

    @Test
    fun `reports progress up to all files done`() = runTest {
        photo(1)
        photo(2)
        val updates = mutableListOf<Pair<Int, Int>>()
        coordinator().run(settings.copy(folders = emptyList())) { done, total, _, _, _ -> updates += done to total }
        assertEquals(2 to 2, updates.last())
    }

    @Test
    fun `without folder per app photos go directly into year and month`() = runTest {
        photo(1)
        coordinator().run(settings.copy(photoFolderPerApp = false))
        assertArrayEquals(localData["media:1"], nas.files["/photo/Phone/2026/03/IMG_1.jpg"])
    }

    @Test
    fun `turning folder per app on moves existing backups without uploading them again`() = runTest {
        photo(1)
        nas.put("/photo/Phone/2026/03/@eaDir/IMG_1.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(1))
        coordinator().run(settings.copy(photoFolderPerApp = false))
        val written = nas.bytesWritten

        val outcome = coordinator().run(settings)

        assertEquals(BackupOutcome.Finished(0, 0, 0, relocated = 1), outcome)
        assertEquals(written, nas.bytesWritten)
        assertArrayEquals(localData["media:1"], nas.files["/photo/Phone/Camera/2026/03/IMG_1.jpg"])
        assertEquals(setOf("/photo/Phone/Camera/2026/03/IMG_1.jpg"), nas.files.keys)
        assertTrue("/photo/Phone/2026" !in nas.dirs)
        assertEquals("/photo/Phone/Camera/2026/03/IMG_1.jpg", db.files().get("media:1")!!.remotePath)
        assertEquals(march, db.contentIndex().find(db.files().get("media:1")!!.sha256!!)!!.capturedAt)
        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(settings))
    }

    @Test
    fun `regression - a backup that disappeared from the NAS while moving is uploaded again`() = runTest {
        photo(1)
        coordinator().run(settings.copy(photoFolderPerApp = false))
        nas.files.clear()

        coordinator().run(settings)
        assertEquals(BackupStatus.PENDING, db.files().get("media:1")!!.status)

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), coordinator().run(settings))
        assertArrayEquals(localData["media:1"], nas.files["/photo/Phone/Camera/2026/03/IMG_1.jpg"])
    }

    @Test
    fun `regression - backups outside the current photo folder are never moved`() = runTest {
        photo(1)
        coordinator().run(settings.copy(photoFolderPerApp = false))

        val outcome = coordinator().run(settings.copy(photoBaseDir = "/photo/Other"))

        assertEquals(BackupOutcome.Finished(0, 0, 0), outcome)
        assertEquals(setOf("/photo/Phone/2026/03/IMG_1.jpg"), nas.files.keys)
    }

    @Test
    fun `regression - a locked NAS file stays locked after it moved to the new layout`() = runTest {
        photo(1)
        coordinator().run(settings.copy(photoFolderPerApp = false))
        db.locks().lock(LockEntity(LockScope.NAS, "/photo/Phone/2026/03/IMG_1.jpg"))

        coordinator().run(settings)

        assertTrue(db.locks().isLocked(LockScope.NAS, "/photo/Phone/Camera/2026/03/IMG_1.jpg"))
        assertEquals(false, db.locks().isLocked(LockScope.NAS, "/photo/Phone/2026/03/IMG_1.jpg"))
    }

    @Test
    fun `regression - identical photos in two app folders share one NAS file that is not moved back and forth`() = runTest {
        photo(1)
        val copy = ScannedFile("media:2", "media", "content://media/2", "copy.jpg", "Download/copy.jpg", 1000, 1, march)
        localData[copy.key] = localData.getValue("media:1")
        mediaFiles += copy
        coordinator().run(settings.copy(photoFolderPerApp = false))

        coordinator().run(settings)
        val first = db.files().get("media:1")!!.remotePath
        val second = db.files().get("media:2")!!.remotePath
        assertEquals(first, second)
        assertTrue(first in nas.files)
        assertEquals(1, nas.files.size)

        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(settings))
        assertEquals(first, db.files().get("media:1")!!.remotePath)
    }
}
