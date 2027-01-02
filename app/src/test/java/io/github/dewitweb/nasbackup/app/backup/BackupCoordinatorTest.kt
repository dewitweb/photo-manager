// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.RoomUploadIndex
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.settings.ExclusionStore
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.source.ExcludedPhoto
import io.github.dewitweb.nasbackup.app.source.ExclusionCarrier
import io.github.dewitweb.nasbackup.app.source.MediaCategory
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.core.backup.RetryPolicy
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
    private var mediaScanFails = false
    /** Known photos/videos the media scan may see (e.g. not with partial access). */
    private var covers: (String) -> Boolean = { true }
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
        scanMedia = { videos ->
            if (!mediaPermission) throw SecurityException("no permission")
            if (mediaScanFails) throw java.io.IOException("no answer")
            mediaFiles.filter { (videos || !it.name.endsWith(".mp4")) && covers(it.key) }
        },
        mediaScope = { videos -> { e -> (videos || !e.name.endsWith(".mp4")) && covers(e.key) } },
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
        exclusions = { readExclusions() },
        beforeMediaScan = { scanned, covers -> keepExclusions && carrier.beforeScan(scanned, covers) },
        beforeMove = { moveExclusions && carrier.beforeMove(it) },
        onPhotoFolderChanged = { photoFolderChanges++ },
    )

    private var photoFolderChanges = 0

    @get:Rule
    val tmp = TemporaryFolder()

    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val exclusionStore by lazy {
        ExclusionStore(PreferenceDataStoreFactory.create(scope = storeScope) { tmp.root.resolve("s.preferences_pb") })
    }
    private val carrier by lazy { ExclusionCarrier(exclusionStore, known = { db.files().bySource("media") }) }
    private var readExclusions: suspend () -> MediaExclusions = { exclusionStore.exclusions.first() }
    private var keepExclusions = true
    private var moveExclusions = true
    private val mediaOnly = settings.copy(folders = emptyList())

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        storeScope.cancel()
    }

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
    fun `held files are not uploaded and stay waiting`() = runTest {
        photo(1)
        photo(2)

        coordinator().run(settings.copy(folders = emptyList()), held = { it.key == "media:2" })

        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertEquals(BackupStatus.PENDING, db.files().get("media:2")!!.status)
        assertEquals(1, nas.files.size)
    }

    @Test
    fun `regression - a photo found under a new key keeps its lock, also when moving the lock failed first`() = runTest {
        photo(1)
        coordinator().run(settings)
        db.locks().lock(LockEntity(LockScope.PHONE, "media:1"))
        mediaFiles = mutableListOf(mediaFiles.single().copy(key = "media:100", uri = "content://media/100"))
        localData["media:100"] = localData.getValue("media:1")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_lock BEFORE UPDATE ON locks BEGIN SELECT RAISE(ABORT, 'no lock move'); END")

        val failed = runCatching { coordinator().run(settings) }.exceptionOrNull()

        assertTrue("$failed", failed is android.database.SQLException)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertEquals(listOf("media:1"), db.locks().locked(LockScope.PHONE).first())

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_lock")
        coordinator().run(settings)
        assertEquals(null, db.files().get("media:1"))
        assertEquals(BackupStatus.DONE, db.files().get("media:100")!!.status)
        assertEquals(listOf("media:100"), db.locks().locked(LockScope.PHONE).first())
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
    fun `regression - a stop right after a move on the NAS keeps path, index and lock with the file and moves no more`() = runTest {
        photo(1)
        photo(2)
        coordinator().run(settings.copy(photoFolderPerApp = false))
        val before = nas.files.keys.toSet()
        before.forEach { db.locks().lock(LockEntity(LockScope.NAS, it)) }
        lateinit var run: Job
        connect = {
            val remote = nas.connect()
            object : RemoteFs by remote {
                override fun rename(from: String, to: String) {
                    remote.rename(from, to)
                    run.cancel()
                }
            }
        }

        run = launch(start = CoroutineStart.LAZY) { coordinator().run(settings) }
        run.join()

        assertTrue(run.isCancelled)
        assertEquals(1, (nas.files.keys - before).size)
        val rows = listOf("media:1", "media:2").map { db.files().get(it)!! }
        assertEquals(nas.files.keys, rows.map { it.remotePath }.toSet())
        assertEquals(nas.files.keys, rows.map { db.contentIndex().find(it.sha256!!)!!.remotePath }.toSet())
        assertEquals(nas.files.keys, db.locks().locked(LockScope.NAS).first().toSet())
    }

    @Test
    fun `a backup that disappeared from the NAS while moving is not uploaded again without consent`() = runTest {
        photo(1)
        coordinator().run(settings.copy(photoFolderPerApp = false))
        nas.files.clear()

        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(settings))
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertEquals("/photo/Phone/2026/03/IMG_1.jpg", db.files().get("media:1")!!.remotePath)

        NasVerifier(db.files(), { { nas.connect() } }).verify(settings)
        assertEquals(BackupStatus.NAS_GONE, db.files().get("media:1")!!.status)
        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(settings))
        assertTrue(nas.files.isEmpty())

        db.files().rebackup(listOf("media:1"))
        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), coordinator().run(settings))
        assertArrayEquals(localData["media:1"], nas.files["/photo/Phone/Camera/2026/03/IMG_1.jpg"])
    }

    @Test
    fun `a photo removed by another app is kept as evidence and a failed or partial scan removes nothing`() = runTest {
        photo(1)
        photo(2)
        coordinator().run(settings.copy(folders = emptyList()))
        mediaFiles.removeAll { it.key == "media:1" }
        var covered = false
        var scanFails = true
        val coordinator = BackupCoordinator(
            dao = db.files(), index = RoomUploadIndex(db.contentIndex()),
            scanMedia = { if (scanFails) throw java.io.IOException("no answer") else mediaFiles.toList() },
            mediaScope = { { covered } },
            scanFolder = { emptyList() },
            openFile = { e -> TestFile(e.name, localData.getValue(e.key), Instant.ofEpochMilli(e.capturedAt), e.relativePath, e.key, MediaCategory.of(e.relativePath)) },
            connector = { { nas.connect() } }, zone = ZoneId.of("UTC"),
        )

        assertEquals(BackupOutcome.Finished(0, 0, 0, mediaUnreadable = true), coordinator.run(settings.copy(folders = emptyList())))
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)

        scanFails = false
        coordinator.run(settings.copy(folders = emptyList()))
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)

        covered = true
        mediaFiles.clear()
        coordinator.run(settings.copy(folders = emptyList()))
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:2")!!.status)
        assertEquals("/photo/Phone/Camera/2026/03/IMG_1.jpg", db.files().get("media:1")!!.remotePath)
    }

    @Test
    fun `regression - queued videos after turning videos off and photos outside partial access are not uploaded`() = runTest {
        photo(1)
        photo(3)
        val video = ScannedFile("media:2", "media", "content://media/2", "VID_2.mp4", "DCIM/Camera/VID_2.mp4", 500, 1, march)
        localData[video.key] = Random(2).nextBytes(500)
        mediaFiles += video
        db.files().applyScan("media", mediaFiles.toList()) { true }
        covers = { it != "media:3" }

        val outcome = coordinator().run(settings.copy(includeVideos = false, folders = emptyList()))

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), outcome)
        assertEquals(setOf("/photo/Phone/Camera/2026/03/IMG_1.jpg"), nas.files.keys)
        assertEquals(0, db.files().pending().size)

        covers = { true }
        assertEquals(BackupOutcome.Finished(uploaded = 2, alreadyPresent = 0, failed = 0), coordinator().run(settings.copy(folders = emptyList())))
    }

    @Test
    fun `a failed media scan is reported and backs up nothing`() = runTest {
        photo(1)
        db.files().applyScan("media", mediaFiles.toList()) { true }
        mediaScanFails = true

        val outcome = coordinator().run(settings.copy(folders = emptyList()))

        assertEquals(BackupOutcome.Finished(0, 0, 0, mediaUnreadable = true), outcome)
        assertTrue(nas.files.isEmpty())
        assertEquals(BackupStatus.PENDING, db.files().get("media:1")!!.status)
    }

    @Test
    fun `regression - a backed-up photo under a new MediaStore ID is not uploaded again nor reported missing`() = runTest {
        val old = photo(1)
        coordinator().run(settings.copy(folders = emptyList()))
        val path = db.files().get("media:1")!!.remotePath
        mediaFiles.clear()
        mediaFiles += old.copy(key = "media:100", uri = "content://media/100")
        localData["media:100"] = localData.getValue("media:1")

        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(settings.copy(folders = emptyList())))

        assertEquals(setOf(path), nas.files.keys)
        assertEquals(null, db.files().get("media:1"))
        assertEquals(BackupStatus.DONE, db.files().get("media:100")!!.status)
        assertEquals(path, db.files().get("media:100")!!.remotePath)
        assertTrue(db.files().gone().first().isEmpty())
    }

    @Test
    fun `regression - backups outside the current photo folder are never moved`() = runTest {
        photo(1)
        coordinator().run(settings.copy(photoFolderPerApp = false))

        val outcome = coordinator().run(settings.copy(photoBaseDir = "/photo/Other"))

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), outcome)
        assertEquals(setOf("/photo/Phone/2026/03/IMG_1.jpg", "/photo/Other/Camera/2026/03/IMG_1.jpg"), nas.files.keys)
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

    @Test
    fun `excluded photos are not uploaded, stay waiting and are backed up once included again`() = runTest {
        val single = photo(1)
        photo(2)
        val app = ScannedFile("media:3", "media", "u3", "w.jpg", "Pictures/WhatsApp/w.jpg", 10, 1, march).also { mediaFiles += it; localData[it.key] = byteArrayOf(3) }
        val folder = ScannedFile("media:4", "media", "u4", "s.jpg", "Pictures/Secret/x/s.jpg", 10, 1, march).also { mediaFiles += it; localData[it.key] = byteArrayOf(4) }
        exclusionStore.excludePhotos(listOf(single))
        exclusionStore.setAppExcluded("WhatsApp", true)
        exclusionStore.setFolderExcluded("Pictures/Secret", true)

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), coordinator().run(mediaOnly))
        assertEquals(setOf("/photo/Phone/Camera/2026/03/IMG_2.jpg"), nas.files.keys)
        listOf(single, app, folder).forEach {
            val row = db.files().get(it.key)!!
            assertEquals(BackupStatus.PENDING to null, row.status to row.lastError)
        }

        exclusionStore.includePhotos(setOf("media:1"))
        exclusionStore.setAppExcluded("WhatsApp", false)
        exclusionStore.setFolderExcluded("Pictures/Secret", false)
        assertEquals(BackupOutcome.Finished(uploaded = 3, alreadyPresent = 0, failed = 0), coordinator().run(mediaOnly))
    }

    @Test
    fun `excluding only makes no connection`() = runTest {
        exclusionStore.excludePhotos(listOf(photo(1)))
        nas.failConnects = 10
        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(mediaOnly))
    }

    @Test
    fun `excluding a backed-up photo keeps its record and NAS copy, and including it again uploads nothing`() = runTest {
        val photo = photo(1)
        coordinator().run(mediaOnly)
        val row = db.files().get("media:1")
        val files = nas.files.keys.toSet()
        exclusionStore.excludePhotos(listOf(photo))

        coordinator().run(mediaOnly)
        assertEquals(row, db.files().get("media:1"))
        assertEquals(files, nas.files.keys)

        val written = nas.bytesWritten
        exclusionStore.includePhotos(setOf("media:1"))
        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(mediaOnly))
        assertEquals(row, db.files().get("media:1"))
        assertEquals(written, nas.bytesWritten)
    }

    @Test
    fun `an excluded backed-up photo with only a new modification time is not uploaded twice after including it`() = runTest {
        val photo = photo(1)
        coordinator().run(mediaOnly)
        val written = nas.bytesWritten
        exclusionStore.excludePhotos(listOf(photo))
        mediaFiles[0] = photo.copy(modifiedAt = 2)
        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(mediaOnly))
        assertEquals(BackupStatus.PENDING, db.files().get("media:1")!!.status)
        assertEquals(setOf(2L), exclusionStore.exclusions.first().photos.map { it.modifiedAt }.toSet())

        exclusionStore.includePhotos(setOf("media:1"))
        assertEquals(BackupOutcome.Finished(uploaded = 0, alreadyPresent = 1, failed = 0), coordinator().run(mediaOnly))
        assertEquals(written, nas.bytesWritten)
        assertEquals(1, nas.files.size)
    }

    @Test
    fun `a MediaStore key reused by another photo is backed up, whatever the scan covers`() = runTest {
        val photo = photo(1)
        exclusionStore.excludePhotos(listOf(photo))
        mediaFiles.clear()
        mediaFiles += photo.copy(name = "new.jpg", relativePath = "DCIM/Camera/new.jpg", capturedAt = march + 1)

        // Without a row of the excluded photo.
        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), coordinator().run(mediaOnly))

        // With a row, on storage the scan does not cover.
        val second = photo(2)
        exclusionStore.excludePhotos(listOf(second))
        coordinator().run(mediaOnly)
        mediaFiles.removeAll { it.key == "media:2" }
        mediaFiles += second.copy(name = "other.jpg", relativePath = "DCIM/Camera/other.jpg", modifiedAt = 5, capturedAt = march + 2)
        val uncovered = BackupCoordinator(
            dao = db.files(), index = RoomUploadIndex(db.contentIndex()), scanMedia = { mediaFiles.toList() }, mediaScope = { { false } },
            scanFolder = { emptyList() },
            openFile = { e -> TestFile(e.name, localData.getValue(e.key), Instant.ofEpochMilli(e.capturedAt), e.relativePath, e.key, "Camera") },
            connector = { { nas.connect() } }, zone = ZoneId.of("UTC"),
            exclusions = { readExclusions() }, beforeMediaScan = carrier::beforeScan, beforeMove = carrier::beforeMove,
        )
        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), uncovered.run(mediaOnly))
        assertTrue("/photo/Phone/Camera/2026/03/other.jpg" in nas.files)
    }

    @Test
    fun `an excluded photo stays excluded under a new MediaStore key, backed up or not`() = runTest {
        val waiting = photo(1)
        val done = photo(2)
        exclusionStore.excludePhotos(listOf(waiting))
        coordinator().run(mediaOnly)
        exclusionStore.excludePhotos(listOf(done))
        mediaFiles.clear()
        val moved = listOf(waiting.copy(key = "media:11"), done.copy(key = "media:12", name = "r.jpg", relativePath = "DCIM/Camera/r.jpg"))
        mediaFiles += moved
        localData["media:11"] = localData.getValue("media:1")
        localData["media:12"] = localData.getValue("media:2")
        val written = nas.bytesWritten

        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(mediaOnly))

        assertEquals(written, nas.bytesWritten)
        assertEquals(BackupStatus.DONE, db.files().get("media:12")!!.status)
        val rules = exclusionStore.exclusions.first()
        moved.forEach { assertTrue(it.key, rules.excludes(it)) }
        assertEquals(2, rules.photos.size)
    }

    @Test
    fun `regression - an excluded photo kept on the phone without its NAS copy stays excluded under a new MediaStore key`() = runTest {
        val photo = photo(1)
        coordinator().run(mediaOnly)
        exclusionStore.excludePhotos(listOf(photo))
        nas.files.clear()
        db.contentIndex().deleteByPath(db.files().get("media:1")!!.remotePath!!)
        db.files().markExcluded("media:1")
        val moved = photo.copy(key = "media:2")
        mediaFiles[0] = moved
        localData["media:2"] = localData.getValue("media:1")

        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(mediaOnly))

        assertTrue(nas.files.isEmpty())
        assertEquals(setOf(ExcludedPhoto.of(moved)), exclusionStore.exclusions.first().photos)
    }

    @Test
    fun `an excluded photo in an extra chosen folder is still backed up through that folder`() = runTest {
        doc(1, "DCIM/a.jpg")
        exclusionStore.setFolderExcluded("DCIM", true)
        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), coordinator().run(settings))
    }

    @Test
    fun `a photo excluded during the run is skipped and the progress still ends`() = runTest {
        photo(1)
        photo(2)
        val updates = mutableListOf<Pair<Int, Int>>()
        var reads = 0
        // Read once before the run and before each attempt; from the second photo on both are excluded.
        readExclusions = { if (++reads <= 3) MediaExclusions() else MediaExclusions(folders = setOf("DCIM")) }

        val outcome = coordinator().run(mediaOnly) { done, total, _, _, _ -> updates += done to total }

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), outcome)
        assertEquals(1, nas.files.size)
        assertEquals(listOf(BackupStatus.DONE, BackupStatus.PENDING), db.files().bySource("media").map { it.status }.sortedByDescending { it.name == "DONE" })
        assertEquals(2 to 2, updates.last())
    }

    @Test
    fun `unreadable exclusions stop the photos, never the extra folders, and mark nothing failed`() = runTest {
        photo(1)
        doc(1, "a.pdf")
        readExclusions = { throw java.io.IOException("damaged") }
        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0, exclusionsUnreadable = true), coordinator().run(settings))
        assertEquals(setOf("/backup/Phone/Download/a.pdf"), nas.files.keys)
        assertEquals(BackupStatus.PENDING to 0, db.files().get("media:1")!!.let { it.status to it.attempts })

        // Photos alone: nothing to connect for.
        val connects = nas.connects
        assertEquals(BackupOutcome.Finished(0, 0, 0, exclusionsUnreadable = true), coordinator().run(mediaOnly))
        assertEquals(connects, nas.connects)
    }

    @Test
    fun `exclusions that become unreadable after one upload stop the other photos only`() = runTest {
        photo(1)
        photo(2)
        photo(3)
        doc(1, "a.pdf")
        // Unreadable once after the first photo; the photos stay stopped for this run.
        var failed = false
        readExclusions = {
            if (!failed && nas.files.keys.any { it.startsWith("/photo") && it.endsWith(".jpg") }) {
                failed = true
                throw java.io.IOException("damaged")
            }
            MediaExclusions()
        }
        val updates = mutableListOf<Pair<Int, Int>>()

        val outcome = coordinator().run(settings) { done, total, _, _, _ -> updates += done to total }

        assertEquals(BackupOutcome.Finished(uploaded = 2, alreadyPresent = 0, failed = 0, exclusionsUnreadable = true), outcome)
        assertEquals(4 to 4, updates.last())
        assertEquals(1, nas.files.keys.count { it.startsWith("/photo") })
        val rows = db.files().bySource("media")
        assertEquals(1, rows.count { it.status == BackupStatus.DONE })
        assertEquals(2, rows.count { it.status == BackupStatus.PENDING && it.attempts == 0 && it.lastError == null })
    }

    @Test
    fun `regression - after a failed key move the scan is not applied and the next run still moves the exclusion`() = runTest {
        val photo = photo(1)
        exclusionStore.excludePhotos(listOf(photo))
        coordinator().run(mediaOnly)
        val row = db.files().get("media:1")
        mediaFiles[0] = photo.copy(key = "media:9")
        localData["media:9"] = localData.getValue("media:1")
        doc(1, "a.pdf")

        keepExclusions = false
        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0, exclusionsUnreadable = true), coordinator().run(settings))
        assertEquals(row, db.files().get("media:1"))
        assertNull(db.files().get("media:9"))

        keepExclusions = true
        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(settings))
        assertTrue(exclusionStore.exclusions.first().excludes(mediaFiles[0]))
        assertTrue(nas.files.keys.none { it.startsWith("/photo") })
    }

    @Test
    fun `regression - a backed-up excluded photo stays excluded when MediaStore gives its key to another photo`() = runTest {
        val excluded = photo(1)
        coordinator().run(mediaOnly)
        exclusionStore.excludePhotos(listOf(excluded))
        mediaFiles.clear()
        val moved = excluded.copy(key = "media:2")
        val other = excluded.copy(name = "new.jpg", relativePath = "DCIM/Camera/new.jpg", size = 1500, modifiedAt = 5, capturedAt = march + 1)
        mediaFiles += listOf(moved, other)
        localData["media:2"] = localData.getValue("media:1")
        localData["media:1"] = Random(9).nextBytes(1500)

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), coordinator().run(mediaOnly))

        val rules = exclusionStore.exclusions.first()
        assertTrue(rules.excludes(moved))
        assertFalse(rules.excludes(other))
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `regression - an excluded photo in an earlier NAS folder is not copied and not reported until it is included again`() = runTest {
        val photo = photo(1)
        coordinator().run(mediaOnly)
        val row = db.files().get("media:1")
        exclusionStore.excludePhotos(listOf(photo))
        val connects = nas.connects
        // A copy would fail and be reported as not copied at every backup.
        connect = connectWith { throw RemoteFsException("disk full") }

        repeat(2) { assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(movedMedia)) }
        assertEquals(connects, nas.connects)
        assertEquals(row, db.files().get("media:1"))
        assertEquals(setOf(oldPath), nas.files.keys)

        connect = nas::connect
        exclusionStore.includePhotos(setOf("media:1"))
        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), coordinator().run(movedMedia))
        assertEquals(newPath, db.files().get("media:1")!!.remotePath)
        assertEquals(setOf(oldPath, newPath), nas.files.keys)
    }

    @Test
    fun `regression - a photo excluded while files are copied to another NAS folder is skipped and keeps its record`() = runTest {
        photo(1)
        photo(2)
        coordinator().run(mediaOnly)
        val before = db.files().bySource("media").associateBy { it.key }
        // The first copy excludes everything that follows.
        connect = connectWith { kotlinx.coroutines.runBlocking { exclusionStore.setFolderExcluded("DCIM", true) } }

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), coordinator().run(movedMedia))

        assertEquals(1, nas.files.keys.count { it.startsWith("/new/") })
        val after = db.files().bySource("media")
        assertEquals(1, after.count { it == before[it.key] })
        assertTrue(after.all { it.status == BackupStatus.DONE })
    }

    @Test
    fun `regression - a photo excluded while its copy failed is not reported as tried again`() = runTest {
        photo(1)
        coordinator().run(mediaOnly)
        readExclusions = { MediaExclusions() }
        connect = connectWith { throw RemoteFsException("disk full") }
        assertEquals(1, (coordinator().run(movedMedia) as BackupOutcome.Finished).notCopied)
        var writes = 0
        // The last attempt fails; only then the photo is excluded.
        connect = connectWith {
            if (++writes == 2) readExclusions = { MediaExclusions(folders = setOf("DCIM")) }
            throw RemoteFsException("disk full")
        }
        assertEquals(BackupOutcome.Finished(0, 0, failed = 1, notCopied = 0), coordinator().run(movedMedia))
    }

    @Test
    fun `unreadable exclusions stop the copies of photos to another NAS folder, not those of extra folders`() = runTest {
        photo(1)
        doc(1, "a.pdf")
        coordinator().run(settings)
        val row = db.files().get("media:1")
        readExclusions = { throw java.io.IOException("damaged") }

        val outcome = coordinator().run(settings.copy(photoBaseDir = "/new/Phone", folderBaseDir = "/new/Docs"))

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0, exclusionsUnreadable = true), outcome)
        assertEquals(row, db.files().get("media:1"))
        assertEquals(listOf("/new/Docs/Download/a.pdf"), nas.files.keys.filter { it.startsWith("/new/") })
    }

    @Test
    fun `regression - the exclusion and the lock of a moved photo both follow it, also after a stop in between`() = runTest {
        val photo = photo(1)
        coordinator().run(mediaOnly)
        exclusionStore.excludePhotos(listOf(photo))
        db.locks().lock(LockEntity(LockScope.PHONE, "media:1"))
        val found = photo.copy(key = "media:9", uri = "content://media/9", name = "r.jpg", relativePath = "Pictures/r.jpg")
        mediaFiles[0] = found
        localData["media:9"] = localData.getValue("media:1")
        // The run ends right where the backup record would move.
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_lock BEFORE UPDATE ON locks BEGIN SELECT RAISE(ABORT, 'stop'); END")
        assertTrue(runCatching { coordinator().run(movedMedia) }.exceptionOrNull() is android.database.SQLException)
        assertTrue(exclusionStore.exclusions.first().excludes(found))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_lock")

        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(movedMedia))

        assertNull(db.files().get("media:1"))
        assertEquals(BackupStatus.DONE to oldPath, db.files().get("media:9")!!.let { it.status to it.remotePath })
        assertEquals(listOf("media:9"), db.locks().locked(LockScope.PHONE).first())
        assertEquals(setOf(ExcludedPhoto.of(found)), exclusionStore.exclusions.first().photos)
        assertEquals(setOf(oldPath), nas.files.keys)
    }

    @Test
    fun `regression - when an exclusion cannot follow a moved photo the record stays, no photo is uploaded and the next run does it`() = runTest {
        val photo = photo(1)
        coordinator().run(mediaOnly)
        exclusionStore.excludePhotos(listOf(photo))
        val row = db.files().get("media:1")
        mediaFiles[0] = photo.copy(key = "media:9", name = "r.jpg", relativePath = "Pictures/r.jpg")
        localData["media:9"] = localData.getValue("media:1")

        moveExclusions = false
        assertEquals(BackupOutcome.Finished(0, 0, 0, exclusionsUnreadable = true), coordinator().run(movedMedia))
        assertEquals(row, db.files().get("media:1"))
        assertEquals(setOf(oldPath), nas.files.keys)

        moveExclusions = true
        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(movedMedia))
        assertTrue(exclusionStore.exclusions.first().excludes(mediaFiles[0]))
        assertEquals(oldPath, db.files().get("media:9")!!.remotePath)
        assertEquals(setOf(oldPath), nas.files.keys)
    }

    private val moved = settings.copy(photoBaseDir = "/new/Phone")
    private val movedMedia = moved.copy(folders = emptyList())
    private val oldPath = "/photo/Phone/Camera/2026/03/IMG_1.jpg"
    private val newPath = "/new/Phone/Camera/2026/03/IMG_1.jpg"

    /** A connection that runs [onWrite] before each upload of data. */
    private fun connectWith(onWrite: () -> Unit): () -> RemoteFs = {
        val remote = nas.connect()
        object : RemoteFs by remote {
            override fun openWrite(path: String, offset: Long) = onWrite().let { remote.openWrite(path, offset) }
        }
    }

    @Test
    fun `regression - after another NAS folder the photo is copied there once and the old file and both locks stay`() = runTest {
        photo(1)
        coordinator().run(settings)
        db.locks().lock(LockEntity(LockScope.NAS, oldPath))
        photo(2)
        val updates = mutableListOf<Pair<Int, Int>>()

        val outcome = coordinator().run(moved) { done, total, _, _, _ -> updates += done to total }

        assertEquals(BackupOutcome.Finished(uploaded = 2, alreadyPresent = 0, failed = 0), outcome)
        assertEquals(2 to 2, updates.last())
        assertArrayEquals(localData["media:1"], nas.files[oldPath])
        assertArrayEquals(localData["media:1"], nas.files[newPath])
        val row = db.files().get("media:1")!!
        assertEquals(BackupStatus.DONE to newPath, row.status to row.remotePath)
        assertEquals(newPath, db.contentIndex().find(row.sha256!!)!!.remotePath)
        assertEquals(setOf(oldPath, newPath), db.locks().locked(LockScope.NAS).first().toSet())

        val written = nas.bytesWritten
        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(moved))
        assertEquals(written, nas.bytesWritten)
    }

    @Test
    fun `regression - a copy to another NAS folder that fails or stops keeps the record of the old copy and is tried again`() = runTest {
        photo(1)
        coordinator().run(settings)
        val before = db.files().get("media:1")!!

        connect = connectWith { throw RemoteFsException("disk full") }
        assertEquals(BackupOutcome.Finished(0, 0, failed = 1, notCopied = 1), coordinator().run(moved))
        assertEquals(before, db.files().get("media:1"))

        nas.failConnects = 10
        assertEquals(BackupOutcome.Unreachable(remaining = 1, uploaded = 0), coordinator().run(moved))
        assertEquals(before, db.files().get("media:1"))
        nas.failConnects = 0

        lateinit var run: Job
        connect = connectWith { run.cancel() }
        run = launch(start = CoroutineStart.LAZY) { coordinator().run(moved) }
        run.join()
        assertTrue(run.isCancelled)
        assertEquals(before, db.files().get("media:1"))
        assertArrayEquals(localData["media:1"], nas.files[oldPath])

        connect = nas::connect
        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), coordinator().run(moved))
        assertEquals(newPath, db.files().get("media:1")!!.remotePath)
    }

    @Test
    fun `a photo that left the phone or was not scanned keeps the path in the earlier NAS folder`() = runTest {
        photo(1)
        photo(2)
        coordinator().run(settings)
        mediaFiles.clear()
        covers = { it == "media:1" }

        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(moved))

        val rows = listOf("media:1", "media:2").map { db.files().get(it)!! }
        assertEquals(listOf(BackupStatus.PHONE_GONE, BackupStatus.DONE), rows.map { it.status })
        assertEquals(listOf(oldPath, "/photo/Phone/Camera/2026/03/IMG_2.jpg"), rows.map { it.remotePath })
        assertTrue(nas.files.keys.none { it.startsWith("/new/") })
    }

    @Test
    fun `regression - identical photos that shared one old NAS file share the new one, also with a new third one`() = runTest {
        fun copy(id: Int) = ScannedFile("media:$id", "media", "content://media/$id", "copy$id.jpg", "Download/copy$id.jpg", 1000, 1, march)
            .also { localData[it.key] = localData.getValue("media:1"); mediaFiles += it }
        photo(1)
        copy(2)
        coordinator().run(settings)
        val shared = db.files().get("media:1")!!.remotePath!!
        assertEquals(shared, db.files().get("media:2")!!.remotePath)
        copy(3)

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 2, failed = 0), coordinator().run(moved))

        val rows = (1..3).map { db.files().get("media:$it")!! }
        assertEquals(1, rows.map { it.status to it.remotePath }.distinct().size)
        assertEquals(BackupStatus.DONE, rows.first().status)
        assertEquals(setOf(shared, rows.first().remotePath), nas.files.keys)
        assertTrue(rows.first().remotePath!!.startsWith("/new/Phone/"))
    }

    @Test
    fun `regression - a photo that changed on the phone while it was copied is not touched by the result`() = runTest {
        val old = photo(1)
        coordinator().run(settings)
        val changed = old.copy(size = 7, modifiedAt = 2)
        connect = connectWith { kotlinx.coroutines.runBlocking { db.files().applyScan("media", listOf(changed)) { true } } }

        coordinator().run(moved)

        val row = db.files().get("media:1")!!
        assertEquals(BackupStatus.PENDING, row.status)
        assertEquals(null, row.remotePath)
        assertEquals(null, row.sha256)
        assertTrue(oldPath in nas.files)
    }

    @Test
    fun `regression - a file of a chosen folder is stored next to an edited file at its new path, once`() = runTest {
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        val old = "/backup/Phone/Download/Work/report.pdf"
        nas.put("/new/Docs/Download/Work/report.pdf", byteArrayOf(1))
        val changed = settings.copy(folderBaseDir = "/new/Docs")

        val outcome = coordinator().run(changed)

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), outcome)
        assertArrayEquals(localData["${download.source}:1"], nas.files[old])
        assertArrayEquals(byteArrayOf(1), nas.files["/new/Docs/Download/Work/report.pdf"])
        assertArrayEquals(localData["${download.source}:1"], nas.files["/new/Docs/Download/Work/report (1).pdf"])
        assertEquals("/new/Docs/Download/Work/report (1).pdf", db.files().get("${download.source}:1")!!.remotePath)

        val written = nas.bytesWritten
        assertEquals(BackupOutcome.Finished(0, 0, 0), coordinator().run(changed))
        assertEquals(written, nas.bytesWritten)
        assertEquals(3, nas.files.size)
    }

    @Test
    fun `a file of a chosen folder that is already at its new path is not uploaded again`() = runTest {
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        nas.put("/new/Docs/Download/Work/report.pdf", localData.getValue("${download.source}:1"))

        val outcome = coordinator().run(settings.copy(folderBaseDir = "/new/Docs"))

        assertEquals(BackupOutcome.Finished(uploaded = 0, alreadyPresent = 1, failed = 0), outcome)
        assertEquals("/new/Docs/Download/Work/report.pdf", db.files().get("${download.source}:1")!!.remotePath)
        assertEquals(2, nas.files.size)
    }

    @Test
    fun `regression - a file deleted from the phone while its copy failed is not reported as tried again`() = runTest {
        photo(1)
        photo(2)
        coordinator().run(settings)
        connect = connectWith {
            kotlinx.coroutines.runBlocking { db.files().applyScan("media", mediaFiles.filter { it.key == "media:2" }) { true } }
            throw RemoteFsException("disk full")
        }

        assertEquals(BackupOutcome.Finished(0, 0, failed = 2, notCopied = 1), coordinator().run(moved))

        assertEquals(BackupStatus.PHONE_GONE to oldPath, db.files().get("media:1")!!.let { it.status to it.remotePath })
    }

    @Test
    fun `regression - a new folder inside the old one never replaces the copy of another file`() = runTest {
        doc(1, "x.pdf")
        doc(2, "sub/Download/x.pdf")
        coordinator().run(settings)
        val other = "/backup/Phone/Download/sub/Download/x.pdf"

        val outcome = coordinator().run(settings.copy(folderBaseDir = "/backup/Phone/Download/sub"))

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), outcome)
        assertArrayEquals(localData["${download.source}:2"], nas.files[other])
        assertArrayEquals(localData["${download.source}:1"], nas.files["/backup/Phone/Download/sub/Download/x (1).pdf"])
        assertEquals("/backup/Phone/Download/sub/Download/x (1).pdf", db.files().get("${download.source}:1")!!.remotePath)
        assertEquals(BackupStatus.DONE, db.files().get("${download.source}:2")!!.status)
    }

    @Test
    fun `regression - a scan during a backup keeps a missing photo whose copy is in the NAS folder set now`() = runTest {
        photo(1)
        coordinator().run(settings)
        val twin = db.files().get("media:1")!!
        db.files().upsert(listOf(twin.copy(key = "media:9", uri = "content://media/9", status = BackupStatus.PHONE_GONE, remotePath = "/new/Phone/lost.jpg")))
        nas.failConnects = 10

        coordinator().run(moved)

        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:9")?.status)
    }

    private val docKey = "${download.source}:1"
    private val report = "/backup/Phone/Download/Work/report.pdf"
    private val report1 = "/backup/Phone/Download/Work/report (1).pdf"

    /** The phone file of [key] gets new content and a new time. */
    private fun change(key: String, seed: Int, data: ByteArray = Random(seed).nextBytes(60)) {
        val i = folderFiles.indexOfFirst { it.key == key }
        folderFiles[i] = folderFiles[i].copy(size = data.size.toLong(), modifiedAt = 1_000L + seed)
        localData[key] = data
    }

    private fun stored(path: String) = nas.files.getValue(path).toList()

    private fun local(key: String) = localData.getValue(key).toList()

    @Test
    fun `regression - a new file at the NAS path of a file gone from the phone does not replace its last copy`() = runTest {
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        folderFiles.clear()
        doc(2, "Work/report.pdf")

        coordinator().run(settings)

        assertEquals(local(docKey), stored(report))
        assertEquals(local("${download.source}:2"), stored(report1))
        assertEquals(BackupStatus.PHONE_GONE to report, db.files().get(docKey)!!.let { it.status to it.remotePath })
        assertEquals(report1, db.files().get("${download.source}:2")!!.remotePath)
    }

    @Test
    fun `a file that keeps changing has one NAS copy, also after failed and stopped runs`() = runTest {
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        db.locks().lock(LockEntity(LockScope.NAS, report))
        for (seed in 1..7) {
            change(docKey, seed)
            when (seed) {
                2 -> {
                    connect = connectWith { throw RemoteFsException("disk full") }
                    assertEquals(BackupOutcome.Finished(0, 0, failed = 1), coordinator().run(settings))
                }
                4 -> {
                    nas.failConnects = 10
                    coordinator().run(settings)
                    nas.failConnects = 0
                }
                6 -> {
                    lateinit var run: Job
                    connect = connectWith { run.cancel() }
                    run = launch(start = CoroutineStart.LAZY) { coordinator().run(settings) }
                    run.join()
                }
                else -> {
                    connect = nas::connect
                    assertEquals(BackupOutcome.Finished(1, 0, 0), coordinator().run(settings))
                    assertEquals(local(docKey), stored(report))
                }
            }
        }
        // Only the partial upload of the stopped run may be left.
        assertEquals(setOf(report), nas.files.keys.filterNot { it.endsWith(".part") }.toSet())
        assertEquals(BackupStatus.DONE to report, db.files().get(docKey)!!.let { it.status to it.remotePath })
        assertEquals(listOf(report), db.locks().locked(LockScope.NAS).first())
    }

    @Test
    fun `regression - a changed file stored under a conflict name replaces itself and not the other file`() = runTest {
        nas.put(report, byteArrayOf(1))
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        assertEquals(report1, db.files().get(docKey)!!.remotePath)
        change(docKey, 1)

        coordinator().run(settings)

        assertEquals(listOf<Byte>(1), stored(report))
        assertEquals(local(docKey), stored(report1))
        assertEquals(setOf(report, report1), nas.files.keys)
        assertEquals(report1, db.files().get(docKey)!!.remotePath)
    }

    @Test
    fun `regression - an own copy edited on the NAS is kept, and the next change adds no other file`() = runTest {
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        nas.put(report, byteArrayOf(7))

        for (seed in 1..2) {
            change(docKey, seed)
            coordinator().run(settings)
            assertEquals(listOf<Byte>(7), stored(report))
            assertEquals(local(docKey), stored(report1))
            assertEquals(setOf(report, report1), nas.files.keys)
        }
    }

    @Test
    fun `regression - a changed file goes to the new NAS folder and its older copy in the earlier folder stays`() = runTest {
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        val old = local(docKey)
        change(docKey, 1)

        coordinator().run(settings.copy(folderBaseDir = "/new/Docs"))

        val new = "/new/Docs/Download/Work/report.pdf"
        assertEquals(old, stored(report))
        assertEquals(local(docKey), stored(new))
        assertEquals(setOf(report, new), nas.files.keys)
        assertEquals(new, db.files().get(docKey)!!.remotePath)
    }

    @Test
    fun `regression - a changed file with a new name and the same key does not replace its copy under the old name`() = runTest {
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        val old = local(docKey)
        change(docKey, 1)
        folderFiles[0] = folderFiles[0].copy(name = "final.pdf", relativePath = "Work/final.pdf")

        coordinator().run(settings)

        val new = "/backup/Phone/Download/Work/final.pdf"
        assertEquals(old, stored(report))
        assertEquals(local(docKey), stored(new))
        assertEquals(setOf(report, new), nas.files.keys)
        assertEquals(new, db.files().get(docKey)!!.remotePath)
    }

    @Test
    fun `regression - a NAS file that is also the copy of another file is not replaced`() = runTest {
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        val old = local(docKey)
        val row = db.files().get(docKey)!!
        db.files().upsert(listOf(row.copy(key = "folder:other:1", source = "folder:other", status = BackupStatus.PHONE_GONE)))
        change(docKey, 1)

        coordinator().run(settings)

        assertEquals(old, stored(report))
        assertEquals(local(docKey), stored(report1))
        assertEquals(report, db.files().get("folder:other:1")!!.remotePath)
    }

    @Test
    fun `regression - a NAS file that another file got as its copy earlier in the same run is not replaced`() = runTest {
        nas.put(report, byteArrayOf(1))
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        val old = localData.getValue(docKey)
        change(docKey, 1)
        // A new phone file with the conflict name and the old content; newer, so it is first.
        val other = doc(2, "Work/report (1).pdf")
        folderFiles[1] = other.copy(capturedAt = 99)
        localData[other.key] = old

        coordinator().run(settings)

        assertEquals(old.toList(), stored(report1))
        assertEquals(report1, db.files().get(other.key)!!.remotePath)
        assertEquals("/backup/Phone/Download/Work/report (2).pdf", db.files().get(docKey)!!.remotePath)
        assertEquals(local(docKey), stored("/backup/Phone/Download/Work/report (2).pdf"))
        assertEquals(listOf<Byte>(1), stored(report))
    }

    @Test
    fun `a changed file deleted before its upload is missing on the phone, and is backed up when it comes back`() = runTest {
        doc(1, "Work/report.pdf")
        coordinator().run(settings)
        val old = local(docKey)
        change(docKey, 1)
        nas.failConnects = 10
        coordinator().run(settings)
        nas.failConnects = 0
        val changed = folderFiles.toList()
        folderFiles.clear()

        coordinator().run(settings)
        assertEquals(BackupStatus.PHONE_GONE to report, db.files().get(docKey)!!.let { it.status to it.remotePath })
        assertEquals(old, stored(report))

        folderFiles += changed
        coordinator().run(settings)
        val row = db.files().get(docKey)!!
        assertEquals(BackupStatus.DONE, row.status)
        assertEquals(local(docKey), stored(row.remotePath!!))
        assertEquals(old, stored(report))
    }

    @Test
    fun `a changed file with the content of a moved file takes over its backup`() = runTest {
        doc(1, "Work/report.pdf")
        val moved = doc(2, "Work/moved.pdf")
        coordinator().run(settings)
        folderFiles.removeAll { it.key == moved.key }
        change(docKey, 1, data = localData.getValue(moved.key))
        val written = nas.bytesWritten

        coordinator().run(settings)

        assertEquals(written, nas.bytesWritten)
        assertEquals(null, db.files().get(moved.key))
        assertEquals(BackupStatus.DONE to "/backup/Phone/Download/Work/moved.pdf", db.files().get(docKey)!!.let { it.status to it.remotePath })
        assertTrue(report in nas.files)
    }

    @Test
    fun `an edited photo is stored next to its older copy`() = runTest {
        val old = photo(1)
        coordinator().run(settings)
        val before = stored(oldPath)
        mediaFiles = mutableListOf(old.copy(size = 7, modifiedAt = 2))
        localData[old.key] = ByteArray(7)
        nas.failConnects = 10
        coordinator().run(settings)
        nas.failConnects = 0
        assertEquals(null to null, db.files().get(old.key)!!.let { it.sha256 to it.remotePath })

        coordinator().run(settings)

        assertEquals(before, stored(oldPath))
        assertEquals("/photo/Phone/Camera/2026/03/IMG_1 (1).jpg", db.files().get(old.key)!!.remotePath)
    }

    @Test
    fun `only uploads to and moves in the photo folder are told as changes of it`() = runTest {
        photo(1)
        doc(1, "Work/report.pdf")
        coordinator().run(settings.copy(photoFolderPerApp = false))
        assertEquals(1, photoFolderChanges)
        coordinator().run(settings.copy(photoFolderPerApp = false))
        assertEquals(1, photoFolderChanges)

        // The same content again: nothing is transferred.
        val copy = photo(2)
        localData[copy.key] = localData.getValue("media:1")
        assertEquals(BackupOutcome.Finished(0, 1, 0), coordinator().run(settings.copy(photoFolderPerApp = false)))
        assertEquals(1, photoFolderChanges)

        coordinator().run(settings)
        assertEquals(2, photoFolderChanges)
    }
}
