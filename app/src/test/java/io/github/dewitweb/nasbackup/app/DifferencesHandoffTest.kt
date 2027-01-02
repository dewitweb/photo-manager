// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.dewitweb.nasbackup.app.backup.BackupCoordinator
import io.github.dewitweb.nasbackup.app.backup.BackupOutcome
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.backup.NasVerifier
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.EXCLUDED_GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.RoomUploadIndex
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.delete.BatchPlan
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.InstallIdentity
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.settings.ExclusionStore
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.SecretCipher
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.status.BackupQuestion
import io.github.dewitweb.nasbackup.app.status.DiffSide
import io.github.dewitweb.nasbackup.app.status.DifferenceProof
import io.github.dewitweb.nasbackup.app.status.DifferencesCache
import io.github.dewitweb.nasbackup.app.status.DifferencesCacheState
import io.github.dewitweb.nasbackup.app.status.DifferencesIndex
import io.github.dewitweb.nasbackup.app.status.MissingBlock
import io.github.dewitweb.nasbackup.app.status.MissingGroups
import io.github.dewitweb.nasbackup.app.status.NasEvidence
import io.github.dewitweb.nasbackup.app.status.NasFact
import io.github.dewitweb.nasbackup.app.status.PhoneEvidence
import io.github.dewitweb.nasbackup.app.status.RowFingerprint
import io.github.dewitweb.nasbackup.app.status.VerifyLosses
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [33])
class DifferencesHandoffTest {
    class MediaProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor =
            MatrixCursor(projection).apply {
                if (denied) throw SecurityException("no access")
                val one = selection?.startsWith("${MediaStore.MediaColumns._ID} = ?") == true
                if (one || args?.contains(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()) == true) {
                    addRow(arrayOf<Any?>(1L, "clip.mp4", 3L, 1L, 1_000L, "DCIM/", "external_primary"))
                    if (newPhoto && !one) {
                        addRow(arrayOf<Any?>(2L, "new.jpg", 7L, 2L, 2_000L, "DCIM/", "external_primary"))
                        addRow(arrayOf<Any?>(3L, "other.jpg", 8L, 2L, 2_000L, "DCIM/", "external_primary"))
                    }
                }
            }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

