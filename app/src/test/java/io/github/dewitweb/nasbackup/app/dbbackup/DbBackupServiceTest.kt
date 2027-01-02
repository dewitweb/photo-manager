// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import android.content.Context
import android.database.SQLException
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.dewitweb.nasbackup.app.backup.BackupCoordinator
import io.github.dewitweb.nasbackup.app.backup.BackupOutcome
import io.github.dewitweb.nasbackup.app.backup.NasVerifier
import io.github.dewitweb.nasbackup.app.backup.runForCurrentTarget
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.EXCLUDED_GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.RoomUploadIndex
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.DbBackupStatus
import io.github.dewitweb.nasbackup.app.settings.FolderAccessMissingException
import io.github.dewitweb.nasbackup.app.settings.FolderGrants
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.SecretCipher
import io.github.dewitweb.nasbackup.app.settings.SettingsConflictException
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.core.media.DB_BACKUP_DIR
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

@RunWith(AndroidJUnit4::class)
class DbBackupServiceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), BackupDatabase::class.java)

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = TestScope(UnconfinedTestDispatcher())
    private val nas = FakeNas()
    private lateinit var old: BackupDatabase
    private lateinit var live: BackupDatabase
    private lateinit var repo: SettingsRepository

    /** The old phone's settings, so the new phone starts without a restore choice. */
    private lateinit var oldRepo: SettingsRepository
    private var now = Instant.parse("2026-05-01T10:00:00Z").toEpochMilli()
    private var random = 0

    private val settings = NasSettings(
        addresses = listOf(NasAddress("nas")), username = "u", password = "p", hostKeyFingerprint = "SHA256:x", photoBaseDir = "/photo",
    )

    /** The new phone: what the media scan finds and the content of each file. */
    private val phone = mutableListOf<ScannedFile>()
    private val content = mutableMapOf<String, String>()
    private var mediaAccess = true
    private var exclusionsKept = true
    private var exclusionsFollow = true
    private var onHash: (String) -> Unit = {}
    private val mediaScanLock = Mutex()
    private var mounted = setOf("external_primary")

    /** Thrown when connecting, as a NAS with a wrong password or unknown host key would. */
    private var connectError: IOException? = null

    /** Folder access the service gave back; [stuckGrant] cannot be given back, [lostGrants] are no longer held. */
    private val released = mutableListOf<String>()
    private var stuckGrant: String? = null
    private val lostGrants = mutableSetOf<String>()
    private var onRelease: (String) -> Unit = {}
    private lateinit var grants: FolderGrants

    @Before
    fun setUp() {
        old = Room.databaseBuilder(context, BackupDatabase::class.java, "old-${System.nanoTime()}.db").allowMainThreadQueries().build()
        live = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java).allowMainThreadQueries().build()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        fun repository(): SettingsRepository {
            val file = tmp.newFolder().resolve("settings.preferences_pb")
            return SettingsRepository(PreferenceDataStoreFactory.create(scope = scope.backgroundScope) { file }, SecretCipher { key })
        }
        repo = repository()
        oldRepo = repository()
        grants = FolderGrants(
            repo,
            release = { onRelease(it); if (it == stuckGrant) throw SecurityException("busy") else released += it },
            held = { it !in lostGrants },
        )
        Dispatchers.setMain(UnconfinedTestDispatcher(scope.testScheduler))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        old.close()
        live.close()
    }

    private fun sha(c: Char) = c.toString().repeat(64)

    private fun row(
        key: String,
        size: Long,
        status: BackupStatus,
        sha: String?,
        remotePath: String? = null,
        name: String = "$key.jpg",
        volume: String = "external_primary",
    ) = BackupFileEntity(key, "media", "content://media/$volume/images/media/$key", name, "DCIM/$name", size, 1, 1, status, sha, remotePath)

    private fun onPhone(key: String, size: Long, content: String?, name: String = "$key.jpg") {
        phone += ScannedFile(key, "media", "content://media/external_primary/images/media/$key", name, "DCIM/$name", size, 7, 7)
        if (content != null) this.content[key] = content
    }

    private fun service(db: BackupDatabase = live, settings: SettingsRepository = repo, probe: ThreadProbe? = null, runLock: Mutex = Mutex()) = DbBackupService(
        database = db,
        settings = settings,
        connector = { { connectError?.let { throw it } ?: nas.connect() } },
        creator = SnapshotCreator(db, tmp.root.resolve("create"), clock = { Instant.ofEpochMilli(now) }, random = { "%08x".format(++random) }),
        importDir = tmp.root.resolve("import"),
        openCopy = { BackupDatabase.openCopy(context, it) },
        reconciler = ImportReconciler(
            db,
            scan = { probe?.ran("scan"); if (mediaAccess) phone.toList() else throw SecurityException("no access") },
            covers = { { true } },
            readable = { { true } },
            hash = { e -> onHash(e.key); probe?.ran("hash ${e.key}"); content[e.key] ?: throw IOException("unreadable") },
            mountedVolumes = { mounted },
            mediaScanLock = mediaScanLock,
            beforeScan = { _, _ -> exclusionsKept },
            beforeMove = { exclusionsFollow },
        ),
        clock = { now },
        runLock = runLock,
        grants = if (settings === repo) grants else FolderGrants(settings),
    )

    /** Restores a backup listed with [listed], which are still the phone's settings. */
    private suspend fun DbBackupService.restoreListed(listed: NasSettings, entry: SnapshotEntry): DbRestoreResult {
        repo.save(listed)
        return restore(listed.deleteScope(), entry)
    }

    /** Saves [saved] as the settings of [phone] and backs up with them. */
    private suspend fun DbBackupService.backupSaved(saved: NasSettings, phone: SettingsRepository = repo): DbBackupResult {
        phone.save(saved)
        return backupNow().first
    }

    /** The old phone's database, published on the NAS like a daily backup. */
    private suspend fun publishOld(): SnapshotEntry {
        oldRepo.addRestoreDecided(NasIdentity.of(settings))
        assertEquals(DbBackupResult.Published, service(old, oldRepo).backupSaved(settings, oldRepo))
        return service().list(settings).single()
    }

    private suspend fun oldPhone() {
        old.files().upsert(
            listOf(
                row("media:1", 10, BackupStatus.DONE, sha('a'), "/photo/2026/03/a.jpg"),
                row("media:2", 20, BackupStatus.DONE, sha('b'), "/photo/2026/03/b.jpg"),
                row("media:3", 30, BackupStatus.DONE, sha('d'), "/photo/2026/03/d.jpg"),
                row("media:4", 40, BackupStatus.EXCLUDED, sha('c')),
                row("media:5", 50, BackupStatus.DONE, sha('e'), "/photo/../etc/e.jpg"),
                row("folder:x:1", 60, BackupStatus.DONE, sha('f'), "/photo/2026/03/f.jpg").copy(source = "folder:x"),
            ),
        )
        old.contentIndex().put(ContentIndexEntity(sha('a'), "/photo/2026/03/a.jpg", 10, 5))
        old.contentIndex().put(ContentIndexEntity(sha('b'), "/photo/2026/03/b.jpg", 20, 5))
        old.locks().lock(LockEntity(LockScope.PHONE, "media:1"))
        old.locks().lock(LockEntity(LockScope.NAS, "/photo/2026/03/d.jpg"))
        old.locks().lock(LockEntity(LockScope.NAS, "/etc/passwd"))
        nas.put("/photo/2026/03/a.jpg", ByteArray(10))
        nas.put("/photo/2026/03/d.jpg", ByteArray(30))
    }

    @Test
    fun `a restore maps rows by content only, keeps exclusions and offers only what the NAS proves`() = scope.runTest {
        oldPhone()
        val entry = publishOld()
        val published = nas.files.toMap()
        onPhone("media:100", 10, "a".repeat(64), name = "IMG_new.jpg")
        onPhone("media:101", 40, sha('c'))
        onPhone("media:102", 20, sha('9'))
        onPhone("media:103", 20, sha('b'))

        assertFalse(service().isDecided(settings))
        val (result, reconciled) = service().restoreListed(settings, entry)

        assertEquals(ImportResult(onNas = 2, goneFromNas = 1, exclusions = 1, index = 1, locks = 2, skipped = 2), result)
        assertEquals(0, reconciled.waiting)
        assertTrue(reconciled.unmatchedExclusions.isEmpty())
        val files = live.files()
        // Same content under a new ID: takes over the backup and its lock, nothing is uploaded again.
        files.get("media:100")!!.let {
            assertEquals(BackupStatus.DONE, it.status)
            assertEquals("/photo/2026/03/a.jpg", it.remotePath)
        }
        assertEquals(listOf("media:100"), live.locks().locked(LockScope.PHONE).first())
        assertEquals(BackupStatus.EXCLUDED, files.get("media:101")!!.status)
        assertEquals(BackupStatus.PENDING, files.get("media:102")!!.status)
        // On the phone, proven gone from the NAS: backing up again is offered, not done.
        assertEquals(BackupStatus.NAS_GONE, files.get("media:103")!!.status)
        // Not on this phone, on the NAS: restoring is offered.
        files.get("imported:media:3")!!.let {
            assertEquals(BackupStatus.PHONE_GONE, it.status)
            assertNull(it.lastError)
            assertEquals(ImportedStorage.PRIMARY, it.uri)
        }
        assertNull(files.get("imported:media:5"))
        assertNull(files.get("imported:folder:x:1"))
        // Only index entries the NAS has; locks only under the photo folder.
        assertEquals("/photo/2026/03/a.jpg", live.contentIndex().find(sha('a'))!!.remotePath)
        assertNull(live.contentIndex().find(sha('b')))
        assertEquals(listOf("/photo/2026/03/d.jpg"), live.locks().locked(LockScope.NAS).first())
        assertFalse(service().held(reconciled.compared)(files.get("media:102")!!))
        // The NAS backups are untouched and the choice is remembered.
        assertEquals(published, nas.files.toMap().filterKeys { it in published })
        assertTrue(service().isDecided(settings))
    }

    /** Merges a backup with [files] and phone locks on [locked]; every NAS file is there. Returns the number of locks added. */
    private suspend fun mergeLocked(files: List<BackupFileEntity>, vararg locked: String): Int {
        val importer = DbImporter(live)
        val rows = ImportedRows(files, emptyList(), locked.map { LockEntity(LockScope.PHONE, it) })
        return importer.merge(rows, "/photo", importer.nasChecks(rows, "/photo").mapValues { true }).locks
    }

    private suspend fun phoneLocks() = live.locks().locked(LockScope.PHONE).first().sorted()

    private fun backedUp(key: String, sha: Char) = row(key, 10, BackupStatus.DONE, sha(sha), "/photo/2026/03/$sha.jpg")

    @Test
    fun `regression - the lock of a backup row with content this phone knows goes to that phone file`() = scope.runTest {
        live.files().upsert(
            listOf(
                backedUp("media:101", 'a'), backedUp("media:102", 'a'), backedUp("folder:x:1", 'a').copy(source = "folder:x"),
                row("media:103", 10, BackupStatus.PENDING, sha('b')),
                row("media:104", 10, BackupStatus.NAS_GONE, sha('c'), "/photo/2026/03/c.jpg"),
                row("media:105", 10, BackupStatus.EXCLUDED, sha('d')),
                backedUp("media:106", 'e').copy(status = BackupStatus.PHONE_GONE, lastError = DELETED_IN_APP),
            ),
        )
        val before = live.files().bySource("media")
        val files = listOf(
            backedUp("media:1", 'a'), backedUp("media:2", 'b'), backedUp("media:3", 'c'),
            row("media:4", 10, BackupStatus.EXCLUDED, sha('d')), backedUp("media:5", 'e'), backedUp("media:6", 'a'),
        )

        assertEquals(4, mergeLocked(files, "media:1", "media:2", "media:3", "media:4", "media:5", "media:6", "media:7"))

        assertEquals(listOf("media:101", "media:103", "media:104", "media:105"), phoneLocks())
        assertEquals(before, live.files().bySource("media"))
    }

    @Test
    fun `a lock in a backup goes to the same key first and adds nothing when an identical photo is locked`() = scope.runTest {
        live.files().upsert(listOf(backedUp("media:1", 'a'), backedUp("media:2", 'a'), backedUp("media:3", 'b'), backedUp("media:4", 'b')))
        live.locks().lock(LockEntity(LockScope.PHONE, "media:4"))

        assertEquals(1, mergeLocked(listOf(backedUp("media:1", 'a'), backedUp("media:2", 'a'), backedUp("media:9", 'b')), "media:2", "media:9"))

        assertEquals(listOf("media:2", "media:4"), phoneLocks())
    }

    @Test
    fun `regression - a lock in a backup never goes to a file from a chosen folder`() = scope.runTest {
        live.files().upsert(listOf(backedUp("folder:x:1", 'a').copy(source = "folder:x")))

        assertEquals(0, mergeLocked(listOf(backedUp("media:1", 'a')), "media:1"))

        assertEquals(emptyList<String>(), phoneLocks())
    }

    @Test
    fun `regression - a lock in a backup goes to the missing or earlier imported photo when only that has the content`() = scope.runTest {
        val gone = backedUp("media:101", 'a').copy(status = BackupStatus.PHONE_GONE)
        live.files().upsert(
            listOf(
                gone, backedUp("folder:x:1", 'a').copy(source = "folder:x"),
                backedUp("media:102", 'b').copy(status = BackupStatus.BOTH_GONE),
                row("imported:media:103", 10, BackupStatus.EXCLUDED, sha('c')),
                // The app trashed the first one itself; the other one is missing.
                gone.copy(key = "media:104", sha256 = sha('d'), lastError = DELETED_IN_APP), gone.copy(key = "media:105", sha256 = sha('d')),
                gone.copy(key = "media:106", sha256 = sha('e'), lastError = DELETED_IN_APP),
                gone.copy(key = "media:109", status = BackupStatus.BOTH_GONE, sha256 = sha('e'), lastError = DELETED_IN_APP_ACKNOWLEDGED),
                // On the phone goes before missing.
                gone.copy(key = "media:107", sha256 = sha('f')), backedUp("media:108", 'f'),
            ),
        )
        val files = listOf('a', 'b', 'c', 'd', 'e', 'f').mapIndexed { i, sha -> backedUp("media:${i + 1}", sha) }

        assertEquals(5, mergeLocked(files, *files.map { it.key }.toTypedArray()))

        assertEquals(listOf("imported:media:103", "media:101", "media:102", "media:105", "media:108"), phoneLocks())
    }

    @Test
    fun `regression - of identical photos in a backup the row that is added gets the lock and hands it to the phone file`() = scope.runTest {
        assertEquals(1, mergeLocked(listOf(backedUp("media:1", 'a'), backedUp("media:2", 'a')), "media:2"))
        assertEquals(listOf("imported:media:1"), phoneLocks())

        onPhone("media:100", 10, sha('a'))
        onPhone("media:101", 10, sha('a'))
        service().reconcile(settings)

        assertNull(live.files().get("imported:media:1"))
        assertEquals(listOf("media:100"), phoneLocks())
    }

    @Test
    fun `regression - an imported row whose NAS file is the backup of another photo proves no backup`() = scope.runTest {
        // On the NAS path of both now: photo 9 of this phone, with the same size.
        old.files().upsert(listOf(row("media:1", 10, BackupStatus.DONE, sha('a'), "/photo/2026/03/a.jpg")))
        // In the backup itself: the path of the missing photo 2 went to photo 3.
        old.files().upsert(
            listOf(
                row("media:2", 20, BackupStatus.NAS_GONE, sha('b'), "/photo/2026/03/b.jpg"),
                row("media:3", 20, BackupStatus.DONE, sha('d'), "/photo/2026/03/b.jpg"),
            ),
        )
        nas.put("/photo/2026/03/a.jpg", ByteArray(10))
        nas.put("/photo/2026/03/b.jpg", ByteArray(20))
        val entry = publishOld()
        onPhone("media:9", 10, sha('9'))
        live.files().recordRestored(
            row("media:9", 10, BackupStatus.DONE, sha('9'), "/photo/2026/03/a.jpg").copy(modifiedAt = 7, capturedAt = 7),
        )
        onPhone("media:100", 10, sha('a'))
        onPhone("media:101", 20, sha('b'))
        onPhone("media:102", 20, sha('d'))

        service().restoreListed(settings, entry)
        NasVerifier(live.files(), { { nas.connect() } }).verify(settings)

        suspend fun status(key: String) = live.files().get(key)!!.status
        assertEquals(BackupStatus.DONE, status("media:9"))
        assertEquals(BackupStatus.NAS_GONE, status("media:100"))
        assertEquals(BackupStatus.NAS_GONE, status("media:101"))
        assertEquals(BackupStatus.DONE, status("media:102"))
    }

    @Test
    fun `without media access imported rows wait hidden and hold uploads of the same size`() = scope.runTest {
        oldPhone()
        val entry = publishOld()
        mediaAccess = false

        val (_, reconciled) = service().restoreListed(settings, entry)

        assertEquals(3, reconciled.waiting)
        assertEquals(IMPORT_UNSETTLED, live.files().get("imported:media:3")!!.lastError)
        val held = service().held(reconciled.compared)
        assertTrue(held(row("media:200", 30, BackupStatus.PENDING, null)))
        assertTrue(held(row("media:201", 40, BackupStatus.PENDING, null)))
        assertFalse(held(row("media:202", 99, BackupStatus.PENDING, null)))

        // Access granted later: the next run compares them.
        mediaAccess = true
        onPhone("media:200", 30, sha('d'))
        assertEquals(0, service().reconcile(settings).waiting)
        assertEquals(BackupStatus.DONE, live.files().get("media:200")!!.status)
        assertNull(live.files().get("imported:media:3"))
    }

    @Test
    fun `regression - a scan is not applied while the exclusions cannot follow it, and the next run compares it`() = scope.runTest {
        oldPhone()
        val entry = publishOld()
        val waiting = row("media:9", 77, BackupStatus.PENDING, null)
        live.files().upsert(listOf(waiting))
        onPhone("media:200", 30, sha('d'))
        exclusionsKept = false

        val (_, reconciled) = service().restoreListed(settings, entry)

        assertEquals(3, reconciled.waiting)
        assertNull(live.files().get("media:200"))
        assertEquals(waiting, live.files().get("media:9"))

        exclusionsKept = true
        assertEquals(0, service().reconcile(settings).waiting)
        assertEquals(BackupStatus.DONE, live.files().get("media:200")!!.status)
        assertNull(live.files().get("media:9"))
    }

    @Test
    fun `regression - nothing is compared while the exclusions cannot follow a moved file, and the next run does it`() = scope.runTest {
        oldPhone()
        val entry = publishOld()
        onPhone("media:200", 30, sha('d'))
        exclusionsFollow = false

        val (_, reconciled) = service().restoreListed(settings, entry)

        assertEquals(3, reconciled.waiting)
        assertEquals(BackupStatus.PENDING, live.files().get("media:200")!!.status)
        assertTrue(service().held(reconciled.compared)(live.files().get("media:200")!!))

        exclusionsFollow = true
        assertEquals(0, service().reconcile(settings).waiting)
        assertEquals(BackupStatus.DONE, live.files().get("media:200")!!.status)
    }

    @Test
    fun `an exclusion without content hash holds files with its name and size until the user chooses`() = scope.runTest {
        old.files().upsert(listOf(row("media:4", 40, BackupStatus.EXCLUDED, null, name = "IMG_4.jpg")))
        val entry = publishOld()
        onPhone("media:300", 40, sha('c'), name = "IMG_4.jpg")
        onPhone("media:301", 40, sha('d'), name = "IMG_5.jpg")

        val (_, reconciled) = service().restoreListed(settings, entry)

        assertEquals(listOf("media:300"), reconciled.unmatchedExclusions.map { it.phone.key })
        val held = service().held(reconciled.compared)
        assertTrue(held(live.files().get("media:300")!!))
        assertFalse(held(live.files().get("media:301")!!))

        // The choice comes from the database: after a restart, and for a matching file found by a later scan.
        live.files().upsert(listOf(row("media:302", 40, BackupStatus.PENDING, null, name = "IMG_4.jpg")))
        val pending = service().unmatchedFlow().first()
        assertEquals(listOf("media:300", "media:302"), pending.map { it.phone.key }.sorted())
        assertTrue(service().held(emptySet())(live.files().get("media:302")!!))

        service().reconciler.resolve(pending, exclude = true)

        assertEquals(BackupStatus.EXCLUDED, live.files().get("media:300")!!.status)
        assertEquals(BackupStatus.EXCLUDED, live.files().get("media:302")!!.status)
        assertTrue(live.imports().importedExclusions().isEmpty())
        assertTrue(service().unmatchedFlow().first().isEmpty())
        assertFalse(service().held(emptySet())(live.files().get("media:301")!!))
    }

    @Test
    fun `a damaged backup is rejected and changes nothing`() = scope.runTest {
        oldPhone()
        val entry = publishOld()
        val db = nas.files.keys.single { it.endsWith(".db") }
        nas.files[db] = nas.files.getValue(db).copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

        val error = try {
            service().restoreListed(settings, entry)
            null
        } catch (e: InvalidSnapshotException) {
            e
        }

        assertTrue(error != null)
        assertTrue(live.imports().allFiles().isEmpty())
        assertFalse(service().isDecided(settings))
    }

    @Test
    fun `regression - a backup with an invalid protected path is rejected and changes nothing`() = scope.runTest {
        oldPhone()
        old.openHelper.writableDatabase.execSQL("INSERT INTO nas_originals (host, root, path) VALUES ('host', '/photo', '/photo/../x.jpg')")
        val entry = publishOld()
        // Protected paths are only stored durably, which needs a write-ahead log: not the in-memory database of this test.
        val durable = Room.databaseBuilder(context, BackupDatabase::class.java, "durable-${System.nanoTime()}.db")
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).allowMainThreadQueries().build()
        try {
            val error = try {
                service(durable).restoreListed(settings, entry)
                null
            } catch (e: InvalidSnapshotException) {
                e
            }

            assertEquals("Unexpected value in the database backup", error?.message)
            assertTrue(durable.nasOriginals().all().isEmpty())
            assertTrue(durable.imports().allFiles().isEmpty())
            assertFalse(service(durable).isDecided(settings))
        } finally {
            durable.close()
        }
    }

    @Test
    fun `a backup from an older database version is migrated on import`() = scope.runTest {
        val name = "v2-${System.nanoTime()}.db"
        helper.createDatabase(name, 2).use {
            it.execSQL(
                "INSERT INTO backup_files (`key`, source, uri, name, relative_path, size, modified_at, captured_at, status, sha256, remote_path, attempts) " +
                    "VALUES ('media:1', 'media', 'content://1', 'a.jpg', 'DCIM/a.jpg', 10, 1, 1234, 'DONE', '${sha('a')}', '/photo/a.jpg', 0)",
            )
            it.execSQL("INSERT INTO content_index (sha256, remote_path, size) VALUES ('${sha('a')}', '/photo/a.jpg', 10)")
        }
        val copy = tmp.newFile("photomanager-20260101T000000Z-00000001.db")
        context.getDatabasePath(name).copyTo(copy, overwrite = true)

        assertEquals(SnapshotInfo(2, 1, 1, 0), SnapshotValidator.validate(copy))
        val importer = DbImporter(live)
        val rows = BackupDatabase.openCopy(context, copy).let { db -> try { importer.read(db) } finally { db.close() } }
        assertEquals(1234L, rows.index.single().capturedAt)
        val result = importer.merge(rows, "/photo", mapOf("/photo/a.jpg" to true))
        assertEquals(1, result.onNas)
        assertEquals(BackupStatus.PHONE_GONE, live.files().get("imported:media:1")!!.status)
    }

    @Test
    fun `connecting offers found backups once and declining keeps them`() = scope.runTest {
        assertEquals(RestoreGate.Decided, service().gate(settings))
        assertTrue(service().isDecided(settings))

        val other = settings.copy(photoBaseDir = "/photo2")
        oldRepo.addRestoreDecided(NasIdentity.of(other))
        assertEquals(DbBackupResult.Published, service(old, oldRepo).backupSaved(other, oldRepo))
        val elsewhere = settings.copy(photoBaseDir = "/photo2/", hostKeyFingerprint = "SHA256:y")
        val found = service().gate(elsewhere)
        assertTrue(found is RestoreGate.Found)
        assertFalse(service().isDecided(elsewhere))
        val before = nas.files.toMap()

        service().decide(elsewhere)

        assertEquals(RestoreGate.Decided, service().gate(elsewhere))
        assertEquals(before, nas.files.toMap())

        nas.failConnects = 1
        val failed = service().gate(settings.copy(hostKeyFingerprint = "SHA256:z"))
        assertTrue(failed is RestoreGate.Failed && !failed.needsUser)
        assertFalse(service().isDecided(settings.copy(hostKeyFingerprint = "SHA256:z")))
    }

    @Test
    fun `daily backups keep every version and wait for the restore choice`() = scope.runTest {
        val service = service()
        assertEquals(DbBackupResult.NotDecided, service.backupSaved(settings))
        assertNull(service.backupIfDueLocked(settings))
        service.decide(settings)

        assertEquals(DbBackupResult.Published, service.backupIfDueLocked(settings))
        now += DbBackupService.INTERVAL_MS - 1
        assertNull(service.backupIfDueLocked(settings))
        assertNull(service.backupIfDueLocked(settings.copy(dbBackupEnabled = false)))
        now += 1
        assertEquals(DbBackupResult.Published, service.backupIfDueLocked(settings))
        assertEquals(DbBackupResult.Published, service.backupSaved(settings))

        val dir = "/photo/$DB_BACKUP_DIR"
        // Database, settings and manifest per backup: the settings backup is on by default.
        assertEquals(9, nas.files.keys.count { it.startsWith("$dir/") })
        assertEquals(3, service.list(settings).size)
        assertEquals(now, repo.dbBackupStatus.first().lastSuccessAt)
        assertTrue(tmp.root.resolve("create").list()!!.isEmpty())
    }

    @Test
    fun `settings go with the database backup, or alone once a day when it is off, never as a database backup`() = scope.runTest {
        val service = service()
        service.decide(settings)
        assertEquals(DbBackupResult.Published, service.backupSaved(settings))
        assertEquals(listOf(ConfigBackupEntry.Kind.PAIRED), service.listConfigs(settings).map { it.kind })
        assertEquals(now, repo.configBackupStatus.first().lastSuccessAt)
        val dbStatus = repo.dbBackupStatus.first()

        val configOnly = settings.copy(dbBackupEnabled = false)
        now += 1_000
        assertNull(service.backupIfDueLocked(configOnly))
        now += DbBackupService.INTERVAL_MS
        assertEquals(DbBackupResult.ConfigPublished, service.backupIfDueLocked(configOnly))
        assertNull(service.backupIfDueLocked(configOnly))
        now += 1_000
        assertEquals(DbBackupResult.ConfigPublished, service.backupSaved(configOnly))
        assertEquals(now, repo.configBackupStatus.first().lastSuccessAt)
        assertEquals(dbStatus, repo.dbBackupStatus.first())
        assertEquals(1, service.list(settings).size)

        nas.failConnects = 1
        assertTrue(service.backupSaved(configOnly) is DbBackupResult.ConfigFailed)
        assertEquals("NAS unreachable", repo.configBackupStatus.first().lastError)
        assertEquals(dbStatus, repo.dbBackupStatus.first())

        // Both off: nothing daily. Settings backup off: the database alone, like versions made before settings were saved.
        assertNull(service.backupIfDueLocked(settings.copy(dbBackupEnabled = false, configBackupEnabled = false)))
        val files = nas.files.keys.toSet()
        connectError = IOException("must not connect")
        assertEquals(DbBackupResult.Disabled, service.backupSaved(settings.copy(dbBackupEnabled = false, configBackupEnabled = false)))
        assertEquals(files, nas.files.keys.toSet())
        assertEquals(dbStatus, repo.dbBackupStatus.first())
        connectError = null
        now += 1_000
        assertEquals(DbBackupResult.Published, service.backupSaved(settings.copy(configBackupEnabled = false)))
        val versions = service.list(settings).sortedBy { it.createdAt }
        assertEquals(listOf(true, false), versions.map { it.manifest?.config != null })
        assertEquals(
            listOf(ConfigBackupEntry.Kind.STANDALONE, ConfigBackupEntry.Kind.STANDALONE, ConfigBackupEntry.Kind.PAIRED),
            service.listConfigs(settings).map { it.kind },
        )
    }

    @Test
    fun `restoring settings never connects or counts as a restore choice and keeps them on a conflict or a wrong file`() = scope.runTest {
        repo.save(settings)
        val generation = repo.versioned.first().generation
        val saved = ConfigRestore.snapshotOf(settings.copy(username = "other", wifiOnly = false), AppLanguage.NL, true)
        connectError = IOException("must not connect")

        val result = service().importConfig(saved, setOf(ConfigGroup.CONNECTION, ConfigGroup.BACKUP), generation)

        assertTrue(result.accountCleared)
        val current = repo.current()
        assertEquals("other", current.username)
        assertEquals("", current.password)
        assertNull(current.hostKeyFingerprint)
        assertFalse(current.wifiOnly)
        assertFalse(service().isDecided(current))
        assertEquals(DbBackupStatus(), repo.dbBackupStatus.first())

        val stale = runCatching { service().importConfig(saved.copy(username = "third"), setOf(ConfigGroup.CONNECTION), generation) }
        assertTrue(stale.exceptionOrNull() is SettingsConflictException)
        assertEquals(current, repo.current())

        val busy = service()
        busy.runLock.lock()
        var waited = false
        val blocked = runCatching { busy.importConfig(saved, setOf(ConfigGroup.BACKUP), repo.versioned.first().generation) { waited = true } }
        assertTrue(blocked.exceptionOrNull() is ConfigImportBusyException)
        assertTrue(waited)
        assertEquals(current, repo.current())

        connectError = null
        val base = SnapshotNames.base(Instant.parse("2026-01-01T00:00:00Z"), "0000000b")
        nas.put("/photo/$DB_BACKUP_DIR/${SnapshotNames.configOnly(base)}", "{\"type\":".toByteArray())
        val entry = service().listConfigs(settings).single { it.base == base }
        assertTrue(runCatching { service().readConfig(settings, entry) }.exceptionOrNull() is InvalidConfigSnapshotException)
        assertEquals(current, repo.current())
    }

    @Test
    fun `regression - restoring settings leaves the lock free when its wait ends right after it got the lock`() = scope.runTest {
        repo.save(settings)
        val lock = Mutex(locked = true)
        val late = object : Mutex by lock {
            override suspend fun lock(owner: Any?) {
                lock.lock(owner)
                testScheduler.advanceTimeBy(DbBackupService.IMPORT_WAIT_MS + 1)
            }
        }
        val saved = ConfigRestore.snapshotOf(settings.copy(wifiOnly = false), AppLanguage.NL, true)

        // The backup ends while the import waits for it.
        val result = runCatching {
            service(runLock = late).importConfig(saved, setOf(ConfigGroup.BACKUP), repo.versioned.first().generation) {
                backgroundScope.launch {
                    delay(1_000)
                    lock.unlock()
                }
            }
        }

        assertFalse(lock.isLocked)
        assertTrue("$result", result.isSuccess)
        assertFalse(repo.current().wifiOnly)
    }

    @Test
    fun `restored folders give back only grants no settings use, also after a stop or a conflict`() = scope.runTest {
        val a = BackupFolder("content://tree/a", "A")
        val b = BackupFolder("content://tree/b", "B")
        repo.save(settings.copy(folders = listOf(a, b)))
        // A folder picked in an open form, then a conflict: its grant was recorded before it was taken.
        repo.markGrant("content://tree/new")
        val stale = runCatching { service().importConfig(ConfigRestore.snapshotOf(settings, AppLanguage.NL, true), setOf(ConfigGroup.FOLDERS), 0) }
        assertTrue(stale.exceptionOrNull() is SettingsConflictException)
        assertEquals(listOf(a, b), repo.current().folders)
        assertEquals(emptyList<String>(), released)

        // Restoring other folder names replaces both; the grants are given back once nothing uses them.
        val saved = ConfigRestore.snapshotOf(settings.copy(folders = listOf(BackupFolder("", "C"))), AppLanguage.NL, true)
        service().importConfig(saved, setOf(ConfigGroup.FOLDERS), repo.versioned.first().generation)
        assertEquals(emptyList<BackupFolder>(), repo.current().folders)
        assertEquals(listOf("C"), repo.current().pendingFolders)
        assertEquals(setOf(a.treeUri, b.treeUri, "content://tree/new"), released.toSet())
        assertEquals(emptySet<String>(), repo.pendingGrantReleases())

        // Still reserved by an open form, or failed to give back: kept for a later pass (e.g. the next start).
        released.clear()
        val form = Any()
        grants.take(form, "content://tree/shown") { }
        repo.markGrant("content://tree/stuck")
        stuckGrant = "content://tree/stuck"
        service().releaseUnusedGrants()
        assertEquals(emptyList<String>(), released)
        assertEquals(setOf("content://tree/shown", "content://tree/stuck"), repo.pendingGrantReleases())
        stuckGrant = null
        grants.unreserve(form)
        service().releaseUnusedGrants()
        assertEquals(setOf("content://tree/shown", "content://tree/stuck"), released.toSet())
        assertEquals(emptySet<String>(), repo.pendingGrantReleases())
    }

    @Test
    fun `a folder picked while a cleanup waits for a backup keeps its access, also when it was already held`() = scope.runTest {
        val picked = "content://tree/picked"
        val service = service()
        // Left from a stop before saving, while this app still holds the access; the user picks the same folder again.
        repo.markGrant(picked)
        service.runLock.lock()
        val cleanup = backgroundScope.launch { service.releaseUnusedGrants() }
        val form = Any()
        var taken = false
        grants.take(form, picked) { taken = true }
        service.runLock.unlock()
        cleanup.join()
        assertTrue(taken)
        assertEquals(emptyList<String>(), released)
        assertEquals(setOf(picked), repo.pendingGrantReleases())

        grants.saving(listOf(picked)) { repo.save(settings.copy(folders = listOf(BackupFolder(picked, "P")))) }
        grants.unreserve(form)
        service.releaseUnusedGrants()
        assertEquals(emptyList<String>(), released)
        assertEquals(emptySet<String>(), repo.pendingGrantReleases())

        // A pick that waits for a running cleanup is recorded and taken after it: the access stays.
        repo.markGrant("content://tree/old")
        val order = mutableListOf<String>()
        var pick: Job? = null
        onRelease = { uri -> order += "release $uri"; pick = backgroundScope.launch { grants.take(form, uri) { order += "take $uri" } } }
        service.releaseUnusedGrants()
        pick!!.join()
        assertEquals(listOf("release content://tree/old", "take content://tree/old"), order)
        assertEquals(setOf("content://tree/old"), repo.pendingGrantReleases())

        // Saving needs the access: gone (e.g. after the app was stopped), nothing is saved.
        lostGrants += picked
        val generation = repo.versioned.first().generation
        val missing = runCatching { grants.saving(listOf(picked)) { repo.save(settings, generation) } }
        assertEquals(listOf(picked), (missing.exceptionOrNull() as FolderAccessMissingException).treeUris)
        assertEquals(generation, repo.versioned.first().generation)
    }

    @Test
    fun `a failed database backup is recorded and leaves no files`() = scope.runTest {
        service().decide(settings)
        nas.failConnects = 1

        val result = service().backupSaved(settings)

        assertTrue(result is DbBackupResult.Failed)
        assertEquals("NAS unreachable", repo.dbBackupStatus.first().lastError)
        assertTrue(nas.files.isEmpty())
        assertTrue(tmp.root.resolve("create").list()!!.isEmpty())
    }

    @Test
    fun `the NAS folder lists only complete backups and never overwrites one`() = scope.runTest {
        service().decide(settings)
        service().backupSaved(settings)
        val store = SnapshotStore("/photo")
        val good = service().list(settings).single()
        val dir = "/photo/$DB_BACKUP_DIR"
        // An orphan database (no manifest yet), a manifest without database, a newer and a damaged manifest.
        nas.put("$dir/photomanager-20260102T000000Z-0000000a.db", ByteArray(4096))
        nas.put("$dir/photomanager-20260103T000000Z-0000000b.json", good.manifest!!.copy(createdAt = Instant.parse("2026-01-03T00:00:00Z")).toJson().toByteArray())
        nas.put("$dir/photomanager-20260104T000000Z-0000000c.json", good.manifest.copy(createdAt = Instant.parse("2026-01-04T00:00:00Z"), schemaVersion = SnapshotSchema.VERSION + 1).toJson().toByteArray())
        nas.put("$dir/photomanager-20260104T000000Z-0000000c.db", ByteArray(good.manifest.size.toInt()))
        nas.put("$dir/photomanager-20260105T000000Z-0000000d.json", "{".toByteArray())

        val listed = nas.connect().use { store.list(it) }.associate { it.base to it.compatibility }

        assertEquals(
            mapOf(
                good.base to SnapshotEntry.Compatibility.COMPATIBLE,
                "photomanager-20260103T000000Z-0000000b" to SnapshotEntry.Compatibility.UNUSABLE,
                "photomanager-20260104T000000Z-0000000c" to SnapshotEntry.Compatibility.NEWER,
                "photomanager-20260105T000000Z-0000000d" to SnapshotEntry.Compatibility.UNUSABLE,
            ),
            listed,
        )

        // A name already taken on the NAS is never replaced.
        val local = SnapshotCreator(old, tmp.newFolder(), clock = { Instant.parse("2026-01-02T00:00:00Z") }, random = { "0000000a" }).create(ORIGIN)
        assertThrows(IOException::class.java) { nas.connect().use { store.publish(it, local) } }
        assertEquals(4096, nas.files.getValue("$dir/photomanager-20260102T000000Z-0000000a.db").size)
        assertFalse(nas.files.containsKey("$dir/photomanager-20260102T000000Z-0000000a.json"))
    }

    @Test
    fun `a file from an SD card that is not inserted is never reported missing`() = scope.runTest {
        old.files().upsert(
            listOf(
                row("media:1", 10, BackupStatus.DONE, sha('a'), "/photo/2026/03/a.jpg", volume = "1234-abcd"),
                row("media:2", 20, BackupStatus.DONE, sha('b'), "/photo/2026/03/b.jpg"),
            ),
        )
        nas.put("/photo/2026/03/a.jpg", ByteArray(10))
        nas.put("/photo/2026/03/b.jpg", ByteArray(20))
        val entry = publishOld()

        val (_, reconciled) = service().restoreListed(settings, entry)

        // The phone file is not on the phone's own storage: missing. The SD card file waits, hidden.
        assertNull(live.files().get("imported:media:2")!!.lastError)
        assertEquals(1, reconciled.waiting)
        live.files().get("imported:media:1")!!.let {
            assertEquals(ImportedStorage.REMOVABLE, it.uri)
            assertEquals(IMPORT_UNSETTLED, it.lastError)
        }
        // A volume this phone knows that is not mounted also keeps files of unknown storage waiting.
        live.files().upsert(listOf(row("media:9", 1, BackupStatus.DONE, sha('9'), "/photo/x.jpg", volume = "5678-ef01")))
        mounted = setOf("external_primary", "9999-0000")
        assertEquals(1, service().reconcile(settings).waiting)

        // The card is inserted: compared, and found missing.
        mounted = setOf("external_primary", "5678-ef01")
        assertEquals(0, service().reconcile(settings).waiting)
        assertNull(live.files().get("imported:media:1")!!.lastError)
    }

    @Test
    fun `the user can compare without the SD card`() = scope.runTest {
        old.files().upsert(listOf(row("media:1", 10, BackupStatus.DONE, sha('a'), "/photo/2026/03/a.jpg", volume = "1234-abcd")))
        nas.put("/photo/2026/03/a.jpg", ByteArray(10))
        val entry = publishOld()
        service().restoreListed(settings, entry)
        assertEquals(1, service().unsettledCount().first())

        assertEquals(0, service().compareAnyStorage(settings).waiting)

        assertEquals(BackupStatus.PHONE_GONE, live.files().get("imported:media:1")!!.status)
        assertNull(live.files().get("imported:media:1")!!.lastError)
    }

    @Test
    fun `a new phone that restored a photo is still asked, only its own backup on the NAS proves the folder is its own`() = scope.runTest {
        repo.save(settings)
        old.files().upsert(listOf(row("media:4", 40, BackupStatus.EXCLUDED, null, name = "IMG_4.jpg")))
        publishOld()
        val vm = started(vm())
        vm.until { true }
        vm.checkOffer()
        vm.until { it.choice != null }
        vm.closeOffer()
        vm.until { it.choice == null }

        // A photo restored from the NAS is recorded as backed up, like PhoneRestorer does: no proof of an upload.
        live.files().recordRestored(row("media:9", 10, BackupStatus.DONE, sha('9'), "/photo/2026/03/i.jpg"))

        assertTrue(service().gate(settings) is RestoreGate.Found)
        assertFalse(service().isDecided(settings))
        assertEquals(DbBackupResult.NotDecided, service().backupSaved(settings))
        assertTrue(decided.isEmpty())

        // After a choice this installation publishes its own backup; with the host key confirmed again it is not asked.
        service().decide(settings)
        now += 1000
        assertEquals(DbBackupResult.Published, service().backupSaved(settings))
        val repinned = settings.copy(hostKeyFingerprint = "SHA256:new")
        assertFalse(service().isDecided(repinned))
        assertEquals(RestoreGate.Decided, service().gate(repinned))
        assertTrue(NasIdentity.of(repinned) in repo.restoreDecided.first())
    }

    @Test
    fun `backups show which installation made them`() = scope.runTest {
        publishOld()
        service().decide(settings)
        now += 1000
        service().backupSaved(settings)

        val origins = service().list(settings).map { it.manifest!!.origin }

        assertEquals(listOf(repo.installId(), oldRepo.installId()), origins)
        assertTrue(repo.installId() != oldRepo.installId())
        assertEquals(repo.installId(), repo.installId())
    }

    @Test
    fun `a wrong password or host key while looking for backups asks the user and is no choice`() = scope.runTest {
        connectError = AuthenticationFailedException("wrong")
        val auth = service().gate(settings)
        assertEquals(BackupOutcome.NeedsUser.WrongPassword, (auth as RestoreGate.Failed).outcome)
        connectError = UnknownHostKeyException("SHA256:k")
        assertEquals(BackupOutcome.NeedsUser.UnknownHostKey("SHA256:k"), (service().gate(settings) as RestoreGate.Failed).outcome)
        assertFalse(service().isDecided(settings))
    }

    private fun vm() = DbBackupViewModel(service(), repo, onDecided = { decided += it })

    private val decided = mutableListOf<NasSettings>()

    /** Waits until the state of [this] shows [done]; its work runs partly on database threads. */
    private suspend fun DbBackupViewModel.until(done: (DbBackupUiState) -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(10_000) {
            while (!state.value.let { it.configured && !it.busy && done(it) }) delay(10)
        }
    }

    private fun TestScope.started(vm: DbBackupViewModel) = vm.also { backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { it.state.collect {} } }

    @Test
    fun `closing a failed search chooses nothing and the offer comes back`() = scope.runTest {
        repo.save(settings)
        oldPhone()
        publishOld()
        nas.failConnects = 1
        val vm = started(vm())

        vm.until { true }
        vm.checkOffer()
        vm.until { it.offerFailed != null }
        assertTrue(vm.state.value.undecided)

        vm.closeOffer()
        vm.until { it.offerFailed == null }
        assertTrue(vm.state.value.undecided)
        assertFalse(service().isDecided(settings))
        assertTrue(decided.isEmpty())

        // A wrong password: no dialog with choices, a message pointing to the settings.
        connectError = AuthenticationFailedException("wrong")
        vm.checkOffer()
        vm.until { it.message != null }
        assertNull(vm.state.value.offerFailed)
        assertEquals(DbBackupMessage.OfferNeedsUser, vm.state.value.message)
        assertFalse(service().isDecided(settings))

        // After a restart the offer is shown again; only declining it is a choice.
        connectError = null
        val restarted = started(vm())
        restarted.until { true }
        restarted.checkOffer()
        restarted.until { it.choice != null }
        assertTrue(restarted.state.value.choice!!.offer)
        restarted.decline()
        restarted.until { it.choice == null }
        assertTrue(service().isDecided(settings))
        assertEquals(listOf(settings), decided)
        assertNull(restarted.state.value.choice)
    }

    @Test
    fun `a failed restore keeps the offer so the user can retry or decline`() = scope.runTest {
        repo.save(settings)
        oldPhone()
        publishOld()
        val vm = started(vm())
        vm.until { true }
        vm.checkOffer()
        vm.until { it.choice != null }
        val choice = vm.state.value.choice!!
        val db = nas.files.keys.single { it.endsWith(".db") }
        val good = nas.files.getValue(db)
        nas.files[db] = good.copyOf().also { it[0] = (it[0] + 1).toByte() }

        vm.restore(choice.snapshots.single())
        vm.until { it.message != null }

        assertTrue(vm.state.value.message is DbBackupMessage.RestoreFailed)
        assertEquals(choice, vm.state.value.choice)
        assertFalse(service().isDecided(settings))
        assertTrue(decided.isEmpty())

        vm.dismissMessage()
        vm.until { it.message == null }
        nas.files[db] = good
        vm.restore(choice.snapshots.single())
        vm.until { it.message != null }
        assertTrue(vm.state.value.message is DbBackupMessage.Restored)
        assertNull(vm.state.value.choice)
        assertTrue(service().isDecided(settings))
        assertEquals(listOf(settings), decided)
    }

    /** As [until], also while an action is busy. */
    private suspend fun DbBackupViewModel.untilBusy(done: (DbBackupUiState) -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(10_000) { while (!state.value.let { it.busy && done(it) }) delay(10) }
    }

    private suspend fun assertNothingRestored(target: NasSettings) {
        assertTrue(live.imports().allFiles().isEmpty())
        assertFalse(service().isDecided(target))
        assertFalse(service().isDecided(settings))
        assertTrue(decided.isEmpty())
    }

    @Test
    fun `a restore shows that it waits for a backup, and cancelling the wait changes nothing`() = scope.runTest {
        repo.save(settings)
        oldPhone()
        publishOld()
        val service = service()
        val vm = started(DbBackupViewModel(service, repo, onDecided = { decided += it }))
        vm.until { true }
        vm.checkOffer()
        vm.until { it.choice != null }
        val choice = vm.state.value.choice!!

        service.runLock.lock()
        vm.restore(choice.snapshots.single())
        vm.untilBusy { it.waiting }
        vm.cancelRestoreWait()
        vm.until { !it.waiting }

        assertEquals(choice, vm.state.value.choice)
        assertNull(vm.state.value.message)
        assertNothingRestored(settings)

        // The cancelled wait left the lock usable: the next restore waits and then runs by itself.
        vm.restore(choice.snapshots.single())
        vm.untilBusy { it.waiting }
        service.runLock.unlock()
        vm.until { it.message != null }
        assertTrue(vm.state.value.message is DbBackupMessage.Restored)
        assertFalse(vm.state.value.waiting)
        assertFalse(service.runLock.isLocked)
        assertEquals(listOf(settings), decided)
    }

    @Test
    fun `regression - a restore that runs finishes completely, also when it is cancelled`() = scope.runTest {
        repo.save(settings)
        oldPhone()
        val entry = publishOld()
        onPhone("media:100", 10, sha('a'))
        onPhone("media:101", 40, sha('c'))
        val service = service()
        lateinit var restore: Job
        onHash = { restore.cancel() }
        withContext(Dispatchers.Default) {
            restore = launch(start = CoroutineStart.LAZY) { service.restore(settings.deleteScope(), entry) }
            restore.join()
        }

        assertEquals(BackupStatus.DONE, live.files().get("media:100")!!.status)
        assertEquals(BackupStatus.EXCLUDED, live.files().get("media:101")!!.status)
        assertTrue(service.isDecided(settings))
        assertFalse(service.runLock.isLocked)
    }

    @Test
    fun `regression - when the NAS folder changes while a restore waits, nothing is restored or decided and the new folder is offered`() = scope.runTest {
        val other = settings.copy(photoBaseDir = "/other")
        repo.save(settings)
        oldPhone()
        publishOld()
        oldRepo.addRestoreDecided(NasIdentity.of(other))
        assertEquals(DbBackupResult.Published, service(old, oldRepo).backupSaved(other, oldRepo))
        val service = service()
        val vm = started(DbBackupViewModel(service, repo, onDecided = { decided += it }))
        vm.until { true }
        vm.checkOffer()
        vm.until { it.choice != null }

        service.runLock.lock()
        vm.restore(vm.state.value.choice!!.snapshots.single())
        vm.untilBusy { it.waiting }
        repo.save(other)
        service.runLock.unlock()
        vm.until { it.choice?.scope == other.deleteScope() }

        assertEquals(DbBackupMessage.RestoreTargetChanged, vm.state.value.message)
        assertFalse(vm.state.value.waiting)
        assertFalse(service.runLock.isLocked)
        assertNothingRestored(other)
    }

    @Test
    fun `regression - looking for backups while a restore waits runs once after the cancelled wait`() = scope.runTest {
        val other = settings.copy(photoBaseDir = "/other")
        repo.save(settings)
        oldPhone()
        publishOld()
        oldRepo.addRestoreDecided(NasIdentity.of(other))
        assertEquals(DbBackupResult.Published, service(old, oldRepo).backupSaved(other, oldRepo))
        val service = service()
        val vm = started(DbBackupViewModel(service, repo, onDecided = { decided += it }))
        vm.until { true }
        vm.checkOffer()
        vm.until { it.choice != null }

        service.runLock.lock()
        vm.restore(vm.state.value.choice!!.snapshots.single())
        vm.untilBusy { it.waiting }
        repo.save(other)
        val connects = nas.connects
        repeat(3) { vm.checkOffer() }
        vm.cancelRestoreWait()
        vm.until { it.choice?.scope == other.deleteScope() }

        assertTrue(vm.state.value.choice!!.offer)
        assertTrue(vm.state.value.undecided)
        assertEquals(connects + 1, nas.connects)
        assertNothingRestored(other)
        service.runLock.unlock()
    }

    @Test
    fun `regression - a manual backup that waited uses the settings of that moment, also for its message`() = scope.runTest {
        val other = settings.copy(photoBaseDir = "/other", configBackupEnabled = false)
        repo.save(settings)
        val service = service()
        service.decide(settings)
        service.decide(other)
        val vm = started(DbBackupViewModel(service, repo))
        vm.until { true }

        service.runLock.lock()
        vm.backupNow()
        vm.untilBusy { true }
        repo.save(other)
        service.runLock.unlock()
        vm.until { it.message != null }

        assertEquals(DbBackupMessage.BackedUp, vm.state.value.message)
        assertTrue(nas.files.isNotEmpty())
        assertTrue("${nas.files.keys}", nas.files.keys.all { it.startsWith("/other/") })
    }

    @Test
    fun `regression - a manual backup whose settings became incomplete while it waited saves nothing and says so`() = scope.runTest {
        repo.save(settings)
        val service = service()
        service.decide(settings)
        val vm = started(DbBackupViewModel(service, repo))
        vm.until { true }

        service.runLock.lock()
        vm.backupNow()
        vm.untilBusy { true }
        repo.save(settings.copy(password = ""))
        service.runLock.unlock()
        withContext(Dispatchers.Default) {
            withTimeout(10_000) { while (vm.state.value.let { it.busy || it.message == null }) delay(10) }
        }

        assertEquals(DbBackupMessage.NotConfigured, vm.state.value.message)
        assertTrue(nas.files.isEmpty())
        assertEquals(DbBackupStatus(), repo.dbBackupStatus.first())
        assertFalse(service.runLock.isLocked)
    }

    @Test
    fun `regression - declining an offer of another NAS folder decides nothing`() = scope.runTest {
        val other = settings.copy(photoBaseDir = "/other")
        repo.save(settings)
        oldPhone()
        publishOld()
        oldRepo.addRestoreDecided(NasIdentity.of(other))
        assertEquals(DbBackupResult.Published, service(old, oldRepo).backupSaved(other, oldRepo))
        val vm = started(vm())
        vm.until { true }
        vm.checkOffer()
        vm.until { it.choice != null }

        repo.save(other)
        vm.decline()
        vm.until { it.choice?.scope == other.deleteScope() }

        assertEquals(DbBackupMessage.RestoreTargetChanged, vm.state.value.message)
        assertNothingRestored(other)
    }

    @Test
    fun `regression - a NAS folder changed during an upload stops it, and the new folder uploads nothing before the choice`() = scope.runTest {
        val other = settings.copy(photoBaseDir = "/other")
        repo.save(settings)
        publishOld()
        oldRepo.addRestoreDecided(NasIdentity.of(other))
        assertEquals(DbBackupResult.Published, service(old, oldRepo).backupSaved(other, oldRepo))
        val service = service()
        service.decide(settings)
        val data = ByteArray(400_000) { it.toByte() }
        onPhone("media:1", data.size.toLong(), null)
        val coordinator = BackupCoordinator(
            dao = live.files(), index = RoomUploadIndex(live.contentIndex()), scanMedia = { phone.toList() }, scanFolder = { emptyList() },
            openFile = { TestFile(it.name, data, Instant.ofEpochMilli(it.capturedAt), it.relativePath, it.key) }, connector = { nas::connect },
        )
        val before = nas.files.keys.toSet()
        val gates = CopyOnWriteArrayList<Pair<String, RestoreGate>>()

        withContext(Dispatchers.Default) {
            runForCurrentTarget(service.runLock, repo.settings) { used ->
                val gate = service.gate(used)
                gates += used.photoBaseDir to gate
                if (gate != RestoreGate.Decided) return@runForCurrentTarget gate
                val job = currentCoroutineContext().job
                var saved = false
                coordinator.run(used) { _, _, _, sent, _ ->
                    if (sent > 0 && !saved) {
                        saved = true
                        runBlocking { repo.save(other) }
                        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (job.isActive && System.nanoTime() < end) Thread.sleep(5)
                    }
                }
            }
        }

        assertEquals(listOf("/photo", "/other"), gates.map { it.first })
        assertTrue(gates.last().second is RestoreGate.Found)
        val added = nas.files.keys - before
        assertTrue("$added", added.single().let { it.startsWith("/photo/") && it.endsWith(".part") })
        assertEquals(BackupStatus.PENDING, live.files().get("media:1")!!.status)
        assertFalse(service.runLock.isLocked)
    }

    @Test
    fun `files that may be excluded are asked about again after a restart`() = scope.runTest {
        repo.save(settings)
        old.files().upsert(listOf(row("media:4", 40, BackupStatus.EXCLUDED, null, name = "IMG_4.jpg")))
        val entry = publishOld()
        onPhone("media:300", 40, sha('c'), name = "IMG_4.jpg")
        service().restoreListed(settings, entry)

        val vm = started(vm())
        vm.until { it.unmatched.isNotEmpty() }
        assertEquals(listOf("media:300"), vm.state.value.unmatched.map { it.phone.key })

        vm.resolveUnmatched(vm.state.value.unmatched, exclude = false)
        vm.until { it.unmatched.isEmpty() }
        assertEquals(BackupStatus.PENDING, live.files().get("media:300")!!.status)
        assertFalse(service().held(emptySet())(live.files().get("media:300")!!))
    }

    /** Looks at the thread of blocking work; a scan off the main thread waits for [release], so the test can look meanwhile. */
    private class ThreadProbe {
        val onMain = CopyOnWriteArrayList<String>()
        val offMain = CopyOnWriteArrayList<String>()
        val release = CountDownLatch(1)

        fun ran(work: String) {
            val main = Looper.myLooper() == Looper.getMainLooper()
            (if (main) onMain else offMain) += work
            if (!main && work == "scan") release.await(10, TimeUnit.SECONDS)
        }
    }

    /** Runs the main looper, which is this test's thread, until [done]. */
    private fun pumpMain(done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            assertTrue("Timed out", System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    private fun pumpChoice(vm: DbBackupViewModel) {
        vm.chooseBackup()
        pumpMain { vm.state.value.choice != null && !vm.state.value.busy }
    }

    /** A view model on the real main looper with a database that, as in the app, refuses to work on the main thread. */
    private fun onMainLooper(probe: ThreadProbe, test: (DbBackupViewModel, BackupDatabase) -> Unit) {
        Dispatchers.resetMain()
        val db = Room.databaseBuilder(context, BackupDatabase::class.java, "strict-${System.nanoTime()}.db")
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).build()
        val vm = DbBackupViewModel(service(db, probe = probe), repo, onDecided = { decided += it })
        val collecting = CoroutineScope(Dispatchers.Main).launch { vm.state.collect {} }
        try {
            pumpMain { vm.state.value.configured }
            test(vm, db)
        } finally {
            probe.release.countDown()
            collecting.cancel()
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun `regression - a restore scans and hashes off the main thread, shows busy and starts once`() {
        val entry = runBlocking {
            repo.save(settings)
            oldPhone()
            publishOld()
        }
        onPhone("media:100", 10, sha('a'))
        onPhone("media:101", 40, sha('c'))
        val probe = ThreadProbe()
        onMainLooper(probe) { vm, db ->
            pumpChoice(vm)
            vm.restore(entry)
            pumpMain { probe.offMain.isNotEmpty() || probe.onMain.isNotEmpty() }
            assertEquals(emptyList<String>(), probe.onMain)
            // The main thread is free while the scan runs: the screen shows it, and a second restore does not start.
            pumpMain { vm.state.value.busy }
            vm.restore(entry)
            probe.release.countDown()
            pumpMain { vm.state.value.message != null && !vm.state.value.busy }

            assertTrue(vm.state.value.message is DbBackupMessage.Restored)
            assertEquals(emptyList<String>(), probe.onMain)
            assertEquals(listOf("scan", "hash media:100", "hash media:101"), probe.offMain)
            assertEquals(1, decided.size)
            runBlocking {
                assertEquals(BackupStatus.DONE, db.files().get("media:100")!!.status)
                assertEquals(BackupStatus.EXCLUDED, db.files().get("media:101")!!.status)
            }
        }
    }

    @Test
    fun `regression - comparing any storage scans and hashes off the main thread`() {
        onPhone("media:100", 10, sha('a'))
        runBlocking { repo.save(settings) }
        val probe = ThreadProbe().apply { release.countDown() }
        onMainLooper(probe) { vm, db ->
            val imported = row("imported:media:1", 10, BackupStatus.PHONE_GONE, sha('a'), "/photo/2026/03/a.jpg")
                .copy(uri = ImportedStorage.REMOVABLE, lastError = IMPORT_UNSETTLED)
            runBlocking { db.files().upsert(listOf(imported)) }

            vm.compareAnyStorage()
            pumpMain { decided.isNotEmpty() && !vm.state.value.busy }

            assertEquals(emptyList<String>(), probe.onMain)
            assertEquals(listOf("scan", "hash media:100"), probe.offMain)
            assertEquals(BackupStatus.DONE, runBlocking { db.files().get("media:100") }!!.status)
        }
    }

    @Test
    fun `regression - a restore adds protected NAS originals off the main thread`() {
        val entry = runBlocking {
            repo.save(settings)
            oldPhone()
            old.nasOriginals().protect("host", "/photo", listOf("/photo/original.jpg"))
            publishOld()
        }
        val probe = ThreadProbe().apply { release.countDown() }
        onMainLooper(probe) { vm, db ->
            pumpChoice(vm)
            // On the main thread the database refuses the durable transaction, as in the app.
            vm.restore(entry)
            pumpMain { vm.state.value.message != null && !vm.state.value.busy }

            assertTrue(vm.state.value.message is DbBackupMessage.Restored)
            assertTrue(runBlocking(Dispatchers.IO) { db.nasOriginals().blocks("/photo/original.jpg", false) })
        }
    }

    /** Two imported photos, the first one locked, with the same content on this phone under new keys; not compared yet. */
    private suspend fun importedLocked() {
        live.files().upsert(
            listOf('a' to 1, 'b' to 2).map { (c, id) ->
                row("imported:media:$id", 10, BackupStatus.PHONE_GONE, sha(c), "/photo/2026/03/$c.jpg")
                    .copy(uri = ImportedStorage.PRIMARY, lastError = IMPORT_UNSETTLED)
            },
        )
        live.locks().lock(LockEntity(LockScope.PHONE, "imported:media:1"))
        onPhone("media:100", 10, sha('a'))
        onPhone("media:101", 10, sha('b'))
    }

    private suspend fun assertNotCompared() {
        assertEquals(2, live.imports().unsettled().size)
        assertEquals(BackupStatus.PENDING, live.files().get("media:100")!!.status)
        assertEquals(listOf("imported:media:1"), live.locks().locked(LockScope.PHONE).first())
    }

    private suspend fun assertCompared() {
        assertTrue(live.imports().unsettled().isEmpty())
        assertNull(live.files().get("imported:media:1"))
        assertEquals(BackupStatus.DONE, live.files().get("media:100")!!.status)
        assertEquals(BackupStatus.DONE, live.files().get("media:101")!!.status)
        assertEquals(listOf("media:100"), live.locks().locked(LockScope.PHONE).first())
    }

    @Test
    fun `regression - cancelling a compare stops after the file being read and the next compare finishes it`() = scope.runTest {
        importedLocked()
        val service = service()
        val hashing = CountDownLatch(1)
        val go = CountDownLatch(1)
        val hashed = CopyOnWriteArrayList<String>()
        onHash = { hashed += it; hashing.countDown(); go.await(10, TimeUnit.SECONDS) }
        withContext(Dispatchers.Default) {
            val compare = launch { service.reconcile(settings) }
            assertTrue(hashing.await(10, TimeUnit.SECONDS))
            compare.cancel()
            go.countDown()
            compare.join()
            assertTrue(compare.isCancelled)
        }

        assertEquals(1, hashed.size)
        assertNotCompared()
        assertFalse(service.runLock.isLocked)
        assertFalse(mediaScanLock.isLocked)

        assertEquals(0, service.reconcile(settings).waiting)
        assertCompared()
    }

    @Test
    fun `regression - cancelling while comparing with exclusions stops after the file being read`() = scope.runTest {
        live.files().upsert(listOf(row("imported:media:4", 40, BackupStatus.EXCLUDED, sha('c')).copy(uri = ImportedStorage.PRIMARY)))
        onPhone("media:100", 40, sha('c'))
        onPhone("media:101", 40, sha('d'))
        val service = service()
        val hashed = CopyOnWriteArrayList<String>()
        lateinit var compare: Job
        onHash = { hashed += it; compare.cancel() }
        withContext(Dispatchers.Default) {
            compare = launch(start = CoroutineStart.LAZY) { service.reconcile(settings) }
            compare.join()
        }

        assertEquals(1, hashed.size)
        assertEquals(1, live.imports().importedExclusions().size)
        assertFalse(service.runLock.isLocked)
        assertFalse(mediaScanLock.isLocked)

        onHash = {}
        service.reconcile(settings)
        assertEquals(BackupStatus.EXCLUDED, live.files().get("media:100")!!.status)
        assertEquals(BackupStatus.PENDING, live.files().get("media:101")!!.status)
        assertTrue(live.imports().importedExclusions().isEmpty())
    }

    @Test
    fun `regression - a compare moves imported photos and their locks together or not at all`() = scope.runTest {
        importedLocked()
        live.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_lock BEFORE UPDATE ON locks BEGIN SELECT RAISE(ABORT, 'no lock move'); END")

        val failed = runCatching { service().reconcile(settings) }.exceptionOrNull()

        assertTrue("$failed", failed is SQLException)
        assertNotCompared()

        live.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_lock")
        assertEquals(0, service().reconcile(settings).waiting)
        assertCompared()
    }

    @Test
    fun `regression - a restore that cannot be stored durably says nothing was changed`() = scope.runTest {
        repo.save(settings)
        oldPhone()
        old.nasOriginals().protect("host", "/photo", listOf("/photo/original.jpg"))
        val entry = publishOld()
        val vm = started(vm())
        vm.until { true }
        vm.chooseBackup()
        vm.until { it.choice != null }

        // The live database of this test is in memory, without the write-ahead log a durable transaction needs.
        vm.restore(entry)
        vm.until { it.message != null }

        val message = vm.state.value.message
        assertTrue("$message", message is DbBackupMessage.RestoreFailed && "journal_mode" in message.error)
        assertTrue(live.imports().allFiles().isEmpty())
        assertTrue(live.imports().allIndex().isEmpty())
        assertTrue(live.imports().allLocks().isEmpty())
        assertTrue(live.nasOriginals().all().isEmpty())
        assertFalse(service().isDecided(settings))
        assertTrue(decided.isEmpty())
    }

    private fun failLockMoves() =
        live.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_lock BEFORE UPDATE ON locks BEGIN SELECT RAISE(ABORT, 'no lock move'); END")

    @Test
    fun `regression - a restore whose compare fails is a restore, and the next backup compares again`() = scope.runTest {
        repo.save(settings)
        oldPhone()
        publishOld()
        onPhone("media:100", 10, sha('a'))
        val vm = started(vm())
        vm.until { true }
        vm.checkOffer()
        vm.until { it.choice != null }
        failLockMoves()

        vm.restore(vm.state.value.choice!!.snapshots.single())
        vm.until { it.message != null }

        val message = vm.state.value.message
        assertTrue("$message", message is DbBackupMessage.RestoredNotCompared && "no lock move" in message.error)
        assertNull(vm.state.value.choice)
        assertFalse(vm.state.value.undecided)
        assertTrue(service().isDecided(settings))
        assertEquals(listOf(settings), decided)
        assertEquals(IMPORT_UNSETTLED, live.files().get("imported:media:1")!!.lastError)

        // As the backup worker does before it uploads.
        live.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_lock")
        assertEquals(0, service().reconcileLocked(settings).waiting)
        assertEquals(BackupStatus.DONE, live.files().get("media:100")!!.status)
        assertEquals(listOf("media:100"), live.locks().locked(LockScope.PHONE).first())
    }

    @Test
    fun `a cancellation during the compare of a restore is passed on`() = scope.runTest {
        oldPhone()
        val entry = publishOld()
        onPhone("media:100", 10, sha('a'))
        onHash = { throw CancellationException("stopped") }
        val service = service()

        val failed = runCatching { service.restoreListed(settings, entry) }.exceptionOrNull()

        assertTrue("$failed", failed is CancellationException)
        assertFalse(service.runLock.isLocked)
    }

    /** Makes [repo] refuse to save anything while [diskFull] is set, as on a full phone. */
    private fun useRepoThatFailsWhenDiskFull() {
        val store = PreferenceDataStoreFactory.create(scope = scope.backgroundScope) { File(tmp.root, "full.preferences_pb") }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = SettingsRepository(
            object : DataStore<Preferences> by store {
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences) =
                    if (diskFull) throw IOException("disk full") else store.updateData(transform)
            },
            SecretCipher { key },
        )
    }

    private var diskFull = false

    @Test
    fun `regression - a restore whose choice cannot be saved says so and the user can choose again`() = scope.runTest {
        useRepoThatFailsWhenDiskFull()
        repo.save(settings)
        oldPhone()
        publishOld()
        val vm = started(vm())
        vm.until { true }
        vm.checkOffer()
        vm.until { it.choice != null }
        val choice = vm.state.value.choice!!
        diskFull = true

        vm.restore(choice.snapshots.single())
        vm.until { it.message != null }

        assertEquals(DbBackupMessage.RestoreChoiceNotSaved("disk full"), vm.state.value.message)
        assertEquals(choice, vm.state.value.choice)
        assertTrue(vm.state.value.undecided)
        assertFalse(service().isDecided(settings))
        assertTrue(decided.isEmpty())
        assertEquals(IMPORT_UNSETTLED, live.files().get("imported:media:1")!!.lastError)

        vm.dismissMessage()
        vm.until { it.message == null }
        diskFull = false
        vm.restore(choice.snapshots.single())
        vm.until { it.message != null }
        assertTrue(vm.state.value.message is DbBackupMessage.Restored)
        assertTrue(service().isDecided(settings))
        assertEquals(listOf(settings), decided)
    }

    @Test
    fun `regression - declining a choice that cannot be saved keeps the choice open and says so`() = scope.runTest {
        useRepoThatFailsWhenDiskFull()
        repo.save(settings)
        oldPhone()
        publishOld()
        val vm = started(vm())
        vm.until { true }
        vm.checkOffer()
        vm.until { it.choice != null }
        val choice = vm.state.value.choice!!
        diskFull = true

        vm.decline()
        vm.until { it.message != null }

        assertEquals(DbBackupMessage.ChoiceNotSaved("disk full"), vm.state.value.message)
        assertEquals(choice, vm.state.value.choice)
        assertTrue(vm.state.value.undecided)
        assertFalse(service().isDecided(settings))
        assertTrue(decided.isEmpty())

        vm.dismissMessage()
        vm.until { it.message == null }
        diskFull = false
        vm.decline()
        vm.until { it.choice == null }
        assertTrue(service().isDecided(settings))
        assertEquals(listOf(settings), decided)
    }

    @Test
    fun `regression - an empty NAS whose choice cannot be saved says so and the question comes back`() = scope.runTest {
        useRepoThatFailsWhenDiskFull()
        repo.save(settings)
        val vm = started(vm())
        vm.until { true }
        diskFull = true

        vm.checkOffer()
        vm.until { it.message != null }

        assertEquals(DbBackupMessage.OfferNotSaved("disk full"), vm.state.value.message)
        assertTrue(vm.state.value.undecided)
        assertFalse(service().isDecided(settings))
        assertTrue(decided.isEmpty())

        vm.dismissMessage()
        vm.until { it.message == null }
        diskFull = false
        vm.checkOffer()
        vm.until { it.message == null && !it.undecided }
        assertTrue(service().isDecided(settings))
    }

    @Test
    fun `regression - a full phone after a failed search does not show the old list failure again`() = scope.runTest {
        useRepoThatFailsWhenDiskFull()
        repo.save(settings)
        nas.failConnects = 1
        val vm = started(vm())
        vm.until { true }
        vm.checkOffer()
        vm.until { it.offerFailed != null }
        diskFull = true

        vm.checkOffer()
        vm.until { it.message != null }

        assertEquals(DbBackupMessage.OfferNotSaved("disk full"), vm.state.value.message)
        assertNull(vm.state.value.offerFailed)
        assertTrue(vm.state.value.undecided)
        assertFalse(service().isDecided(settings))
    }

    @Test
    fun `regression - choosing no backup when the choice cannot be saved says so and keeps it open`() = scope.runTest {
        useRepoThatFailsWhenDiskFull()
        repo.save(settings)
        val vm = started(vm())
        vm.until { true }
        diskFull = true

        vm.chooseBackup()
        vm.until { it.message != null }

        assertEquals(DbBackupMessage.ChoiceNotSaved("disk full"), vm.state.value.message)
        assertFalse(service().isDecided(settings))
        assertTrue(decided.isEmpty())

        vm.dismissMessage()
        vm.until { it.message == null }
        diskFull = false
        vm.chooseBackup()
        vm.until { it.message != null }
        assertEquals(DbBackupMessage.NoneFound, vm.state.value.message)
        assertTrue(service().isDecided(settings))
        assertEquals(listOf(settings), decided)
    }

    @Test
    fun `regression - a failed restore keeps no protected NAS originals, and a retry adds all`() {
        val entry = runBlocking {
            repo.save(settings)
            oldPhone()
            old.nasOriginals().protect("host", "/photo", listOf("/photo/original.jpg"))
            publishOld()
        }
        val probe = ThreadProbe().apply { release.countDown() }
        onMainLooper(probe) { vm, db ->
            fun sql(statement: String) = runBlocking(Dispatchers.IO) { db.openHelper.writableDatabase.execSQL(statement) }
            pumpChoice(vm)
            // The last write of the restore fails.
            sql("CREATE TRIGGER fail_lock BEFORE INSERT ON locks BEGIN SELECT RAISE(ABORT, 'no lock'); END")
            vm.restore(entry)
            pumpMain { vm.state.value.message != null && !vm.state.value.busy }

            assertTrue(vm.state.value.message is DbBackupMessage.RestoreFailed)
            runBlocking(Dispatchers.IO) {
                assertTrue(db.nasOriginals().all().isEmpty())
                assertTrue(db.imports().allFiles().isEmpty())
                assertTrue(db.imports().allIndex().isEmpty())
            }

            sql("DROP TRIGGER fail_lock")
            vm.dismissMessage()
            vm.restore(entry)
            pumpMain { vm.state.value.message != null && !vm.state.value.busy }
            assertTrue(vm.state.value.message is DbBackupMessage.Restored)
            runBlocking(Dispatchers.IO) {
                assertEquals(1, db.nasOriginals().all().size)
                assertEquals(2, db.imports().allLocks().size)
            }
        }
    }

    private companion object {
        val ORIGIN = "0123456789abcdef".repeat(2)
    }

    @Test
    fun `a restored record that was seen as excluded loses that marker, so its loss is told again`() = scope.runTest {
        val seen = backedUp("media:1", 'a').copy(status = BackupStatus.NAS_GONE, lastError = EXCLUDED_GONE_ACKNOWLEDGED)
        val importer = DbImporter(live)
        val rows = ImportedRows(listOf(seen), emptyList(), emptyList())
        importer.merge(rows, "/photo", importer.nasChecks(rows, "/photo").mapValues { false })

        val imported = live.files().get("imported:media:1")!!
        assertEquals(BackupStatus.BOTH_GONE to IMPORT_UNSETTLED, imported.status to imported.lastError)
    }
}