        companion object {
            @Volatile var newPhoto = false
            @Volatile var denied = false
        }
    }

    private val dir = File("build/differences-handoff-tests/${UUID.randomUUID()}")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var db: BackupDatabase
    private lateinit var container: AppContainer
    private lateinit var repository: SettingsRepository
    private lateinit var exclusions: ExclusionStore
    private val settings = NasSettings(
        addresses = listOf(NasAddress("nas.local")), username = "user", password = "secret",
        photoBaseDir = "/photo", includeVideos = true,
    )
    private val row = BackupFileEntity(
        key = "media:1", source = "media", uri = "content://media/external_primary/file/1",
        name = "clip.mp4", relativePath = "DCIM/clip.mp4", size = 3, modifiedAt = 1_000, capturedAt = 1_000,
        status = BackupStatus.DONE, sha256 = "sha", remotePath = "/photo/clip.mp4",
    )

    @Before
    fun setup() = runBlocking {
        dir.mkdirs()
        MediaProvider.newPhoto = false
        MediaProvider.denied = false
        val context = ApplicationProvider.getApplicationContext<Application>()
        Robolectric.setupContentProvider(MediaProvider::class.java, MediaStore.AUTHORITY)
        shadowOf(context).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        db = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java).allowMainThreadQueries().build()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "settings.preferences_pb") }
        repository = SettingsRepository(store, SecretCipher { key })
        repository.save(settings)
        container = AppContainer(context)
        setField("database\$delegate", lazyOf(db))
        setField("settings\$delegate", lazyOf(repository))
        exclusions = ExclusionStore(store)
        setField("exclusionStore\$delegate", lazyOf(exclusions))
        db.files().upsert(listOf(row))
    }

    @After
    fun cleanup() {
        container.afterPhoneScan = null
        (getField("appScope") as CoroutineScope).cancel()
        scope.cancel()
        db.close()
        dir.deleteRecursively()
    }

    @Test
    fun `a later video-disabled scan cannot replace the earlier scan used for a saved comparison`() = runBlocking {
        val firstFinished = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        container.afterPhoneScan = {
            if (calls.getAndIncrement() == 0) {
                firstFinished.complete(Unit)
                releaseFirst.await()
            }
        }
        try {
            val first = async(Dispatchers.IO) { scan(settings) }
            withTimeout(10_000) { firstFinished.await() }
            val second = withTimeout(10_000) { scan(settings.copy(includeVideos = false)) }
            releaseFirst.complete(Unit)
            val original = withTimeout(10_000) { first.await() }
            val rows = db.imports().allFiles()
            val nas = nasEvidence()
            val oldPhone = evidence(original)
            val newPhone = evidence(second)
            val cache = DifferencesCache(File(dir, "comparison.json"))
            val state = DifferencesCacheState(scope, cache::read, cache::write)
            assertTrue(state.saveIfComplete(rows, emptyList(), oldPhone, nas, settings.deleteScope()))
            assertEquals(DiffSide.BOTH, cache.read()!!.rows.getValue(row.key).side)
            assertEquals(
                DiffSide.UNKNOWN,
                DifferencesIndex.comparison(rows, emptyList(), newPhone, nas, settings.deleteScope())!!.rows.getValue(row.key).side,
            )
        } finally {
            releaseFirst.complete(Unit)
        }
    }

    @Test
    fun `a row write after validation blocks the real handoff and prevents scheduling`() = runBlocking {
        val phone = evidence(scan(settings))
        val rows = db.imports().allFiles()
        val nas = nasEvidence()
        setEvidence(phone, nas, rows.associate { it.key to RowFingerprint.of(it) })
        val proof = DifferenceProof(settings.deleteScope(), nas.at, phone.at, DiffSide.BOTH, row)
        assertTrue(container.checkDifference(proof.scope, proof.checkedAt, proof.scannedAt, proof.side, proof.row))

        val changed = CompletableDeferred<Unit>()
        val commit = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(PhoneTarget(row.key, row.uri)))))
        val writer = async(Dispatchers.IO) {
            db.withTransaction {
                db.files().upsert(listOf(row.copy(uri = "content://media/changed")))
                changed.complete(Unit)
                commit.await()
            }
        }
        try {
            withTimeout(10_000) { changed.await() }
            val handoff = async(Dispatchers.IO) {
                started.complete(Unit)
                container.scheduleDifferencePhone(proof, plan)
            }
            withTimeout(10_000) { started.await() }
            assertFalse(withTimeoutOrNull(200) { handoff.await(); true } ?: false)
            val scanLock = getField("mediaScanLock") as Mutex
            val unlocked = scanLock.tryLock()
            if (unlocked) scanLock.unlock()
            assertFalse(unlocked)
            commit.complete(Unit)
            withTimeout(10_000) { writer.await() }
            assertNull(withTimeout(10_000) { handoff.await() })
            assertTrue(container.deletions.hidden.value.isEmpty())
        } finally {
            commit.complete(Unit)
        }
    }

    @Test
    fun `a new photo is listed as not backed up after a scan without a refresh, and no longer after a failed scan`() = runBlocking {
        // Robolectric cannot sync a folder.
        setField("installIdentity\$delegate", lazyOf(InstallIdentity(File(dir, "install"), syncDir = {})))
        // Asked to be backed up again and then gone from the phone: its row stays, but no scan sees the file.
        db.files().upsert(listOf(row.copy(key = "media:5", uri = "content://media/5", size = 9, status = BackupStatus.PENDING, remotePath = null)))
        val phone = evidence(scan(settings))
        setEvidence(phone, nasEvidence(), db.imports().allFiles().associate { it.key to RowFingerprint.of(it) })
        suspend fun until(id: String, side: DiffSide) = withTimeout(10_000) {
            container.differences.first { s -> s.entries.any { it.id == id && it.side == side } }
        }
        until(row.key, DiffSide.BOTH)

        MediaProvider.newPhoto = true
        scan(settings)
        val listed = until("media:2", DiffSide.NOT_BACKED_UP)
        assertEquals(BackupStatus.PENDING, listed.entries.single { it.id == "media:2" }.row!!.status)
        assertEquals(setOf("media:2", "media:3"), listed.entries.filter { it.side == DiffSide.NOT_BACKED_UP }.map { it.id }.toSet())
        assertEquals(DiffSide.UNKNOWN, listed.entries.single { it.id == "media:5" }.side)
        val pending = db.files().get("media:2")!!
        assertFalse(container.checkDifference(settings.deleteScope(), 2_000, phone.at, DiffSide.NOT_BACKED_UP, pending))

        MediaProvider.denied = true
        assertTrue(runCatching { scan(settings) }.isFailure)
        until("media:2", DiffSide.UNKNOWN)
        assertEquals(BackupStatus.PENDING, db.files().get("media:2")!!.status)
    }

    @Test
    fun `regression - a phone scan moves a photo and its lock together or not at all`() = runBlocking {
        MediaProvider.newPhoto = true
        scan(settings)
        val found = db.files().get("media:2")!!
        val content = ByteArray(7) { 7 }
        shadowOf(ApplicationProvider.getApplicationContext<Application>().contentResolver)
            .registerInputStreamSupplier(Uri.parse(found.uri)) { content.inputStream() }
        db.files().upsert(
            listOf(found.copy(key = "media:9", status = BackupStatus.PHONE_GONE, sha256 = Sha256.of(content), remotePath = "/photo/new.jpg")),
        )
        db.locks().lock(LockEntity(LockScope.PHONE, "media:9"))
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_lock BEFORE UPDATE ON locks BEGIN SELECT RAISE(ABORT, 'no lock move'); END")

        assertTrue(runCatching { scan(settings) }.isFailure)
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:9")!!.status)
        assertEquals(BackupStatus.PENDING, db.files().get("media:2")!!.status)
        assertEquals(listOf("media:9"), db.locks().locked(LockScope.PHONE).first())

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_lock")
        scan(settings)
        assertNull(db.files().get("media:9"))
        assertEquals(BackupStatus.DONE, db.files().get("media:2")!!.status)
        assertEquals(listOf("media:2"), db.locks().locked(LockScope.PHONE).first())
    }

    private fun nasGone(key: String, source: String = "media") =
        row.copy(key = key, source = source, status = BackupStatus.NAS_GONE, remotePath = "/photo/$key", lastError = GONE_ACKNOWLEDGED)

    @Test
    fun `regression - a missing file of a removed folder is not asked about and keeps its evidence`() = runBlocking {
        val folder = BackupFolder("content://tree/docs", "Docs")
        db.files().upsert(listOf(nasGone("media:7"), nasGone("doc", folder.source)))

        assertEquals(BackupQuestion(listOf("media:7")), container.backupQuestion(repository.current()))
        assertEquals(1, container.backUpMissingAgain(listOf("media:7", "doc")))
        assertEquals(BackupStatus.PENDING, db.files().get("media:7")!!.status)
        assertEquals(nasGone("doc", folder.source), db.files().get("doc"))
        assertEquals(setOf(MissingBlock.FOLDER_REMOVED), container.backUpSkipped(listOf("media:7", "doc")))
        assertEquals(MissingBlock.FOLDER_REMOVED, container.missingGroupActions.backUpAgain(nasGone("doc", folder.source)))
        assertNull(container.backupQuestion(repository.current()))

        repository.save(settings.copy(folderBaseDir = "/docs", folders = listOf(folder)))
        assertEquals(BackupQuestion(listOf("doc")), container.backupQuestion(repository.current()))
        assertEquals(1, container.backUpMissingAgain(listOf("doc")))
    }

    @Test
    fun `regression - with videos off a missing video is not asked about, keeps its evidence and tells why`() = runBlocking {
        val photo = nasGone("media:8").copy(name = "a.jpg", relativePath = "DCIM/a.jpg")
        val video = nasGone("media:7")
        db.files().upsert(listOf(video, photo))
        repository.save(settings.copy(includeVideos = false))

        assertEquals(BackupQuestion(listOf("media:8")), container.backupQuestion(repository.current()))
        assertEquals(MissingBlock.VIDEOS_OFF, container.missingGroupActions.backUpAgain(video))
        assertEquals(MissingBlock.VIDEOS_OFF, container.backupDifference(DifferenceProof(settings.deleteScope(), 1, 1, DiffSide.PHONE_ONLY, video)))
        assertEquals(1, container.backUpMissingAgain(listOf("media:7", "media:8")))
        assertEquals(setOf(MissingBlock.VIDEOS_OFF), container.backUpSkipped(listOf("media:7", "media:8")))
        assertEquals(video, db.files().get("media:7"))

        repository.save(settings)
        assertEquals(BackupQuestion(listOf("media:7")), container.backupQuestion(repository.current()))
    }

    @Test
    fun `only waiting and failed videos that are not excluded are not taken, and only while videos are off`() = runBlocking {
        fun waiting(key: String, name: String, folder: String = "DCIM", status: BackupStatus = BackupStatus.PENDING) =
            row.copy(key = key, name = name, relativePath = "$folder/$name", status = status, remotePath = null)
        db.files().upsert(
            listOf(
                waiting("media:2", "a.mp4"), waiting("media:3", "b.mp4", status = BackupStatus.FAILED), waiting("media:4", "c.jpg"),
                waiting("media:5", "d.mp4", folder = "Other"), nasGone("media:6"),
            ),
        )
        exclusions.setFolderExcluded("Other", true)
        assertTrue(container.videosNotTaken.first().isEmpty())

        repository.save(settings.copy(includeVideos = false))
        assertEquals(setOf("media:2", "media:3"), container.videosNotTaken.first().map { it.key }.toSet())
    }

    @Test
    fun `unreadable exclusions block the question and queue nothing`() = runBlocking {
        db.files().upsert(listOf(nasGone("media:7")))
        val broken = object : DataStore<Preferences> {
            override val data = flow<Preferences> { throw IOException("disk") }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("disk")
        }
        setField("exclusionStore\$delegate", lazyOf(ExclusionStore(broken)))

        assertEquals(BackupQuestion(listOf("media:7"), blocked = true), container.backupQuestion(repository.current()))
        assertNull(container.backUpMissingAgain(listOf("media:7")))
        assertEquals(nasGone("media:7"), db.files().get("media:7"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `regression - the status screen tells what the files of a NAS check are now`() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        fun backedUp(id: Int, folder: String, status: BackupStatus, lastError: String? = null) = row.copy(
            key = "media:$id", name = "$id.jpg", relativePath = "$folder/$id.jpg", status = status, remotePath = "/photo/$id.jpg", lastError = lastError,
        )
        exclusions.setFolderExcluded("Secret", true)
        db.files().upsert(
            listOf(
                backedUp(21, "DCIM", BackupStatus.DONE), backedUp(22, "Secret", BackupStatus.DONE), backedUp(23, "DCIM", BackupStatus.PHONE_GONE),
                backedUp(24, "DCIM", BackupStatus.PHONE_GONE, IMPORT_UNSETTLED),
            ),
        )
        val nas = FakeNas().apply { put(requireNotNull(row.remotePath), byteArrayOf(1, 2, 3)) }
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val vm = container.statusViewModel(BackupScheduler(context), NasVerifier(db.files(), connector = { { nas.connect() } })::verifyWithFacts)
        val watching = launch(Dispatchers.Default) { vm.state.collect {} }
        suspend fun until(losses: VerifyLosses) = withTimeout(10_000) { vm.state.first { it.verifyResult != null && it.verifyLosses == losses } }
        try {
            withTimeout(10_000) { vm.state.first { it.configured } }
            vm.verifyNas()
            assertEquals(VerifyResult.Checked(checked = 5, missing = 4), until(VerifyLosses(missing = 1, excluded = 1, bothGone = 1, unnamed = 1)).verifyResult)

            container.acknowledgeMissing(listOf(db.files().get("media:23")!!))
            until(VerifyLosses(missing = 1, excluded = 1, unnamed = 1))
        } finally {
            watching.cancelAndJoin()
            // Its work on other threads may still use Main, which must be over before Main is reset.
            withTimeout(10_000) { vm.viewModelScope.coroutineContext.job.cancelAndJoin() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `OK confirms each missing file only as it was shown`() = runBlocking {
        val shown = listOf(BackupStatus.PHONE_GONE, BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE, BackupStatus.PHONE_GONE)
            .mapIndexed { i, status -> row.copy(key = "media:1$i", status = status) }
        db.files().upsert(shown.dropLast(1) + shown.last().copy(status = BackupStatus.BOTH_GONE))

        container.acknowledgeMissing(shown)

        assertEquals(setOf("media:10", "media:11", "media:13"), container.goneFiles.first().rows.map { it.key }.toSet())
        assertEquals(listOf("media:13"), container.goneFiles.first().unseen.map { it.key })
    }

    /** The side of the scanned photo media:2 (7 bytes), once media:3, which nothing on the NAS can be, is listed. */
    private suspend fun sideOfNewPhoto(): DiffSide {
        setField("installIdentity\$delegate", lazyOf(InstallIdentity(File(dir, "install"), syncDir = {})))
        MediaProvider.newPhoto = true
        scan(settings)
        val photo = db.files().get("media:2")!!
        assertEquals(BackupStatus.PENDING, photo.status)
        assertNull(photo.sha256)
        assertNull(photo.remotePath)
        return withTimeout(10_000) {
            container.differences.first { s -> s.entries.any { it.id == "media:3" && it.side == DiffSide.NOT_BACKED_UP } }
        }.entries.single { it.id == "media:2" }.side
    }

    private val backedUp = row.copy(
        key = "media:2", uri = "content://media/external_primary/file/2", name = "new.jpg", relativePath = "DCIM/new.jpg", size = 7,
        modifiedAt = 1_000, capturedAt = 2_000, sha256 = "new", remotePath = "/photo/new.jpg",
    )

    @Test
    fun `regression - a backed-up photo with only a new modification time is not listed as only on the phone`() = runBlocking {
        db.files().upsert(listOf(backedUp))
        db.contentIndex().put("new", "/photo/new.jpg", 7, null)
        assertEquals(DiffSide.UNKNOWN, sideOfNewPhoto())
    }

    @Test
    fun `regression - after a reinstall a photo with an indexed NAS copy is not listed as only on the phone`() = runBlocking {
        val pinned = settings.copy(hostKeyFingerprint = "SHA256:x")
        repository.save(pinned)
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO nas_index_files (scope, photoRoot, path, size, modifiedAt, sha256, seenRun) VALUES (?, '/photo', '/photo/new.jpg', 7, 1, 'new', 'r')",
            arrayOf<Any?>(repository.current().deleteScope()),
        )
        assertEquals(DiffSide.UNKNOWN, sideOfNewPhoto())
    }

    @Test
    fun `regression - a backed-up photo back under a new id that cannot be read is not listed as only on the phone`() = runBlocking {
        db.files().upsert(listOf(backedUp.copy(key = "media:9", uri = "content://media/external_primary/file/9", status = BackupStatus.PHONE_GONE)))
        assertEquals(DiffSide.UNKNOWN, sideOfNewPhoto())
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:9")!!.status)
    }

    @Test
    fun `a photo whose NAS path holds another version may be backed up again and is uploaded next to it`() = runBlocking {
        val nas = FakeNas()
        val session = NasSessionProvider({ settings }, scope, connector = { { nas.connect() } })
        setField("nasSessions\$delegate", lazyOf(session))
        val path = "/photo/2001/01/clip.mp4"
        val older = byteArrayOf(9, 9, 9)
        nas.put(path, older)
        val missing = row.copy(status = BackupStatus.NAS_GONE, remotePath = path)
        suspend fun check(row: BackupFileEntity): MissingBlock? {
            db.files().upsert(listOf(row))
            return container.missingGroupActions.check(row)
        }

        // Its content is known and the NAS file can be it: a NAS check has to tell.
        assertEquals(MissingBlock.REAPPEARED, check(missing))
        // Another size: not this file.
        nas.put(path, byteArrayOf(9))
        assertNull(check(missing))
        // Edited on the phone while its NAS copy was missing: the NAS file is of before that.
        nas.put(path, older)
        val edited = missing.copy(sha256 = null)
        assertNull(check(edited))

        assertEquals(1, container.backUpMissingAgain(listOf(row.key)))
        val content = byteArrayOf(1, 2, 3)
        val outcome = BackupCoordinator(
            dao = db.files(), index = RoomUploadIndex(db.contentIndex()),
            scanMedia = { listOf(ScannedFile(row.key, row.source, row.uri, row.name, row.relativePath, row.size, row.modifiedAt, row.capturedAt)) },
            mediaScope = { { true } }, scanFolder = { emptyList() },
            openFile = { e -> TestFile(e.name, content, Instant.parse("2001-01-15T10:00:00Z"), e.relativePath, e.key, null) },
            connector = { { nas.connect() } }, zone = ZoneId.of("UTC"),
        ).run(settings.copy(hostKeyFingerprint = "SHA256:x", photoFolderPerApp = false))

        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), outcome)
        assertArrayEquals(older, nas.files[path])
        val saved = db.files().get(row.key)!!
        assertEquals(BackupStatus.DONE, saved.status)
        assertNotEquals(path, saved.remotePath)
        assertArrayEquals(content, nas.files[saved.remotePath])
    }

    @Test
    fun `an excluded photo gone from the NAS keeps its record, is told apart and cannot be backed up again`() = runBlocking {
        val missing = row.copy(status = BackupStatus.NAS_GONE)
        val lostBoth = row.copy(key = "media:2", name = "b.mp4", relativePath = "DCIM/b.mp4", status = BackupStatus.BOTH_GONE)
        val offPhone = row.copy(key = "media:3", name = "c.mp4", relativePath = "DCIM/c.mp4", status = BackupStatus.PHONE_GONE)
        db.files().upsert(listOf(missing, lostBoth, offPhone))
        exclusions.setFolderExcluded("DCIM", true)

        val groups = container.goneFiles.first().let { MissingGroups.of(it.unseen, settings, it.excluded) }
        assertEquals(listOf(listOf(missing), emptyList(), listOf(lostBoth), listOf(offPhone)), listOf(groups.excludedNas, groups.nas, groups.both, groups.restorable))
        assertEquals(0, container.backUpMissingAgain(listOf(row.key)))
        assertEquals(MissingBlock.EXCLUDED, container.missingGroupActions.backUpAgain(missing))
        val proof = DifferenceProof(settings.deleteScope(), 1, 1, DiffSide.PHONE_ONLY, missing)
        assertEquals(MissingBlock.EXCLUDED, container.backupDifference(proof))
        assertEquals(missing, db.files().get(row.key))
        val copy = container.deleteExecutor.nasFacts(requireNotNull(row.remotePath)).phoneCopies.single()
        assertEquals(true, copy.excluded)

        exclusions.setFolderExcluded("DCIM", false)
        assertEquals(1, container.backUpMissingAgain(listOf(row.key)))
        assertEquals(BackupStatus.PENDING, db.files().get(row.key)!!.status)
    }

    @Test
    fun `a phone scan keeps an exclusion up to date with an edited photo`() = runBlocking {
        val old = row.copy(size = 2, modifiedAt = 500, status = BackupStatus.PENDING, sha256 = null, remotePath = null)
        db.files().upsert(listOf(old))
        exclusions.excludePhotos(listOf(ScannedFile(old.key, old.source, old.uri, old.name, old.relativePath, old.size, old.modifiedAt, old.capturedAt)))

        scan(settings)

        val photo = exclusions.exclusions.first().photos.single()
        assertEquals(Triple("media:1", 3L, 1_000L), Triple(photo.key, photo.size, photo.modifiedAt))
    }

    @Test
    fun `regression - a phone scan is not applied when the exclusions cannot follow it`() = runBlocking {
        val old = row.copy(key = "media:9", status = BackupStatus.PENDING, sha256 = null, remotePath = null)
        db.files().upsert(listOf(old))
        setField("exclusionStore\$delegate", lazyOf(ExclusionStore(object : DataStore<Preferences> {
            override val data = flow<Preferences> { throw IOException("disk") }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("disk")
        })))

        assertTrue(runCatching { scan(settings) }.isFailure)

        assertEquals(old, db.files().get(old.key))
    }

    private fun nasEvidence() = NasEvidence(
        settings.deleteScope(), 2_000,
        mapOf(row.key to NasFact(row.key, requireNotNull(row.remotePath), row.sha256, row.status, true)),
    )

    private fun setField(name: String, value: Any) {
        AppContainer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(container, value)
    }

    private fun getField(name: String): Any =
        AppContainer::class.java.getDeclaredField(name).apply { isAccessible = true }.get(container)

    private suspend fun scan(current: NasSettings): Any = suspendCoroutineUninterceptedOrReturn { continuation ->
        val method = AppContainer::class.java.getDeclaredMethod("scanPhone", NasSettings::class.java, Continuation::class.java)
        method.isAccessible = true
        try {
            method.invoke(container, current, continuation)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    } ?: error("Phone scan failed")

    private fun evidence(scan: Any): PhoneEvidence =
        scan.javaClass.getDeclaredMethod("getEvidence").apply { isAccessible = true }.invoke(scan) as PhoneEvidence

    @Suppress("UNCHECKED_CAST")
    private fun setEvidence(phone: PhoneEvidence, nas: NasEvidence, rows: Map<String, RowFingerprint>) {
        val type = Class.forName("${AppContainer::class.java.name}\$DiffEvidence")
        val constructor = type.declaredConstructors.single { it.parameterCount == 3 }.apply { isAccessible = true }
        (getField("diffEvidence") as MutableStateFlow<Any>).value = constructor.newInstance(phone, nas, rows)
    }

    @Test
    fun `regression - backing up missing files again tells when the exclusions cannot be read and queues nothing`() = runBlocking {
        val missing = row.copy(status = BackupStatus.NAS_GONE)
        db.files().upsert(listOf(missing))
        val unreadable = object : DataStore<Preferences> {
            override val data = flow<Preferences> { throw IOException("cannot read") }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw IOException("cannot read")
        }
        setField("exclusionStore\$delegate", lazyOf(ExclusionStore(unreadable)))

        assertNull(container.backUpMissingAgain(listOf(row.key)))
        assertEquals(MissingBlock.FAILED, container.missingGroupActions.backUpAgain(missing))
        assertEquals(missing, db.files().get(row.key))
    }

    /** The keys the warning shows now: of the normal group for files gone from the NAS, and of the excluded ones. */
    private suspend fun warned() = container.goneFiles.first().let { MissingGroups.of(it.unseen, settings, it.excluded) }
        .let { groups -> groups.nas.map { it.key } to groups.excludedNas.map { it.key } }

    /** A NAS check that finds the photo folder, without the photo unless it was put back. */
    private suspend fun checkNas(nas: FakeNas) {
        nas.put("/photo/other.jpg", byteArrayOf(1))
        NasVerifier(db.files(), connector = { { nas.connect() } }).verify(settings)
    }

    @Test
    fun `an excluded photo gone from the NAS and seen warns normally once included again, and is never uploaded by itself`() = runBlocking {
        exclusions.setFolderExcluded("DCIM", true)
        val nas = FakeNas()
        checkNas(nas)
        assertEquals(emptyList<String>() to listOf(row.key), warned())

        container.acknowledgeExcludedMissing(listOf(row.key))
        checkNas(nas)
        assertEquals(emptyList<String>() to emptyList<String>(), warned())
        assertEquals(listOf(row.key), container.goneFiles.first().let { MissingGroups.of(it.rows, settings, it.excluded) }.excludedNas.map { it.key })

        exclusions.setFolderExcluded("DCIM", false)
        assertEquals(listOf(row.key) to emptyList<String>(), warned())
        assertTrue(db.files().pending().isEmpty())
        assertEquals(1, container.backUpMissingAgain(listOf(row.key)))
    }

    @Test
    fun `a normal warning already seen stays seen when it is acknowledged as excluded too`() = runBlocking {
        db.files().upsert(listOf(row.copy(status = BackupStatus.NAS_GONE)))
        container.acknowledgeMissing(listOf(requireNotNull(db.files().get(row.key))))
        exclusions.setFolderExcluded("DCIM", true)
        container.acknowledgeExcludedMissing(listOf(row.key))
        exclusions.setFolderExcluded("DCIM", false)
        assertEquals(emptyList<String>() to emptyList<String>(), warned())
    }

    @Test
    fun `the NAS copy of an excluded photo that is back ends the report and a new loss is told again`() = runBlocking {
        exclusions.setFolderExcluded("DCIM", true)
        val nas = FakeNas()
        checkNas(nas)
        container.acknowledgeExcludedMissing(listOf(row.key))

        nas.put(requireNotNull(row.remotePath), byteArrayOf(1, 2, 3))
        checkNas(nas)
        assertEquals(row, db.files().get(row.key))
        assertTrue(container.goneFiles.first().rows.isEmpty())

        nas.files.remove(row.remotePath)
        checkNas(nas)
        assertEquals(emptyList<String>() to listOf(row.key), warned())
    }

    @Test
    fun `with unreadable exclusions nothing is told as excluded and one seen as excluded does not warn`() = runBlocking {
        val seen = row.copy(key = "media:2", status = BackupStatus.NAS_GONE, lastError = EXCLUDED_GONE_ACKNOWLEDGED)
        db.files().upsert(listOf(row.copy(status = BackupStatus.NAS_GONE), seen))
        exclusions.setFolderExcluded("DCIM", true)
        setField("exclusionStore\$delegate", lazyOf(ExclusionStore(object : DataStore<Preferences> {
            override val data = flow<Preferences> { throw IOException("cannot read") }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw IOException("cannot read")
        })))

        assertEquals(listOf(row.key) to emptyList<String>(), warned())
        val all = container.goneFiles.first()
        assertEquals(setOf(row.key, seen.key) to emptySet<String>(), all.rows.map { it.key }.toSet() to all.excluded)
    }
}
