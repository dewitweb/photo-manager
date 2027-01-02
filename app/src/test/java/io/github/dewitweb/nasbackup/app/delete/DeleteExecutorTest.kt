// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.backup.BackupCoordinator
import io.github.dewitweb.nasbackup.app.backup.BackupOutcome
import io.github.dewitweb.nasbackup.app.backup.NasVerifier
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.RoomUploadIndex
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.gallery.PhonePresence
import io.github.dewitweb.nasbackup.app.gallery.PhonePresenceIndex
import io.github.dewitweb.nasbackup.app.settings.ExclusionStore
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import io.github.dewitweb.nasbackup.core.media.NasDeleter
import io.github.dewitweb.nasbackup.core.media.RemoveResultUnknown
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import java.time.Instant
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class DeleteExecutorTest {
    private lateinit var db: BackupDatabase
    private val nas = FakeNas()
    private val path = "/photo/Camera/2026/12/a.jpg"
    private val trashed = mutableListOf<List<String>>()
    private var confirmTrash = true
    private var mode = PhoneDeleteMode.PHONE_AND_NAS
    private var settings = NasSettings(listOf(NasAddress("nas.local")), "w", "p", photoBaseDir = "/photo")

    /** Runs in the remove call of a NAS file: the NAS did it, but its answer can get lost here. */
    private var afterNasDelete: () -> Unit = {}
    private var beforeNasStat: () -> Unit = {}
    private var refuseRemove = false
    private var removes = 0

    /** A new connection of the NAS delete. */
    private fun nasFiles(): RemoteFs = nas.connect().let { base ->
        object : RemoteFs by base {
            override fun stat(path: String) = beforeNasStat().let { base.stat(path) }

            override fun removeFile(path: String) {
                removes++
                if (refuseRemove) throw RemoveRefusedException("permission denied")
                base.removeFile(path)
                afterNasDelete()
            }
        }
    }

    private var beforeNasDelete: () -> Unit = {}
    private val cleanupFailures = mutableListOf<Exception>()

    @get:Rule
    val tmp = TemporaryFolder()

    /** Phone URIs MediaStore reports in the trash after a confirmed [DeleteExecutor.execute]. */
    private val inTrash = mutableSetOf<String>()
    private lateinit var identity: InstallIdentity
    private lateinit var queue: NasDeleteQueue
    private var now = 1_000_000L

    private fun newQueue(identity: InstallIdentity) = NasDeleteQueue(db, identity, scope = { settings.deleteScope() }, clock = { now })

    private fun executor(
        runLock: Mutex? = null, scanLock: Mutex = Mutex(), restoring: Set<String> = emptySet(),
        originalContent: suspend (String) -> OriginalContent? = { null },
        sessions: NasSessionProvider? = null, nasLock: Mutex = Mutex(),
        excluded: suspend (BackupFileEntity) -> Boolean? = { false },
        soleCopyEnded: () -> Unit = {},
    ) = DeleteExecutor(
        db,
        deleteOnNas = { p, beforeRemove ->
            NasDeleter().delete(nasFiles(), p, beforeRemove)
        },
        existsOnNas = { p -> sessions?.useOwn { it.stat(p) != null } ?: nas.connect().use { it.stat(p) != null } },
        trashPhone = { uris ->
            trashed += uris
            if (confirmTrash) inTrash += uris
            confirmTrash
        },
        settings = { settings.copy(phoneSwipeDelete = mode) },
        mediaScanLock = scanLock,
        nasLock = nasLock,
        phoneState = { uris -> uris.associateWith { PhoneItemState(trashed = it in inTrash, size = 1, modifiedAt = 1) } },
        statOnNas = { p -> if (sessions != null) statOnOwn(sessions, p) else nas.connect().use { it.stat(p) } },
        runLock = runLock,
        restoring = { restoring },
        deleteSoleOnNas = { p, beforeRemove ->
            beforeNasDelete()
            sessions?.let { removeSoleCopy(it, p, beforeRemove) { e -> cleanupFailures += e } }
                ?: nasFiles().use { NasDeleter().deleteSoleCopy(it, p, beforeRemove) { e -> cleanupFailures += e } }
        },
        queue = queue,
        originalContent = originalContent,
        excluded = excluded,
        soleCopyEnded = soleCopyEnded,
    )

    // One content for every row: phone files that share a NAS file have the same backup.
    private fun row(id: Int, remotePath: String? = path, status: BackupStatus = BackupStatus.DONE, source: String = "media") = BackupFileEntity(
        key = "$source:$id", source = source, uri = "content://media/$id", name = "a.jpg", relativePath = "DCIM/Camera/a.jpg",
        size = 1, modifiedAt = 1, capturedAt = 1, status = status, sha256 = "sha1", remotePath = remotePath,
    )

    private fun target(id: Int) = PhoneTarget("media:$id", "content://media/$id")

    @Before
    fun setUp() {
        // A file database in WAL mode, like the app's: a remove is only sent after a durable record.
        db = Room.databaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java, "delete-${System.nanoTime()}.db")
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()
        identity = InstallIdentity(tmp.newFolder("install"), syncDir = {})
        queue = newQueue(identity)
        nas.put(path, byteArrayOf(1))
        nas.put("/photo/Camera/2026/12/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(2))
    }

    @After
    fun tearDown() = db.close()

    private suspend fun planFor(target: DeleteTarget) = (executor().decide(target) as DeleteDecision.Delete).plan

    private suspend fun intents() = queue.intents.first()

    private suspend fun intentOn(nasPath: String) = intents().single { it.nasPath == nasPath }

    @Test
    fun `indexed original is kept without confirmation or when content changes after confirmation`() = runTest {
        db.nasOriginals().protect("host", "/photo", listOf(path))
        var current = OriginalContent(settings.deleteScope(), path, "sha", 1, 1)
        val executor = executor(originalContent = { current })
        val plan = (executor.decide(DeleteTarget.Nas(path, confirmed = true)) as DeleteDecision.Delete).plan
        assertTrue(executor.execute(plan) is DeleteOutcome.Failed)
        val approved = executor.approveOriginal(plan)!!
        current = current.copy(sha256 = "changed")
        assertTrue(executor.execute(approved) is DeleteOutcome.Failed)
        assertTrue(path in nas.files)
        current = current.copy(sha256 = "sha")
        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), executor.execute(approved))
    }

    @Test
    fun `NAS tab delete of a file no longer on the phone removes it with its thumbnails, index entry and lock`() = runTest {
        db.contentIndex().put(ContentIndexEntity("sha1", path, 1))
        assertEquals(DeleteDecision.ConfirmNas(path), executor().decide(DeleteTarget.Nas(path)))
        val plan = planFor(DeleteTarget.Nas(path, confirmed = true))

        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), executor().execute(plan))

        assertTrue(nas.files.isEmpty())
        assertNull(db.contentIndex().find("sha1"))
        assertTrue(trashed.isEmpty())
    }

    @Test
    fun `regression - deleting a NAS file shared by two phone rows updates both rows`() = runTest {
        db.files().upsert(listOf(row(1), row(2)))
        val ex = executor()

        ex.execute(planFor(DeleteTarget.Nas(path, PhoneCopyChoice.KEEP_EXCLUDED)))

        listOf("media:1", "media:2").forEach { key ->
            val r = db.files().get(key)!!
            assertEquals(BackupStatus.EXCLUDED, r.status)
            assertNull(r.remotePath)
        }
        assertTrue(db.files().byRemotePath(path).isEmpty())
    }

    @Test
    fun `keeping the phone copy for the next backup marks it pending`() = runTest {
        db.files().upsert(listOf(row(1), row(2)))
        executor().execute(planFor(DeleteTarget.Nas(path, PhoneCopyChoice.KEEP_BACK_UP_AGAIN)))
        assertEquals(listOf(BackupStatus.PENDING, BackupStatus.PENDING), listOf("media:1", "media:2").map { db.files().get(it)!!.status })
        assertFalse(path in nas.files)
    }

    @Test
    fun `deleting from the phone too trashes all phone copies and queues the NAS file only once they are in the trash`() = runTest {
        db.files().upsert(listOf(row(1), row(2)))
        val outcome = executor().execute(planFor(DeleteTarget.Nas(path, PhoneCopyChoice.DELETE_FROM_PHONE)))

        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasQueued = true), outcome)
        assertEquals(listOf(listOf("content://media/1", "content://media/2")), trashed)
        // The NAS file waits for the NAS runner; until then the rows are the app's own deletes.
        assertTrue(path in nas.files)
        assertEquals(listOf(DELETED_IN_APP, DELETED_IN_APP), listOf("media:1", "media:2").map { db.files().get(it)!!.lastError })
        val queued = intentOn(path)
        assertEquals(IntentState.WAITING, queued.state)
        assertEquals(listOf("media:1", "media:2"), queued.keys)
    }

    @Test
    fun `declining Android's trash confirmation keeps everything`() = runTest {
        db.files().upsert(listOf(row(1)))
        confirmTrash = false
        val outcome = executor().execute(planFor(DeleteTarget.Phone(target(1))))
        assertEquals(DeleteOutcome.Cancelled, outcome)
        assertTrue(path in nas.files)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertEquals(IntentState.CANCELLED, intentOn(path).state)
        assertEquals(IntentNote.DECLINED, intentOn(path).note)
    }

    @Test
    fun `a NAS plan run after the NAS was removed only trashes the phone file`() = runTest {
        db.files().upsert(listOf(row(1)))
        val plan = planFor(DeleteTarget.Phone(target(1)))
        assertEquals(path, plan.nasPath)
        val nasPlan = DeletePlan(nasPath = path)

        settings = NasSettings()
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.NOT_CONFIGURED), executor().execute(plan))
        assertTrue(executor().execute(nasPlan) is DeleteOutcome.Failed)

        assertEquals(listOf(listOf("content://media/1")), trashed)
        assertEquals(2, nas.files.size)
        // Trashed by the app itself: kept only as restore evidence, so no scan reports it as removed by another app.
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)
        assertTrue(db.files().gone().first().isEmpty())
    }

    @Test
    fun `ask mode decides again with the choice, so changed facts count`() = runTest {
        mode = PhoneDeleteMode.ASK
        db.files().upsert(listOf(row(1)))
        assertEquals(DeleteDecision.NeedsChoice(notOnNas = false, nasKeep = null), executor().decide(DeleteTarget.Phone(target(1))))

        db.files().upsert(listOf(row(1, status = BackupStatus.PENDING)))
        val plan = planFor(DeleteTarget.Phone(target(1), PhoneChoice.PHONE_AND_NAS))
        assertEquals(DeletePlan(phone = listOf(target(1)), nasKept = NasKeepReason.NOT_BACKED_UP), plan)
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.NOT_BACKED_UP), executor().execute(plan))
        assertTrue(path in nas.files)

        db.locks().lock(LockEntity(LockScope.PHONE, "media:2"))
        db.files().upsert(listOf(row(2)))
        PhoneChoice.entries.forEach { choice ->
            assertEquals(DeleteDecision.Locked, executor().decide(DeleteTarget.Phone(target(2), choice)))
        }
    }

    @Test
    fun `ask mode with phone and NAS chosen queues the NAS file, or keeps everything when Android's trash dialog is declined`() = runTest {
        mode = PhoneDeleteMode.ASK
        db.files().upsert(listOf(row(1)))
        val plan = planFor(DeleteTarget.Phone(target(1), PhoneChoice.PHONE_AND_NAS))
        assertEquals(path, plan.nasPath)

        confirmTrash = false
        assertEquals(DeleteOutcome.Cancelled, executor().execute(plan))
        assertTrue(path in nas.files)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)

        confirmTrash = true
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasQueued = true), executor().execute(plan))
        assertTrue(path in nas.files)
        assertEquals(setOf(IntentState.CANCELLED, IntentState.WAITING), intents().map { it.state }.toSet())
    }

    @Test
    fun `the app's own phone delete is never reported as removed by another app`() = runTest {
        // Other content on the phone: the trashed file's row stays as evidence.
        db.files().upsert(listOf(row(1), row(2).copy(sha256 = "sha2")))
        executor().execute(planFor(DeleteTarget.Phone(target(1))))

        db.files().applyScan("media", emptyList(), covers = { it.key == "media:1" }) { true }

        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
        assertTrue(db.files().gone().first().isEmpty())
        assertEquals(0, db.files().countNewPhoneGone())
    }

    @Test
    fun `regression - a file trashed in the app keeps its backup as evidence, is absent on the NAS tab, and a restore resolves it`() = runTest {
        mode = PhoneDeleteMode.PHONE_ONLY
        db.files().upsert(listOf(row(1)))
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), executor().execute(planFor(DeleteTarget.Phone(target(1)))))
        db.files().applyScan("media", emptyList()) { true }

        suspend fun presence(scanned: Set<String>) = PhonePresenceIndex.of(db.files().bySource("media"), scanned, { true }, { true }).of(path)
        assertEquals(PhonePresence.ABSENT, presence(emptySet()))
        assertTrue(db.files().gone().first().isEmpty())
        assertEquals(0, db.files().countNewPhoneGone())

        val restored = row(5).copy(sha256 = "sha1")
        db.files().recordRestored(restored)
        assertNull(db.files().get("media:1"))
        assertEquals(PhonePresence.PRESENT, presence(setOf(restored.key)))
    }

    @Test
    fun `regression - a file trashed in the app stays an own delete while its NAS copy is missing and back`() = runTest {
        mode = PhoneDeleteMode.PHONE_ONLY
        db.files().upsert(listOf(row(1), row(2, source = "folder", status = BackupStatus.PHONE_GONE).copy(lastError = GONE_ACKNOWLEDGED)))
        executor().execute(planFor(DeleteTarget.Phone(target(1))))
        val newWarnings = suspend { db.files().gone().first().filter { it.lastError == null } }

        // The NAS check finds the NAS copy missing: kept and listed as evidence of that loss, but no new phone warning.
        assertEquals(1, db.files().transition("media:1", BackupStatus.PHONE_GONE, BackupStatus.BOTH_GONE, path))
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)
        assertTrue(db.files().gone().first().any { it.key == "media:1" })
        // OK on it takes it off the list; a repeated OK changes nothing.
        repeat(2) { db.files().acknowledgeGone(listOf("media:1"), BackupStatus.BOTH_GONE) }
        assertEquals(DELETED_IN_APP_ACKNOWLEDGED, db.files().get("media:1")!!.lastError)
        assertTrue(db.files().gone().first().none { it.key == "media:1" })
        assertTrue(db.files().statusCounts().first().none { it.status == BackupStatus.BOTH_GONE })

        // The NAS copy is back: still the app's own delete, never reported as removed by another app.
        assertEquals(1, db.files().transition("media:1", BackupStatus.BOTH_GONE, BackupStatus.PHONE_GONE, path))
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)
        assertTrue(db.files().gone().first().none { it.key == "media:1" })
        assertEquals(0, db.files().countNewPhoneGone())
        val presence = PhonePresenceIndex.of(db.files().bySource("media"), emptySet(), { true }, { true })
        assertEquals(PhonePresence.ABSENT, presence.of(path))

        // Gone again: a new loss, so it is listed again.
        db.files().transition("media:1", BackupStatus.PHONE_GONE, BackupStatus.BOTH_GONE, path)
        assertTrue(db.files().gone().first().any { it.key == "media:1" })
        db.files().transition("media:1", BackupStatus.BOTH_GONE, BackupStatus.PHONE_GONE, path)

        // A file removed by another app still gets a new warning when its NAS copy goes missing.
        assertEquals(1, db.files().transition("folder:2", BackupStatus.PHONE_GONE, BackupStatus.BOTH_GONE, path))
        assertEquals(listOf("folder:2"), newWarnings().map { it.key })
    }

    @Test
    fun `evidence of a file trashed in the app keeps the NAS file of another phone copy as shared`() = runTest {
        settings = settings.copy(folderBaseDir = "/photo")
        db.files().upsert(listOf(row(1), row(2, source = "folder")))
        assertEquals(NasKeepReason.SHARED, planFor(DeleteTarget.Phone(target(1))).nasKept)
        executor().execute(planFor(DeleteTarget.Phone(target(1))))
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)

        // Its restore needs the NAS file: a delete of the other phone copy keeps it.
        val other = PhoneTarget("folder:2", "content://media/2")
        val plan = planFor(DeleteTarget.Phone(other))
        assertEquals(NasKeepReason.SHARED, plan.nasKept)
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.SHARED), executor().execute(plan))
        assertTrue(path in nas.files)
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)
        assertTrue(intents().isEmpty())
    }

    @Test
    fun `a NAS file whose phone copies another app removed asks about no phone copy and forgets them on delete`() = runTest {
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        assertTrue(executor().nasFacts(path).phoneCopies.isEmpty())

        val outcome = executor().execute(planFor(DeleteTarget.Nas(path, confirmed = true)))

        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), outcome)
        assertTrue(trashed.isEmpty())
        assertNull(db.files().get("media:1"))
    }

    @Test
    fun `phone tab delete keeps the NAS file when another phone row shares it`() = runTest {
        db.files().upsert(listOf(row(1), row(2)))
        val plan = planFor(DeleteTarget.Phone(target(1)))
        assertEquals(NasKeepReason.SHARED, plan.nasKept)

        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.SHARED), executor().execute(plan))
        assertTrue(path in nas.files)
        assertEquals(path, db.files().get("media:2")!!.remotePath)
    }

    @Test
    fun `phone tab delete of both copies queues the NAS file once the phone file is in the trash`() = runTest {
        db.files().upsert(listOf(row(1)))
        val outcome = executor().execute(planFor(DeleteTarget.Phone(target(1))))
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasQueued = true), outcome)
        assertTrue(path in nas.files)
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)
        assertEquals(IntentState.WAITING, intentOn(path).state)
    }

    @Test
    fun `a delete chosen for one NAS is never queued after the NAS settings changed`() = runTest {
        db.files().upsert(listOf(row(1)))
        val plan = planFor(DeleteTarget.Phone(target(1)))
        settings = settings.copy(addresses = listOf(NasAddress("other.local")))

        val outcome = executor().execute(plan) as DeleteOutcome.Failed

        assertTrue(outcome.phoneTrashed)
        assertTrue(path in nas.files)
        assertTrue(intents().isEmpty())
    }

    @Test
    fun `the NAS copy is kept when the backup status changed before the delete ran`() = runTest {
        db.files().upsert(listOf(row(1)))
        val plan = planFor(DeleteTarget.Phone(target(1)))
        assertEquals(path, plan.nasPath)
        db.files().upsert(listOf(row(1, status = BackupStatus.PENDING)))

        val outcome = executor().execute(plan)

        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.NOT_BACKED_UP), outcome)
        assertTrue(path in nas.files)
        assertNull(db.files().get("media:1"))
    }

    @Test
    fun `the NAS copy is kept when the phone file now points at another NAS file`() = runTest {
        db.files().upsert(listOf(row(1)))
        val plan = planFor(DeleteTarget.Nas(path, PhoneCopyChoice.DELETE_FROM_PHONE))
        db.files().upsert(listOf(row(1, remotePath = "/photo/Camera/2026/12/b.jpg")))

        val outcome = executor().execute(plan)

        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.NOT_BACKED_UP), outcome)
        assertTrue(path in nas.files)
    }

    @Test
    fun `locks are checked again right before deleting`() = runTest {
        db.files().upsert(listOf(row(1)))
        val nasPlan = planFor(DeleteTarget.Nas(path, PhoneCopyChoice.KEEP_EXCLUDED))
        val phonePlan = planFor(DeleteTarget.Phone(target(1)))
        db.locks().lock(LockEntity(LockScope.NAS, path))

        assertEquals(DeleteOutcome.Locked, executor().execute(nasPlan))
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.LOCKED), executor().execute(phonePlan))
        assertTrue(path in nas.files)
        assertEquals(listOf(path), db.locks().locked(LockScope.NAS).first())

        db.locks().lock(LockEntity(LockScope.PHONE, "media:1"))
        trashed.clear()
        assertEquals(DeleteOutcome.Locked, executor().execute(phonePlan))
        assertTrue(trashed.isEmpty())
    }

    @Test
    fun `a locked NAS file or phone copy is blocked by the policy`() = runTest {
        db.files().upsert(listOf(row(1)))
        db.locks().lock(LockEntity(LockScope.PHONE, "media:1"))
        assertEquals(DeleteDecision.AskPhoneCopies(canDeleteFromPhone = false), executor().decide(DeleteTarget.Nas(path)))
        assertEquals(DeleteDecision.Locked, executor().decide(DeleteTarget.Phone(target(1))))
        db.locks().lock(LockEntity(LockScope.NAS, path))
        assertEquals(DeleteDecision.Locked, executor().decide(DeleteTarget.Nas(path)))
    }

    @Test
    fun `an unreachable NAS keeps the file and the database unchanged`() = runTest {
        db.files().upsert(listOf(row(1)))
        nas.failConnects = 1
        val outcome = executor().execute(planFor(DeleteTarget.Nas(path, PhoneCopyChoice.KEEP_EXCLUDED)))
        assertTrue(outcome is DeleteOutcome.Failed)
        assertTrue(path in nas.files)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `regression - a NAS file that looks gone after a remove without an answer is not taken as deleted`() = runTest {
        db.files().upsert(listOf(row(1), row(2)))
        db.contentIndex().put(ContentIndexEntity("sha1", path, 1))
        afterNasDelete = { throw RemoteFsException("connection dropped") }

        val outcome = executor().execute(planFor(DeleteTarget.Nas(path, PhoneCopyChoice.KEEP_BACK_UP_AGAIN)))

        assertTrue("$outcome", (outcome as DeleteOutcome.Failed).cause is NasDeleteUnknown)
        assertEquals(listOf(BackupStatus.NAS_GONE, BackupStatus.NAS_GONE), listOf("media:1", "media:2").map { db.files().get(it)!!.status })
        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.SENT_UNKNOWN, intentOn(path).let { it.state to it.note })
    }

    private val phone = mutableMapOf<String, PhoneItemState>()
    private val scanLock = Mutex()
    private var gateOpen = true
    private var gateActive = 0
    private val gate = DeleteGate {
        if (gateOpen) {
            gateActive++
            AutoCloseable { gateActive-- }
        } else {
            null
        }
    }

    /** Android's answer per request; by default it confirms and MediaStore moves the items to the trash. */
    private var answer: suspend (List<String>) -> Boolean = { uris -> trashOnPhone(uris); true }

    private fun trashOnPhone(uris: List<String>) = uris.forEach { phone[it] = phone.getValue(it).copy(trashed = true) }

    private val nasLock = Mutex()
    private val claims = DeleteClaims()

    /** Runs while a NAS-tab delete holds the NAS file, before the file is removed. */
    private var duringNasDelete: suspend () -> Unit = {}
    private var failRequest = false

    /** Runs before each MediaStore read of the state of phone items, with the number of that read. */
    private var beforePhoneRead: suspend (Int) -> Unit = {}
    private var phoneReads = 0

    /** [single]: used for one swipe, whose caller holds the operation ticket instead of the gate. */
    private fun batchExecutor(max: Int = PhoneTrash.MAX_URIS_PER_REQUEST, single: Boolean = false, nasLock: Mutex = this.nasLock) = DeleteExecutor(
        db,
        deleteOnNas = { p, beforeRemove ->
            duringNasDelete()
            NasDeleter().delete(nasFiles(), p, beforeRemove)
        },
        existsOnNas = { p -> nas.connect().use { it.stat(p) != null } },
        trashPhone = { uris ->
            // Neither the operation gate nor the scan lock is held while Android's confirmation is on screen.
            assertEquals(0, gateActive)
            // A swipe that needs no backup holds the scan lock itself.
            assertEquals(single, scanLock.isLocked)
            trashed += uris
            answer(uris)
        },
        settings = { settings.copy(phoneSwipeDelete = mode) },
        mediaScanLock = scanLock,
        nasLock = nasLock,
        phoneState = { uris ->
            beforePhoneRead(++phoneReads)
            uris.mapNotNull { u -> phone[u]?.let { u to it } }.toMap()
        },
        statOnNas = { p -> nas.connect().use { it.stat(p) } },
        maxUrisPerRequest = max,
        requestTrash = { id, uris ->
            // Android's request is built under the gate; it is shown and awaited only after the gate is free again.
            assertEquals(if (single) 0 else 1, gateActive)
            if (failRequest) throw IllegalStateException("No request")
            requestIds += id
            built += uris
            val ask: suspend () -> Boolean = {
                assertEquals(0, gateActive)
                assertFalse(scanLock.isLocked)
                trashed += uris
                answer(uris)
            }
            ask
        },
        queue = queue,
        claims = claims,
    )

    private val built = mutableListOf<List<String>>()
    private val requestIds = mutableListOf<String>()

    private suspend fun onPhone(vararg rows: BackupFileEntity) {
        db.files().upsert(rows.toList())
        rows.forEach { phone[it.uri] = PhoneItemState(trashed = false, size = it.size, modifiedAt = it.modifiedAt) }
        rows.mapNotNull { it.remotePath }.filter { it !in nas.files }.forEach { nas.put(it, byteArrayOf(1)) }
    }

    private suspend fun runBatch(vararg ids: Int, max: Int = PhoneTrash.MAX_URIS_PER_REQUEST): BatchReport {
        val plan = (batchExecutor(max).decide(ids.map(::target)) as BatchDecision.Delete).plan
        return batchExecutor(max).executeBatch(plan, gate).also { assertEquals(0, gateActive) }
    }

    private fun failLockQueries() = db.openHelper.writableDatabase.execSQL("DROP TABLE locks")

    private fun failRowUpdates() = db.openHelper.writableDatabase.execSQL(
        "CREATE TRIGGER fail_updates BEFORE UPDATE ON backup_files BEGIN SELECT RAISE(ABORT, 'disk full'); END",
    )

    private fun BatchReport.fates() = this.phone.associate { it.key to (it.fate to it.note) }

    @Test
    fun `an update that starts while Android asks stops the later chunks and keeps every NAS file`() = runTest {
        onPhone(row(1), row(2, "/photo/b.jpg"))
        answer = { uris -> trashOnPhone(uris); gateOpen = false; true }

        val report = runBatch(1, 2, max = 1)

        assertEquals(listOf(listOf("content://media/1")), built)
        assertEquals(
            mapOf("media:1" to (PhoneFate.TRASHED to BatchNote.UPDATE_PENDING), "media:2" to (PhoneFate.NOT_RUN to BatchNote.UPDATE_PENDING)),
            report.fates(),
        )
        assertTrue(report.nas.none { it.deleted })
        assertTrue(path in nas.files && "/photo/b.jpg" in nas.files)
        assertFalse(report.complete)
    }

    @Test
    fun `an item locked or changed while an earlier chunk was asked is not asked and keeps its NAS file`() = runTest {
        onPhone(row(1), row(2, "/photo/b.jpg"), row(3, "/photo/c.jpg"))
        answer = { uris ->
            trashOnPhone(uris)
            db.locks().lock(LockEntity(LockScope.PHONE, "media:2"))
            phone["content://media/3"] = phone.getValue("content://media/3").copy(size = 999)
            true
        }

        val report = runBatch(1, 2, 3, max = 1)

        assertEquals(listOf(listOf("content://media/1")), built)
        assertEquals(
            mapOf(
                "media:1" to (PhoneFate.TRASHED to null), "media:2" to (PhoneFate.SKIPPED to BatchNote.LOCKED),
                "media:3" to (PhoneFate.SKIPPED to BatchNote.CHANGED),
            ),
            report.fates(),
        )
        assertEquals(
            listOf(
                NasFileReport(path, false, queued = true), NasFileReport("/photo/b.jpg", false, BatchNote.PHONE_NOT_TRASHED),
                NasFileReport("/photo/c.jpg", false, BatchNote.PHONE_NOT_TRASHED),
            ),
            report.nas,
        )
        assertTrue(path in nas.files && "/photo/b.jpg" in nas.files && "/photo/c.jpg" in nas.files)
        assertEquals(IntentState.WAITING, intentOn(path).state)
        assertEquals(IntentNote.PHONE_NOT_TRASHED, intentOn("/photo/b.jpg").note)
        assertFalse(report.complete)
    }

    @Test
    fun `a NAS file proven in the trash waits for the NAS even when its phone item leaves the trash later`() = runTest {
        onPhone(row(1), row(2, "/photo/b.jpg"))
        var requests = 0
        answer = { uris ->
            trashOnPhone(uris)
            // Restored from Android's trash while the second chunk was asked.
            if (++requests == 2) phone["content://media/1"] = phone.getValue("content://media/1").copy(trashed = false)
            true
        }

        val report = runBatch(1, 2, max = 1)

        // The NAS runner checks the phone again before the remove.
        assertEquals(listOf(NasFileReport(path, false, queued = true), NasFileReport("/photo/b.jpg", false, queued = true)), report.nas)
        assertTrue(path in nas.files && "/photo/b.jpg" in nas.files)
    }

    @Test
    fun `a mixed grouped delete trashes what is safe and queues only NAS files no other phone file still uses`() = runTest {
        onPhone(row(1), row(2, remotePath = null, status = BackupStatus.PENDING), row(3, "/photo/b.jpg"), row(4, "/photo/b.jpg"), row(5, "/photo/c.jpg"), row(6, "/photo/d.jpg"))
        db.files().upsert(listOf(row(9, "/photo/c.jpg")))
        db.locks().lock(LockEntity(LockScope.PHONE, "media:1"))

        val report = runBatch(1, 2, 3, 4, 5, 6)

        assertEquals(
            mapOf(
                "media:1" to (PhoneFate.SKIPPED to BatchNote.LOCKED),
                "media:2" to (PhoneFate.TRASHED to null), "media:3" to (PhoneFate.TRASHED to null), "media:4" to (PhoneFate.TRASHED to null),
                "media:5" to (PhoneFate.TRASHED to null), "media:6" to (PhoneFate.TRASHED to null),
            ),
            report.fates(),
        )
        assertEquals(listOf(NasFileReport("/photo/b.jpg", false, queued = true), NasFileReport("/photo/d.jpg", false, queued = true)), report.nas)
        assertEquals(setOf(path, "/photo/b.jpg", "/photo/c.jpg", "/photo/d.jpg"), nas.files.keys.filterNot { "@eaDir" in it }.toSet())
        assertEquals(setOf("/photo/b.jpg", "/photo/d.jpg"), intents().filter { it.state == IntentState.WAITING }.map { it.nasPath }.toSet())
        assertEquals(1, trashed.size)
        assertEquals(BackupStatus.DONE, db.files().get("media:9")!!.status)
    }

    @Test
    fun `a NAS file shared by three phone files stays when one of them is locked`() = runTest {
        onPhone(row(1), row(2), row(3))
        db.locks().lock(LockEntity(LockScope.PHONE, "media:1"))

        val report = runBatch(1, 2, 3)

        assertEquals(listOf(listOf("content://media/2", "content://media/3")), trashed)
        assertEquals(PhoneFate.TRASHED, report.fates()["media:3"]!!.first)
        assertTrue(path in nas.files)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `a declined later request leaves an honest partial result and keeps the NAS file the declined item still uses`() = runTest {
        onPhone(row(1), row(2), row(3, "/photo/b.jpg"))
        var requests = 0
        answer = { uris -> if (++requests == 1) { trashOnPhone(uris); true } else false }

        val report = runBatch(1, 2, 3, max = 1)

        assertEquals(
            mapOf("media:1" to (PhoneFate.TRASHED to null), "media:2" to (PhoneFate.DECLINED to null), "media:3" to (PhoneFate.NOT_RUN to null)),
            report.fates(),
        )
        assertEquals(listOf(NasFileReport(path, false, BatchNote.PHONE_NOT_TRASHED), NasFileReport("/photo/b.jpg", false, BatchNote.PHONE_NOT_TRASHED)), report.nas)
        assertTrue(path in nas.files && "/photo/b.jpg" in nas.files)
        assertEquals(BackupStatus.DONE, db.files().get("media:2")!!.status)
        // Its content is still on the phone in media:2, so the trashed file's row is forgotten.
        assertNull(db.files().get("media:1"))
        assertFalse(report.complete)
    }

    @Test
    fun `a confirmed request is no proof - items not actually in the trash keep their NAS file`() = runTest {
        onPhone(row(1), row(2, "/photo/b.jpg"))
        answer = { uris -> phone.remove(uris.last()); true }

        val report = runBatch(1, 2)

        assertEquals(mapOf("media:1" to (PhoneFate.UNCONFIRMED to null), "media:2" to (PhoneFate.UNCONFIRMED to BatchNote.GONE)), report.fates())
        assertTrue(report.nas.none { it.deleted })
        assertTrue(path in nas.files && "/photo/b.jpg" in nas.files)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertTrue(report.results.isEmpty())
    }

    @Test
    fun `a phone file that changed before it reached the trash keeps its NAS file`() = runTest {
        onPhone(row(1))
        answer = { uris -> phone[uris.single()] = PhoneItemState(trashed = true, size = 2, modifiedAt = 1); true }

        val report = runBatch(1)

        assertEquals(PhoneFate.TRASHED to BatchNote.CHANGED, report.fates()["media:1"])
        assertEquals(listOf(NasFileReport(path, false, BatchNote.CHANGED)), report.nas)
        assertTrue(path in nas.files)
    }

    @Test
    fun `a grouped delete in phone-if-on-NAS mode keeps every NAS file`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1), row(2, "/photo/b.jpg"), row(3, "/photo/b.jpg"))

        val report = runBatch(1, 2, 3)

        assertEquals(3, report.count(PhoneFate.TRASHED))
        assertTrue(report.nas.isEmpty())
        assertTrue(path in nas.files && "/photo/b.jpg" in nas.files)
    }

    /** The user edits the phone file in place; no scan has seen it yet. */
    private fun edit(id: Int) {
        phone["content://media/$id"] = phone.getValue("content://media/$id").copy(size = 999, modifiedAt = 5_000)
    }

    private suspend fun swipe(id: Int, choice: PhoneChoice? = null, shownOnNas: Boolean = false, beforeRun: suspend () -> Unit = {}): DeleteOutcome {
        val ex = batchExecutor(single = true)
        val plan = (ex.decide(DeleteTarget.Phone(target(id), choice, shownOnNas)) as DeleteDecision.Delete).plan
        beforeRun()
        return ex.execute(plan)
    }

    private fun assertKeptUnproven(outcome: DeleteOutcome, note: BatchNote? = null) {
        outcome as DeleteOutcome.Failed
        assertFalse(outcome.phoneTrashed)
        val why = (outcome.cause as BackupUnproven).note
        assertTrue("$why", if (note != null) why == note else why == BatchNote.CHANGED || why == BatchNote.NOT_BACKED_UP)
        assertTrue(built.isEmpty() && trashed.isEmpty())
        assertTrue(phone.values.none { it.trashed })
        assertTrue(path in nas.files)
    }

    private fun assertTrashedWithoutBackup(outcome: DeleteOutcome) {
        outcome as DeleteOutcome.Failed
        assertTrue(outcome.phoneTrashed)
        assertTrue(outcome.cause is TrashedWithoutBackup)
    }

    @Test
    fun `regression - a photo edited after its backup stays on the phone in phone-if-on-NAS mode`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        edit(1)

        assertKeptUnproven(swipe(1))
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `regression - a grouped delete in phone-if-on-NAS mode keeps only the photo edited after its backup and tells it`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1), row(2, "/photo/b.jpg").copy(sha256 = "sha2"), row(3, "/photo/c.jpg").copy(sha256 = "sha3"))
        edit(2)

        val report = runBatch(1, 2, 3)

        assertEquals(
            mapOf("media:1" to (PhoneFate.TRASHED to null), "media:2" to (PhoneFate.SKIPPED to BatchNote.CHANGED), "media:3" to (PhoneFate.TRASHED to null)),
            report.fates(),
        )
        assertEquals(listOf(listOf("content://media/1", "content://media/3")), built)
        assertFalse(report.complete)
        assertTrue(path in nas.files && "/photo/b.jpg" in nas.files && "/photo/c.jpg" in nas.files)
        assertEquals(BackupStatus.DONE, db.files().get("media:2")!!.status)
    }

    @Test
    fun `an unchanged photo is deleted in phone-if-on-NAS mode without a second notice and keeps its evidence`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        val ex = batchExecutor(single = true)
        val plan = (ex.decide(DeleteTarget.Phone(target(1))) as DeleteDecision.Delete).plan
        assertTrue(plan.requireBackup)
        val outcomes = mutableListOf<DeleteOutcome>()
        val controller = DeletionController(backgroundScope, { p -> ex.execute(p).also { outcomes += it } }, visible = MutableStateFlow(true), phoneState = { emptyMap() }, undoMillis = 0)
        val notices = mutableListOf<DeletionNotice>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.notices.toList(notices) }

        val ticket = controller.schedule(plan)
        controller.hidden.first { it.isEmpty() }

        assertEquals(listOf<DeleteOutcome>(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false)), outcomes)
        assertEquals(listOf<DeletionNotice>(DeletionNotice.Scheduled(ticket, plan)), notices)
        val evidence = db.files().get("media:1")!!
        assertEquals(BackupStatus.PHONE_GONE to DELETED_IN_APP, evidence.status to evidence.lastError)
        assertTrue(path in nas.files)
        assertTrue(claims.isEmpty)
    }

    @Test
    fun `a photo whose backup row changed during the undo time stays on the phone`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        val changed = listOf(
            row(1, status = BackupStatus.PENDING), row(1, status = BackupStatus.NAS_GONE), row(1, remotePath = null), row(1).copy(sha256 = null),
            row(1).copy(uri = "content://media/9"),
        )
        changed.forEach { now ->
            db.files().upsert(listOf(row(1)))
            assertKeptUnproven(swipe(1) { db.files().upsert(listOf(now)) })
            assertEquals(now, db.files().get("media:1"))
        }
        db.files().upsert(listOf(row(1)))
        assertKeptUnproven(swipe(1) { db.files().delete(listOf("media:1")) })
    }

    @Test
    fun `a photo or row that changes between the first check and Android's request stays on the phone`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        // The second read is the check right before the request.
        beforePhoneRead = { read -> if (read == 2) edit(1) }
        assertKeptUnproven(swipe(1))

        onPhone(row(1))
        phoneReads = 0
        beforePhoneRead = { read -> if (read == 2) db.files().upsert(listOf(row(1, status = BackupStatus.PENDING))) }
        assertKeptUnproven(swipe(1))
    }

    @Test
    fun `other modes and an answer to a question that showed no backup still delete an edited photo`() = runTest {
        val done = DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false)
        mode = PhoneDeleteMode.PHONE_ONLY
        onPhone(row(1))
        edit(1)
        assertEquals(done, swipe(1))

        mode = PhoneDeleteMode.ASK
        onPhone(row(2, remotePath = null, status = BackupStatus.PENDING))
        edit(2)
        assertEquals(true, (batchExecutor().decide(DeleteTarget.Phone(target(2))) as DeleteDecision.NeedsChoice).notOnNas)
        assertEquals(done, swipe(2, PhoneChoice.PHONE_ONLY))

        // Another NAS file: the first one still has the evidence of the deleted photo.
        onPhone(row(3, "/photo/c.jpg"))
        edit(3)
        val both = swipe(3, PhoneChoice.PHONE_AND_NAS)
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.NOT_BACKED_UP), both)
        assertTrue("/photo/c.jpg" in nas.files)
    }

    @Test
    fun `phone only after a question that showed the photo on the NAS keeps it once it is edited or no longer backed up`() = runTest {
        mode = PhoneDeleteMode.ASK
        onPhone(row(1))
        assertEquals(false, (batchExecutor().decide(DeleteTarget.Phone(target(1))) as DeleteDecision.NeedsChoice).notOnNas)
        assertKeptUnproven(swipe(1, PhoneChoice.PHONE_ONLY, shownOnNas = true) { db.files().upsert(listOf(row(1, status = BackupStatus.PENDING))) })
        // Already changed when the answer is decided.
        assertEquals(DeleteDecision.NotOnNas, batchExecutor().decide(DeleteTarget.Phone(target(1), PhoneChoice.PHONE_ONLY, shownOnNas = true)))

        db.files().upsert(listOf(row(1)))
        edit(1)
        assertKeptUnproven(swipe(1, PhoneChoice.PHONE_ONLY, shownOnNas = true))
    }

    @Test
    fun `phone only for a group keeps edited and no longer backed up photos, but not the one shown as not on the NAS`() = runTest {
        mode = PhoneDeleteMode.ASK
        onPhone(
            row(1).copy(sha256 = "s1"), row(2, "/photo/b.jpg").copy(sha256 = "s2"), row(3, "/photo/c.jpg").copy(sha256 = "s3"),
            row(4, remotePath = null, status = BackupStatus.PENDING).copy(sha256 = null),
        )
        val ex = batchExecutor()
        val targets = (1..4).map(::target)
        val question = ex.decide(targets) as BatchDecision.NeedsChoice
        db.files().upsert(listOf(row(3, "/photo/c.jpg", status = BackupStatus.NAS_GONE)))
        edit(2)
        edit(4)
        val plan = (ex.decide(targets, PhoneChoice.PHONE_ONLY, question.shownOnNas) as BatchDecision.Delete).plan

        val report = ex.executeBatch(plan, gate)

        assertEquals(
            mapOf(
                "media:3" to (PhoneFate.SKIPPED to BatchNote.NOT_ON_NAS), "media:1" to (PhoneFate.TRASHED to null),
                "media:2" to (PhoneFate.SKIPPED to BatchNote.CHANGED), "media:4" to (PhoneFate.TRASHED to null),
            ),
            report.fates(),
        )
        assertFalse(report.complete)
    }

    @Test
    fun `a photo edited while Android asks is reported as in the trash without a backup`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        answer = { uris -> edit(1); trashOnPhone(uris); true }

        assertTrashedWithoutBackup(swipe(1))
        assertEquals(row(1), db.files().get("media:1"))

        onPhone(row(1))
        val report = runBatch(1)
        assertEquals(PhoneFate.TRASHED to BatchNote.CHANGED, report.fates()["media:1"])
        assertTrashedWithoutBackup(report.results.single().outcome)
        assertFalse(report.complete)
    }

    @Test
    fun `a NAS copy found missing while Android asks is reported and its row stays as evidence`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        val other = row(2, "/photo/b.jpg").copy(sha256 = "sha2")
        onPhone(row(1), other)
        val gone = row(1, status = BackupStatus.NAS_GONE)
        answer = { uris -> trashOnPhone(uris); db.files().upsert(listOf(gone)); true }

        assertTrashedWithoutBackup(swipe(1))
        assertEquals(gone, db.files().get("media:1"))

        onPhone(row(1))
        val report = runBatch(1, 2)
        assertEquals(mapOf("media:1" to (PhoneFate.TRASHED to BatchNote.NOT_BACKED_UP), "media:2" to (PhoneFate.TRASHED to null)), report.fates())
        assertEquals(gone, db.files().get("media:1"))
        assertEquals(DELETED_IN_APP, db.files().get("media:2")!!.lastError)
        assertFalse(report.complete)
    }

    @Test
    fun `a scan that marks the photo as removed while Android asks does not make its delete look unsafe`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        answer = { uris -> trashOnPhone(uris); db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE))); true }

        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), swipe(1))
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)
    }

    @Test
    fun `a photo whose backup cannot be checked after Android's answer is never reported as done`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        answer = { uris -> trashOnPhone(uris); failRowUpdates(); true }

        assertTrashedWithoutBackup(swipe(1))
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
    }

    /** The user sets another NAS folder; the backup of the photos stays in the old one. */
    private fun changeFolder(dir: String = "/other") {
        settings = settings.copy(photoBaseDir = dir)
    }

    @Test
    fun `regression - a photo backed up to an earlier NAS folder is not deleted in phone-if-on-NAS mode`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1), row(2, "/photoB/b.jpg").copy(sha256 = "sha2"))
        // "/photo" is not in "/photoB".
        changeFolder("/photoB")

        assertEquals(DeleteDecision.NotOnNas, batchExecutor(single = true).decide(DeleteTarget.Phone(target(1))))
        val report = runBatch(1, 2)

        assertEquals(mapOf("media:1" to (PhoneFate.SKIPPED to BatchNote.NOT_ON_NAS), "media:2" to (PhoneFate.TRASHED to null)), report.fates())
        assertEquals(listOf(listOf("content://media/2")), built)
        assertEquals(row(1), db.files().get("media:1"))
    }

    @Test
    fun `regression - a question shows a photo in an earlier NAS folder as not on the NAS and never offers its NAS copy`() = runTest {
        mode = PhoneDeleteMode.ASK
        onPhone(row(1))
        changeFolder()
        assertEquals(
            DeleteDecision.NeedsChoice(notOnNas = true, nasKeep = NasKeepReason.NOT_BACKED_UP),
            batchExecutor().decide(DeleteTarget.Phone(target(1))),
        )
        assertTrue((batchExecutor().decide(listOf(target(1))) as BatchDecision.NeedsChoice).shownOnNas.isEmpty())

        assertEquals(
            DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.NOT_BACKED_UP),
            swipe(1, PhoneChoice.PHONE_AND_NAS),
        )
        assertTrue(path in nas.files && intents().isEmpty())
    }

    @Test
    fun `regression - a NAS folder changed during the undo time or right before Android asks keeps the photo`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        assertKeptUnproven(swipe(1) { changeFolder() }, BatchNote.NOT_BACKED_UP)

        changeFolder("/photo")
        phoneReads = 0
        // The second read is the check right before the request.
        beforePhoneRead = { read -> if (read == 2) changeFolder() }
        assertKeptUnproven(swipe(1), BatchNote.NOT_BACKED_UP)
        assertTrue(claims.isEmpty)
    }

    @Test
    fun `regression - a NAS folder changed during the undo time keeps the NAS copy of a delete from both`() = runTest {
        onPhone(row(1), row(2, "/photo/b.jpg").copy(sha256 = "sha2"))
        val kept = DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.NOT_BACKED_UP)
        val plan = (batchExecutor().decide(listOf(target(2))) as BatchDecision.Delete).plan

        assertEquals(kept, swipe(1) { changeFolder() })
        val report = batchExecutor().executeBatch(plan, gate)

        assertEquals(listOf(NasFileReport("/photo/b.jpg", false, BatchNote.NOT_BACKED_UP)), report.nas)
        assertTrue(path in nas.files && "/photo/b.jpg" in nas.files && intents().isEmpty())
    }

    @Test
    fun `regression - a NAS folder changed while Android asks is reported as in the trash without a backup`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        answer = { uris -> trashOnPhone(uris); changeFolder(); true }

        assertTrashedWithoutBackup(swipe(1))
        assertEquals(row(1), db.files().get("media:1"))

        changeFolder("/photo")
        onPhone(row(1))
        val report = runBatch(1)
        assertEquals(PhoneFate.TRASHED to BatchNote.NOT_BACKED_UP, report.fates()["media:1"])
        assertTrashedWithoutBackup(report.results.single().outcome)
        assertTrue(path in nas.files)
    }

    @Test
    fun `regression - a NAS folder changed while Android asks ends the queued delete of the NAS copy and tells it is kept`() = runTest {
        onPhone(row(1), row(2, "/photo/b.jpg").copy(sha256 = "sha2"))
        answer = { uris -> trashOnPhone(uris); changeFolder(); true }

        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = NasKeepReason.NOT_BACKED_UP), swipe(1))
        assertEquals(IntentState.CANCELLED, intentOn(path).state)

        changeFolder("/photo")
        val report = runBatch(2)
        assertEquals(listOf(NasFileReport("/photo/b.jpg", false, BatchNote.NOT_BACKED_UP)), report.nas)
        assertEquals(IntentState.CANCELLED, intentOn("/photo/b.jpg").state)
        assertTrue(path in nas.files && "/photo/b.jpg" in nas.files)
    }

    @Test
    fun `regression - the same content backed up only to an earlier NAS folder does not prove a backup after Android's answer`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        for ((other, safe) in listOf("/photo/other.jpg" to true, "/old/other.jpg" to false)) {
            db.files().delete(listOf("media:2"))
            onPhone(row(1))
            answer = { uris -> trashOnPhone(uris); db.files().delete(listOf("media:1")); db.files().upsert(listOf(row(2, other))); true }
            val outcome = swipe(1)
            if (safe) assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), outcome) else assertTrashedWithoutBackup(outcome)
        }
    }

    private val nasPlan = DeletePlan(nasPath = path, keptOnPhone = setOf("media:1"))

    private fun assertNasKept(outcome: DeleteOutcome, phoneCopyGone: Boolean) {
        assertEquals(phoneCopyGone, ((outcome as DeleteOutcome.Failed).cause as NasDeleteRefused).phoneCopyGone)
        assertFalse(outcome.phoneTrashed)
        assertTrue(path in nas.files)
    }

    @Test
    fun `phone-if-on-NAS mode deletes a photo while a backup holds the NAS lock`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1), row(2, "/photo/b.jpg").copy(sha256 = "sha2"))
        nasLock.withLock {
            assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), swipe(1))
            assertTrue(runBatch(2).complete)
        }
        assertTrue(claims.isEmpty)
    }

    @Test
    fun `a photo stays on the phone while its NAS copy is being deleted`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        var checked = false
        duringNasDelete = {
            assertKeptUnproven(swipe(1), BatchNote.NAS_DELETING)
            val report = runBatch(1)
            assertEquals(PhoneFate.SKIPPED to BatchNote.NAS_DELETING, report.fates()["media:1"])
            assertFalse(report.complete)
            checked = true
        }

        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), batchExecutor(single = true).execute(nasPlan))

        assertTrue(checked)
        assertTrue(claims.isEmpty)
        assertFalse(phone.getValue("content://media/1").trashed)
    }

    @Test
    fun `a NAS copy stays while a phone delete that needs it waits for Android, also after the app moved it`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        val moved = "/photo/App/2026/12/a.jpg"
        onPhone(row(1))
        answer = { uris ->
            assertNasKept(batchExecutor(single = true).execute(nasPlan), phoneCopyGone = false)
            // Its path is free, but the row that uses it is claimed.
            nas.put(moved, byteArrayOf(1))
            db.files().moveRemotePath(path, moved)
            assertNasKept(batchExecutor(single = true).execute(DeletePlan(nasPath = moved)), phoneCopyGone = false)
            assertTrue(moved in nas.files)
            trashOnPhone(uris)
            true
        }

        // The app moved the NAS copy itself: still the same backup.
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), swipe(1))
        assertEquals(moved to DELETED_IN_APP, db.files().get("media:1")!!.let { it.remotePath to it.lastError })
        assertTrue(claims.isEmpty)
    }

    @Test
    fun `a keep-on-phone NAS delete that waited for a backup keeps the NAS copy once the phone copy is gone`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        val ex = batchExecutor(single = true)
        val plan = (ex.decide(DeleteTarget.Nas(path, PhoneCopyChoice.KEEP_BACK_UP_AGAIN)) as DeleteDecision.Delete).plan
        assertEquals(nasPlan, plan)
        nasLock.lock()
        val waiting = async { ex.execute(plan) }
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), swipe(1))
        assertFalse(waiting.isCompleted)
        nasLock.unlock()

        assertNasKept(waiting.await(), phoneCopyGone = true)
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
        assertTrue(claims.isEmpty)
        // Chosen after the phone copy went: nothing is planned at all.
        assertEquals(DeleteDecision.PhoneCopiesGone, ex.decide(DeleteTarget.Nas(path, PhoneCopyChoice.KEEP_EXCLUDED)))
    }

    @Test
    fun `claims are free after an error, a decline and a cancellation of a phone delete`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1), row(2, "/photo/b.jpg").copy(sha256 = "sha2"))
        var held = 0
        answer = { held += if (claims.isEmpty) 0 else 1; false }
        assertEquals(DeleteOutcome.Cancelled, swipe(1))
        answer = { held += if (claims.isEmpty) 0 else 1; throw IllegalStateException("no dialog") }
        assertTrue(swipe(1) is DeleteOutcome.Failed)
        assertEquals(2, held)
        assertTrue(claims.isEmpty)

        // The request cannot be built.
        failRequest = true
        assertTrue(swipe(1) is DeleteOutcome.Failed)
        assertTrue(claims.isEmpty)
        failRequest = false

        answer = { throw CancellationException("process died") }
        try {
            runBatch(1, 2, max = 1)
            fail("The delete must stop with the process")
        } catch (_: CancellationException) {
        }
        assertTrue(claims.isEmpty)

        // The check of the second item fails after the first one was claimed.
        db.openHelper.writableDatabase.execSQL("DROP TABLE nas_delete_intents")
        assertEquals(setOf(BatchNote.FAILED), runBatch(1, 2).phone.map { it.note }.toSet())
        assertTrue(claims.isEmpty)
    }

    @Test
    fun `claims are free after a refused, failed and cancelled NAS delete`() = runTest {
        onPhone(row(1))
        duringNasDelete = { throw CancellationException("process died") }
        try {
            batchExecutor(single = true).execute(nasPlan)
            fail("The delete must stop with the process")
        } catch (_: CancellationException) {
        }
        assertTrue(claims.isEmpty)
        assertFalse(nasLock.isLocked)

        duringNasDelete = { throw RemoteFsException("connection dropped") }
        assertTrue(batchExecutor(single = true).execute(nasPlan) is DeleteOutcome.Failed)
        assertTrue(claims.isEmpty)
        // Nothing was sent: its backup stands.
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `a NAS delete without any answer from the NAS leaves no row that proves a backup`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(
            row(1), row(2), row(3, status = BackupStatus.PHONE_GONE), row(4, status = BackupStatus.PHONE_GONE).copy(lastError = DELETED_IN_APP),
            row(5, "/photo/b.jpg").copy(sha256 = "sha2"),
        )
        // The file is removed, then the connection is gone for good.
        afterNasDelete = { nas.failConnects = 1; throw RemoteFsException("connection dropped") }

        val outcome = batchExecutor(single = true).execute(nasPlan) as DeleteOutcome.Failed

        assertTrue("${outcome.cause}", outcome.cause is NasDeleteUnknown)
        assertEquals(
            listOf(
                BackupStatus.NAS_GONE to GONE_ACKNOWLEDGED, BackupStatus.NAS_GONE to GONE_ACKNOWLEDGED,
                BackupStatus.BOTH_GONE to GONE_ACKNOWLEDGED, BackupStatus.BOTH_GONE to DELETED_IN_APP, BackupStatus.DONE to null,
            ),
            (1..5).map { id -> db.files().get("media:$id")!!.let { it.status to it.lastError } },
        )
        assertEquals(DeleteDecision.NotOnNas, batchExecutor().decide(DeleteTarget.Phone(target(1))))
        assertTrue(claims.isEmpty)
    }

    @Test
    fun `a NAS delete that failed before its remove keeps every row, one without an answer takes their proof`() = runTest {
        onPhone(row(1), row(2, status = BackupStatus.PHONE_GONE))
        fun assertKept(outcome: DeleteOutcome, unknownFirst: Boolean) {
            val cause = (outcome as DeleteOutcome.Failed).cause
            assertEquals("$cause", unknownFirst, cause is RemoveResultUnknown)
            assertTrue(path in nas.files)
        }
        suspend fun states() = listOf(1, 2).map { db.files().get("media:$it")!!.status }
        val before = listOf(BackupStatus.DONE, BackupStatus.PHONE_GONE)

        // Offline: only the connect is tried, no question about the file follows.
        nas.failConnects = 1
        assertKept(batchExecutor(single = true).execute(nasPlan), unknownFirst = false)
        assertEquals(before, states())
        // The connection drops at the check before the remove, and the NAS stays away.
        beforeNasStat = { nas.failConnects = 1; throw RemoteFsException("connection dropped") }
        assertKept(batchExecutor(single = true).execute(nasPlan), unknownFirst = false)
        assertEquals(before, states())
        // Nothing was sent, so nothing is left to review.
        assertTrue(intents().isEmpty())
        beforeNasStat = {}
        nas.failConnects = 0
        // The remove got no answer, but the NAS still has the file.
        afterNasDelete = { nas.put(path, byteArrayOf(1)); throw RemoteFsException("connection dropped") }
        assertKept(batchExecutor(single = true).execute(nasPlan), unknownFirst = true)
        assertEquals(listOf(BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE), states())
        assertEquals(IntentState.NEEDS_REVIEW, intentOn(path).state)
        assertTrue(claims.isEmpty)
    }

    /** The user closes the request on [path] once that is allowed. */
    private suspend fun endRequest() {
        now += NasDeleteQueue.CLOSE_AFTER_MS
        assertEquals(CloseResult.CLOSED, queue.closeReview(intents().single { !it.state.terminal }.id, ReviewDecision.ACKNOWLEDGE))
    }

    private suspend fun assertPhoneStays(vararg ids: Int) {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        built.clear()
        trashed.clear()
        ids.forEach { id ->
            assertEquals("$id", BackupStatus.DONE, db.files().get("media:$id")!!.status)
            assertKeptUnproven(swipe(id), BatchNote.NAS_DELETE_OPEN)
            assertEquals(PhoneFate.SKIPPED to BatchNote.NAS_DELETE_OPEN, runBatch(id).fates()["media:$id"])
        }
    }

    @Test
    fun `regression - no record made after a remove without an answer proves a backup while the NAS may still finish it`() = runTest {
        val scanned = ScannedFile("media:4", "media", "content://media/4", "a.jpg", "DCIM/Camera/a.jpg", 1, 1, 1)
        onPhone(row(1), row(2), row(3, remotePath = null, status = BackupStatus.PENDING), row(4, remotePath = null, status = BackupStatus.PENDING), row(5))
        db.files().delete(listOf("media:4", "media:5"))
        // The answer is lost and the NAS did not remove the file yet.
        afterNasDelete = { nas.put(path, byteArrayOf(1)); throw RemoteFsException("timeout") }
        assertTrue(batchExecutor(single = true).execute(nasPlan) is DeleteOutcome.Failed)

        // A NAS check, an upload that finds the content on the NAS, "Search on phone" and a restore.
        NasVerifier(db.files(), { { nas.connect() } }).verify(settings)
        db.files().markDone("media:3", "sha1", path, 1)
        assertTrue(db.files().saveFound(scanned, "sha1", path))
        db.files().recordRestored(row(5))

        assertPhoneStays(1, 2, 3, 4, 5)

        // Closing it takes the proof from all of them; only a NAS check after that gives it back.
        endRequest()
        (1..5).forEach { assertEquals(BackupStatus.NAS_GONE, db.files().get("media:$it")!!.status) }
        NasVerifier(db.files(), { { nas.connect() } }).verify(settings)
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), swipe(1))
    }

    @Test
    fun `regression - a new photo uploaded to the path of a removed one never proves a backup of the removed one`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1), row(3, remotePath = null, status = BackupStatus.PENDING).copy(sha256 = null))
        // The NAS removed photo 1, but its answer is lost.
        afterNasDelete = { throw RemoteFsException("timeout") }
        assertTrue(batchExecutor(single = true).execute(nasPlan) is DeleteOutcome.Failed)
        assertFalse(path in nas.files)

        // Another photo with the same name, month and size goes to the free path.
        nas.put(path, byteArrayOf(3))
        db.files().markDone("media:3", "sha3", path, 1)
        endRequest()
        NasVerifier(db.files(), { { nas.connect() } }).verify(settings)

        assertEquals(BackupStatus.DONE, db.files().get("media:3")!!.status)
        assertEquals(BackupStatus.NAS_GONE to null, db.files().get("media:1")!!.let { it.status to it.sha256 })
        assertEquals(DeleteDecision.NotOnNas, batchExecutor(single = true).decide(DeleteTarget.Phone(target(1))))
        // Nor is photo 1 a phone copy of that NAS file.
        assertEquals(listOf(target(3)), batchExecutor(single = true).nasFacts(path).phoneCopies.map { it.target })
    }

    @Test
    fun `regression - a crash after the remove was sent never leaves proof of a backup`() = runTest {
        onPhone(row(1), row(2))
        // The process dies while the NAS has the remove: its request is on disk, its rows still say backed up.
        var atRemove: IntentState? = null
        afterNasDelete = { atRemove = runBlocking { intentOn(path).state } }
        failRowUpdates()
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER process_died BEFORE UPDATE ON nas_delete_intents BEGIN SELECT RAISE(ABORT, 'process died'); END",
        )
        assertTrue(batchExecutor(single = true).execute(nasPlan) is DeleteOutcome.Failed)
        assertEquals(IntentState.SENT, atRemove)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER process_died")
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_updates")
        nas.put(path, byteArrayOf(1))

        // A new process of the same installation.
        queue = newQueue(InstallIdentity(java.io.File(tmp.root, "install"), syncDir = {}))
        assertEquals(IntentState.SENT, intentOn(path).state)
        assertPhoneStays(1, 2)
        assertFalse(queue.recover())
        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.SENT_UNKNOWN, intentOn(path).let { it.state to it.note })
        assertPhoneStays(1, 2)
    }

    @Test
    fun `regression - no second remove is sent while an earlier delete of the NAS file is open`() = runTest {
        onPhone(row(1))
        afterNasDelete = { nas.put(path, byteArrayOf(1)); throw RemoteFsException("timeout") }
        batchExecutor(single = true).execute(nasPlan)
        assertEquals(1, removes)

        fun assertOpen(outcome: DeleteOutcome) = assertTrue("$outcome", (outcome as DeleteOutcome.Failed).cause is NasDeleteOpen)
        assertOpen(batchExecutor(single = true).execute(nasPlan))
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        assertOpen(executor().execute(DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0))))
        // Also when the earlier one is only seen at the last moment.
        val late = queue.directDelete(path, AfterNasDelete.BACK_UP_AGAIN, null)
        assertTrue(runCatching { queue.markDirectSent(late) }.exceptionOrNull() is NasDeleteOpen)
        assertEquals(1, removes)
        assertEquals(1, intents().size)
        assertTrue(claims.isEmpty)
    }

    @Test
    fun `a remove the NAS refused keeps the backup and leaves nothing to review`() = runTest {
        onPhone(row(1))
        refuseRemove = true
        val direct = batchExecutor(single = true).execute(nasPlan) as DeleteOutcome.Failed
        assertTrue("${direct.cause}", direct.cause is RemoveRefusedException)
        assertEquals(IntentState.KEPT, intentOn(path).state)
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), swipe(1))

        val sole = executor().execute(DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0))) as DeleteOutcome.Failed
        assertTrue("${sole.cause}", sole.cause is RemoveRefusedException)
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
        assertTrue(intents().all { it.state == IntentState.KEPT })
        assertTrue(path in nas.files)
    }

    @Test
    fun `regression - a remove that cannot be recorded first is not sent`() = runTest {
        onPhone(row(1))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_intents BEFORE INSERT ON nas_delete_intents BEGIN SELECT RAISE(ABORT, 'disk full'); END",
        )
        assertTrue(batchExecutor(single = true).execute(nasPlan) is DeleteOutcome.Failed)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        assertTrue(executor().execute(DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0))) is DeleteOutcome.Failed)

        assertEquals(0, removes)
        assertTrue(path in nas.files)
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `a normal NAS delete ends its request, also for a file without a backup record`() = runTest {
        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), executor().execute(DeletePlan(nasPath = path)))
        assertEquals(IntentState.DONE to null, intentOn(path).let { it.state to it.note })
        assertFalse(queue.openOn(path))
        assertFalse(queue.recover())
        // Already gone: nothing is sent, so there is no new request.
        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), executor().execute(DeletePlan(nasPath = path)))
        assertEquals(1, intents().size)
        assertEquals(1, removes)
    }

    @Test
    fun `a NAS delete once started is finished and recorded when its caller is cancelled`() = runTest {
        onPhone(row(1))
        val started = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        duringNasDelete = { started.complete(Unit); go.await() }
        afterNasDelete = { nas.failConnects = 1; throw RemoteFsException("connection dropped") }
        val delete = launch { batchExecutor(single = true).execute(nasPlan) }
        started.await()
        delete.cancel()
        assertTrue(nasLock.isLocked)
        go.complete(Unit)
        delete.join()

        assertFalse(path in nas.files)
        assertEquals(BackupStatus.NAS_GONE, db.files().get("media:1")!!.status)
        assertTrue(claims.isEmpty)
        assertFalse(nasLock.isLocked)
    }

    @Test
    fun `a NAS file locked while its delete waited for a backup is kept`() = runTest {
        onPhone(row(1))
        nasLock.lock()
        val asked = CompletableDeferred<Unit>()
        val signalling = object : Mutex by nasLock {
            override suspend fun lock(owner: Any?) {
                asked.complete(Unit)
                nasLock.lock(owner)
            }
        }
        val waiting = async(UnconfinedTestDispatcher(testScheduler)) { batchExecutor(single = true, nasLock = signalling).execute(nasPlan) }
        // Its first lock check is done once it asks for the NAS lock.
        asked.await()
        db.locks().lock(LockEntity(LockScope.NAS, path))
        assertFalse(waiting.isCompleted)
        nasLock.unlock()

        assertEquals(DeleteOutcome.Locked, waiting.await())
        assertTrue(path in nas.files)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertTrue(claims.isEmpty)
    }

    @Test
    fun `a confirmed NAS delete that cannot be recorded is reported as such`() = runTest {
        onPhone(row(1))
        duringNasDelete = { failRowUpdates() }

        val outcome = batchExecutor(single = true).execute(nasPlan) as DeleteOutcome.Failed

        assertTrue("${outcome.cause}", outcome.cause is NasCopyUnrecorded)
        assertFalse(path in nas.files)
        assertTrue(claims.isEmpty)
        // Its row still says backed up, but the open request takes that away.
        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.ACK_UNRECORDED, intentOn(path).let { it.state to it.note })
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        assertEquals(PhoneFate.SKIPPED to BatchNote.NAS_DELETE_OPEN, runBatch(1).fates()["media:1"])
    }

    @Test
    fun `regression - a photo taken back from the trash stays after the user closed the sent request for its NAS copy`() = runTest {
        onPhone(row(1))
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasQueued = true), swipe(1))
        built.clear()
        trashed.clear()
        // The remove went out and got no answer.
        db.openHelper.writableDatabase.execSQL("UPDATE nas_delete_intents SET state = 'NEEDS_REVIEW', note = 'SENT_UNKNOWN', sent_at = 1")
        phone["content://media/1"] = phone.getValue("content://media/1").copy(trashed = false)
        db.files().applyScan("media", listOf(ScannedFile("media:1", "media", "content://media/1", "a.jpg", "DCIM/Camera/a.jpg", 1, 1, 1))) { true }
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS

        // Closed in the undo time of the delete, and before a new one.
        assertKeptUnproven(swipe(1) {
            now += NasDeleteQueue.CLOSE_AFTER_MS
            assertEquals(CloseResult.CLOSED, queue.closeReview(intentOn(path).id, ReviewDecision.ACKNOWLEDGE))
        }, BatchNote.NOT_BACKED_UP)
        assertEquals(DeleteDecision.NotOnNas, batchExecutor(single = true).decide(DeleteTarget.Phone(target(1))))
        assertEquals(BackupStatus.NAS_GONE to GONE_ACKNOWLEDGED, db.files().get("media:1")!!.let { it.status to it.lastError })
    }

    @Test
    fun `regression - a photo taken back from the trash stays while the old request to delete its NAS copy is open`() = runTest {
        onPhone(row(1))
        // From both while the NAS is offline: the NAS file waits.
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasQueued = true), swipe(1))
        built.clear()
        trashed.clear()
        // Taken back from Android's trash and seen by a scan.
        phone["content://media/1"] = phone.getValue("content://media/1").copy(trashed = false)
        db.files().applyScan("media", listOf(ScannedFile("media:1", "media", "content://media/1", "a.jpg", "DCIM/Camera/a.jpg", 1, 1, 1))) { true }
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)

        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        assertKeptUnproven(swipe(1), BatchNote.NAS_DELETE_OPEN)
        assertEquals(PhoneFate.SKIPPED to BatchNote.NAS_DELETE_OPEN, runBatch(1).fates()["media:1"])

        // The NAS is back: the old request does not remove the copy.
        val runner = NasDeleteRunner(
            queue, identity, settings = { settings }, connect = { nas.connect() }, forget = batchExecutor()::forgetSent, gate = { AutoCloseable {} },
            runLock = null, mediaScanLock = scanLock, nasLock = nasLock, phoneStates = { uris -> phone.filterKeys { it in uris } },
        )
        runner.run()
        assertTrue(path in nas.files)
        assertFalse(intentOn(path).sent)
        assertTrue(claims.isEmpty)
    }

    @Test
    fun `regression - a single delete that MediaStore does not confirm is reported as unknown`() = runTest {
        fun assertUnknown(outcome: DeleteOutcome) {
            assertTrue((outcome as DeleteOutcome.Failed).cause is TrashUnknown)
            assertFalse(outcome.phoneTrashed)
        }
        for (deleteMode in listOf(PhoneDeleteMode.PHONE_IF_ON_NAS, PhoneDeleteMode.PHONE_AND_NAS)) {
            mode = deleteMode
            for (ok in listOf(true, false)) {
                onPhone(row(1))
                // MediaStore leaves out an item it cannot read.
                answer = { uris -> uris.forEach(phone::remove); ok }
                assertUnknown(swipe(1))
            }
            onPhone(row(1))
            phoneReads = 0
            answer = { uris -> trashOnPhone(uris); true }
            beforePhoneRead = { read -> if (read == 3) throw IllegalStateException("MediaStore is gone") }
            assertUnknown(swipe(1))
            beforePhoneRead = {}
            // Confirmed, but not in the trash.
            onPhone(row(1))
            queue.intents.first().forEach { queue.cancel(it.id) }
            answer = { true }
            assertUnknown(swipe(1))
        }
        assertTrue(path in nas.files)
    }

    @Test
    fun `a photo whose row was resolved by a duplicate while Android asks still counts as backed up`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1), row(2))
        answer = { uris -> trashOnPhone(uris); db.files().delete(listOf("media:1")); true }
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), swipe(1))

        // No other file has this content on the NAS.
        db.files().upsert(listOf(row(2, status = BackupStatus.NAS_GONE)))
        onPhone(row(1))
        assertTrashedWithoutBackup(swipe(1))
    }

    @Test
    fun `phone-if-on-NAS mode deletes nothing when MediaStore cannot be read, and a decline stays cancelled`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        onPhone(row(1))
        for (failing in 1..2) {
            phoneReads = 0
            beforePhoneRead = { read -> if (read == failing) throw IllegalStateException("MediaStore is gone") }
            assertFalse((swipe(1) as DeleteOutcome.Failed).phoneTrashed)
            assertTrue(built.isEmpty())
        }

        beforePhoneRead = {}
        answer = { false }
        assertEquals(DeleteOutcome.Cancelled, swipe(1))
        assertEquals(row(1), db.files().get("media:1"))
    }

    @Test
    fun `an abandoned confirmation frees the gate, and a closed gate deletes nothing`() = runTest {
        onPhone(row(1))
        answer = { false }
        assertEquals(PhoneFate.DECLINED, runBatch(1).fates()["media:1"]!!.first)
        assertEquals(0, gateActive)

        gateOpen = false
        trashed.clear()
        assertEquals(PhoneFate.NOT_RUN to BatchNote.UPDATE_PENDING, runBatch(1).fates()["media:1"])
        assertTrue(trashed.isEmpty())
        assertTrue(path in nas.files)
    }

    @Test
    fun `a NAS file asked for in two requests stays armed when the second answer is lost, and a repeated first answer proves nothing`() = runTest {
        onPhone(row(1), row(2))
        var requests = 0
        answer = { uris ->
            if (++requests == 1) {
                trashOnPhone(uris)
                true
            } else {
                // The process dies while Android shows the second request.
                throw CancellationException("process died")
            }
        }

        try {
            runBatch(1, 2, max = 1)
            fail("The delete must stop with the process")
        } catch (_: CancellationException) {
        }

        assertEquals(IntentState.ARMED, intentOn(path).state)
        val (first, second) = requestIds
        // Also with the second item in the trash, the first request's answer again never proves it.
        val states = mapOf(
            "content://media/1" to phone.getValue("content://media/1"),
            "content://media/2" to phone.getValue("content://media/2").copy(trashed = true),
        )
        queue.onTrashResult(first, ok = true, states = states)
        assertEquals(IntentState.ARMED, intentOn(path).state)
        assertTrue(queue.runnable().isEmpty())

        // Android's actual decline of the second request ends it for good.
        queue.onTrashResult(second, ok = false, states = states)
        assertEquals(IntentState.CANCELLED, intentOn(path).state)
        assertEquals(IntentNote.DECLINED, intentOn(path).note)
        assertTrue(path in nas.files)
    }

    @Test
    fun `a database error after a trash request keeps the confirmed trash, asks no more and deletes no NAS file`() = runTest {
        onPhone(row(1), row(2, "/photo/b.jpg"), row(3, "/photo/c.jpg"))
        var requests = 0
        answer = { uris ->
            trashOnPhone(uris)
            if (++requests == 2) {
                failRowUpdates()
                failLockQueries()
            }
            true
        }

        val report = runBatch(1, 2, 3, max = 1)

        assertEquals(
            mapOf(
                "media:1" to (PhoneFate.TRASHED to null), "media:2" to (PhoneFate.TRASHED to BatchNote.RECORD_FAILED),
                "media:3" to (PhoneFate.NOT_RUN to BatchNote.RECORD_FAILED),
            ),
            report.fates(),
        )
        assertEquals(2, trashed.size)
        assertTrue(report.nas.none { it.deleted })
        assertTrue(path in nas.files && "/photo/b.jpg" in nas.files && "/photo/c.jpg" in nas.files)
        assertEquals(listOf("media:1", "media:2"), report.results.flatMap { r -> r.plan.phone.map { it.key } })
    }

    @Test
    fun `a NAS group larger than one trash request is split and its NAS file queued only once all parts are in the trash`() = runTest {
        onPhone(row(1), row(2), row(3))

        val report = runBatch(1, 2, 3, max = 2)

        assertEquals(listOf(2, 1), trashed.map { it.size })
        assertEquals(listOf(NasFileReport(path, false, queued = true)), report.nas)
        assertTrue(path in nas.files)
        assertEquals(listOf("media:1", "media:2", "media:3"), intentOn(path).keys)
        assertEquals(IntentState.WAITING, intentOn(path).state)
    }

    @Test
    fun `a file a scan marked as removed while Android asked still counts as deleted in the app`() = runTest {
        onPhone(row(1))
        answer = { uris ->
            trashOnPhone(uris)
            db.files().upsert(listOf(row(1).copy(status = BackupStatus.PHONE_GONE)))
            true
        }

        val report = runBatch(1)

        assertEquals(listOf(NasFileReport(path, false, queued = true)), report.nas)
        assertTrue(report.complete)
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)
    }

    @Test
    fun `group delete of the NAS copy of a file gone from the phone removes the NAS file and the row`() = runTest {
        val gone = row(1, status = BackupStatus.PHONE_GONE)
        db.files().upsert(listOf(gone))
        val scan = Mutex()
        val ex = executor(scanLock = scan)

        val plan = (ex.decideSurvivor(gone) as SurvivorDecision.Confirm).plan
        assertEquals(DeletePlan(nasPath = path, soleRef = "media:1"), plan)
        // Its own content index entry is no other use of the NAS file.
        db.contentIndex().put(ContentIndexEntity("sha1", path, 1))
        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), ex.execute(plan.copy(nasPin = NasPin(1, 0))))

        assertFalse(path in nas.files)
        assertNull(db.files().get("media:1"))
        assertNull(db.contentIndex().find("sha1"))
        assertFalse(scan.isLocked)
        assertTrue(db.files().gone().first().none { it.status == BackupStatus.BOTH_GONE })
    }

    @Test
    fun `group delete of a NAS copy is blocked when it is locked, shared or the row changed`() = runTest {
        val gone = row(1, status = BackupStatus.PHONE_GONE)
        db.files().upsert(listOf(gone, row(2)))
        assertEquals(SurvivorDecision.Blocked(SurvivorBlock.SHARED), executor().decideSurvivor(gone))

        db.files().delete(listOf("media:2"))
        db.locks().lock(LockEntity(LockScope.NAS, path))
        assertEquals(SurvivorDecision.Blocked(SurvivorBlock.LOCKED), executor().decideSurvivor(gone))

        db.files().upsert(listOf(gone.copy(status = BackupStatus.BOTH_GONE)))
        assertEquals(SurvivorDecision.Blocked(SurvivorBlock.CHANGED), executor().decideSurvivor(gone))
        assertTrue(path in nas.files)
    }

    @Test
    fun `regression - a NAS copy used by another row after the confirmation is kept with every row`() = runTest {
        val gone = row(1, status = BackupStatus.PHONE_GONE)
        db.files().upsert(listOf(gone))
        val ex = executor()
        val plan = (ex.decideSurvivor(gone) as SurvivorDecision.Confirm).plan.copy(nasPin = NasPin(1, 0))
        db.files().upsert(listOf(row(2)))

        assertTrue(ex.execute(plan) is DeleteOutcome.Failed)

        assertTrue(path in nas.files)
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
        assertEquals(BackupStatus.DONE, db.files().get("media:2")!!.status)
    }

    @Test
    fun `group delete of a phone file gone from the NAS follows the delete setting and leaves no BOTH_GONE row`() = runTest {
        val gone = row(1, status = BackupStatus.NAS_GONE)
        db.files().upsert(listOf(gone))
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        assertEquals(SurvivorDecision.Blocked(SurvivorBlock.NOT_ON_NAS), executor().decideSurvivor(gone))

        mode = PhoneDeleteMode.PHONE_ONLY
        val ex = executor()
        val plan = (ex.decideSurvivor(gone) as SurvivorDecision.Confirm).plan
        assertEquals(DeletePlan(phone = listOf(target(1)), soleRef = "media:1", missingNasPath = path), plan)
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), ex.execute(plan))

        assertEquals(listOf(listOf("content://media/1")), trashed)
        assertNull(db.files().get("media:1"))
        assertTrue(path in nas.files)
    }

    @Test
    fun `group delete of a folder file gone from the NAS is not supported`() = runTest {
        val gone = row(1, status = BackupStatus.NAS_GONE, source = "folder")
        db.files().upsert(listOf(gone))
        mode = PhoneDeleteMode.PHONE_ONLY
        assertEquals(SurvivorDecision.Blocked(SurvivorBlock.UNSUPPORTED), executor().decideSurvivor(gone))
    }

    @Test
    fun `regression - a last phone copy is checked against the NAS right before Android asks and goes by the actual trash state`() = runTest {
        mode = PhoneDeleteMode.PHONE_ONLY
        val gone = row(1, status = BackupStatus.NAS_GONE)
        onPhone(gone)
        val batch = BatchPlan(listOf((batchExecutor().decideSurvivor(gone) as SurvivorDecision.Confirm).plan))

        // The NAS copy is there again.
        assertEquals(BatchNote.NAS_CHANGED, batchExecutor().executeBatch(batch, gate).phone.single().note)
        // The NAS folder cannot be seen (not mounted).
        nas.files.remove(path)
        nas.dirs.remove("/photo")
        assertEquals(BatchNote.UNKNOWN, batchExecutor().executeBatch(batch, gate).phone.single().note)
        nas.dirs += "/photo"
        // The row moved to another NAS path.
        db.files().upsert(listOf(gone.copy(remotePath = "/photo/b.jpg")))
        assertTrue(batchExecutor().executeBatch(batch, gate).results.isEmpty())
        assertTrue(built.isEmpty())

        // Android answers OK, but nothing is in the trash.
        db.files().upsert(listOf(gone))
        answer = { true }
        assertTrue(batchExecutor().executeBatch(batch, gate).results.isEmpty())
        assertEquals(BackupStatus.NAS_GONE, db.files().get("media:1")!!.status)

        // Android answers no, but the item is in the trash.
        answer = { uris -> trashOnPhone(uris); false }
        val report = batchExecutor().executeBatch(batch, gate)
        assertEquals(listOf(DeleteResult(batch.plans.single(), DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false))), report.results)
        assertNull(db.files().get("media:1"))
    }

    @Test
    fun `regression - a trashed last phone copy that could not be recorded is not reported done`() = runTest {
        mode = PhoneDeleteMode.PHONE_ONLY
        val gone = row(1, status = BackupStatus.NAS_GONE)
        onPhone(gone)
        nas.files.remove(path)
        val batch = BatchPlan(listOf((batchExecutor().decideSurvivor(gone) as SurvivorDecision.Confirm).plan))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_deletes BEFORE DELETE ON backup_files BEGIN SELECT RAISE(ABORT, 'disk full'); END",
        )

        val outcome = batchExecutor().executeBatch(batch, gate).results.single().outcome as DeleteOutcome.Failed

        assertTrue(outcome.phoneTrashed)
        assertTrue(outcome.cause is PhoneCopyUnrecorded)
        assertEquals(BackupStatus.NAS_GONE, db.files().get("media:1")!!.status)
    }

    private fun keptFor(outcome: DeleteOutcome) = ((outcome as DeleteOutcome.Failed).cause as? SoleCopyKept)?.reason

    @Test
    fun `regression - a last NAS copy is kept unless it is unchanged since shown, alone and no other work runs`() = runTest {
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        val plan = DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0))
        val busy = Mutex().also { it.lock() }

        assertTrue(executor().execute(plan.copy(nasPin = null)) is DeleteOutcome.Failed)
        assertEquals(SoleCopyKeep.CHANGED, keptFor(executor().execute(plan.copy(nasPin = NasPin(1, 5)))))
        listOf(executor(runLock = busy), executor(scanLock = busy), executor(nasLock = busy)).forEach {
            // The true reason, not an unreachable NAS.
            assertTrue((it.execute(plan) as DeleteOutcome.Failed).cause is NasDeleteBusy)
        }
        assertEquals(SoleCopyKeep.RESTORING, keptFor(executor(restoring = setOf(path)).execute(plan)))
        db.contentIndex().put(ContentIndexEntity("other", path, 1))
        assertEquals(SoleCopyKeep.CHANGED, keptFor(executor().execute(plan)))
        db.contentIndex().deleteByPath(path)
        nas.dirs.remove("/photo")
        assertTrue(executor().execute(plan) is DeleteOutcome.Failed)

        assertTrue(path in nas.files)
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
    }

    private val solePlan = DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0))

    /**
     * Starts [solePlan] while a NAS check holds the NAS lock, does [meanwhile] once the delete waits for it, ends the check
     * and returns the outcome. Real time: the wait has a time limit.
     */
    private suspend fun CoroutineScope.soleDeleteDuringCheck(
        run: Mutex = Mutex(), scan: Mutex = Mutex(), nasCheck: Mutex = Mutex(), meanwhile: suspend (Job) -> Unit,
    ): Result<DeleteOutcome> {
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        nasCheck.lock()
        val asked = CompletableDeferred<Unit>()
        val signalling = object : Mutex by nasCheck {
            override suspend fun lock(owner: Any?) {
                asked.complete(Unit)
                nasCheck.lock(owner)
            }
        }
        val waiting = CoroutineScope(SupervisorJob() + Dispatchers.Default).async { executor(run, scan, nasLock = signalling).execute(solePlan) }
        withTimeout(10_000) { asked.await() }
        meanwhile(waiting)
        nasCheck.unlock()
        return runCatching { withTimeout(10_000) { waiting.await() } }
    }

    @Test
    fun `regression - the delete of a last NAS copy waits for a NAS check, without holding other locks`() = runBlocking {
        val run = Mutex()
        val scan = Mutex()
        val outcome = soleDeleteDuringCheck(run, scan) {
            assertFalse(it.isCompleted)
            assertFalse(run.isLocked || scan.isLocked)
        }

        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), outcome.getOrThrow())
        assertFalse(path in nas.files)
        assertFalse(run.isLocked || scan.isLocked)
    }

    @Test
    fun `a last NAS copy is kept when anything changed while its delete waited for a NAS check`() = runBlocking {
        suspend fun kept(meanwhile: suspend (Job) -> Unit) = keptFor(soleDeleteDuringCheck(meanwhile = meanwhile).getOrThrow())

        assertEquals(SoleCopyKeep.CHANGED, kept { db.files().upsert(listOf(row(1, status = BackupStatus.BOTH_GONE))) })
        assertEquals(SoleCopyKeep.CHANGED, kept { nas.put(path, byteArrayOf(1, 2)) })
        nas.put(path, byteArrayOf(1))
        assertEquals(SoleCopyKeep.LOCKED, kept { db.locks().lock(LockEntity(LockScope.NAS, path)) })
        db.locks().unlock(LockScope.NAS, path)
        for (taken in 0..1) {
            val locks = List(2) { Mutex() }
            val outcome = soleDeleteDuringCheck(locks[0], locks[1]) { locks[taken].lock() }.getOrThrow()
            assertTrue((outcome as DeleteOutcome.Failed).cause is NasDeleteBusy)
            assertFalse(locks[1 - taken].isLocked)
        }
        assertTrue(path in nas.files)
    }

    @Test
    fun `a delete of a last NAS copy cancelled while it waits for a NAS check sends nothing and leaves the lock free`() = runBlocking {
        var removes = 0
        beforeNasDelete = { removes++ }
        val nasCheck = Mutex()

        val outcome = soleDeleteDuringCheck(nasCheck = nasCheck) { it.cancelAndJoin() }

        assertTrue(outcome.exceptionOrNull() is CancellationException)
        assertEquals(0, removes)
        assertFalse(nasCheck.isLocked)
        assertTrue(path in nas.files)
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `a last NAS copy is kept as busy when the NAS check takes too long, and at once during a backup`() = runTest {
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        val nasCheck = Mutex(locked = true)

        val backup = executor(runLock = Mutex(locked = true), nasLock = nasCheck).execute(solePlan)
        assertTrue((backup as DeleteOutcome.Failed).cause is NasDeleteBusy)
        assertEquals(0, testScheduler.currentTime)

        val outcome = executor(nasLock = nasCheck).execute(solePlan)
        assertTrue((outcome as DeleteOutcome.Failed).cause is NasDeleteBusy)
        assertEquals(30_000, testScheduler.currentTime)
        assertTrue(path in nas.files)
        nasCheck.unlock()
        assertFalse(nasCheck.isLocked)
    }

    @Test
    fun `regression - the delete queue starts again after each delete of a last NAS copy that held the locks, once they are free`() = runTest {
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        val locks = List(3) { Mutex() }
        val lockedAtKick = mutableListOf<Boolean>()
        val executor = executor(locks[0], locks[1], nasLock = locks[2], soleCopyEnded = { lockedAtKick += locks.any { it.isLocked } })

        // Kept, failed, cancelled and deleted.
        assertEquals(SoleCopyKeep.CHANGED, keptFor(executor.execute(solePlan.copy(nasPin = NasPin(1, 5)))))
        beforeNasDelete = { throw RemoteFsException("connection dropped") }
        assertTrue(executor.execute(solePlan) is DeleteOutcome.Failed)
        beforeNasDelete = { throw CancellationException("stopped") }
        assertTrue(runCatching { executor.execute(solePlan) }.exceptionOrNull() is CancellationException)
        beforeNasDelete = {}
        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), executor.execute(solePlan))
        assertEquals(List(4) { false }, lockedAtKick)

        // It never got the locks: the work that holds them starts the queue itself.
        locks[2].lock()
        assertTrue(executor.execute(solePlan) is DeleteOutcome.Failed)
        assertEquals(4, lockedAtKick.size)
    }

    @Test
    fun `regression - a last NAS copy counts as deleted only when the NAS confirmed its remove`() = runTest {
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        db.contentIndex().put(ContentIndexEntity("sha1", path, 1))
        val plan = DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0))

        suspend fun state() = db.files().get("media:1")!!.let { it.status to it.lastError }

        // The connection drops before the remove was sent.
        beforeNasDelete = { throw RemoteFsException("connection dropped") }
        val notSent = executor().execute(plan) as DeleteOutcome.Failed
        assertTrue("${notSent.cause}", notSent.cause is RemoteFsException)
        assertTrue(path in nas.files)
        assertEquals(BackupStatus.PHONE_GONE to null, state())
        // The remove got no answer, but the NAS still has the file.
        beforeNasDelete = {}
        afterNasDelete = { nas.put(path, byteArrayOf(1)); throw RemoteFsException("connection dropped") }
        val stillThere = executor().execute(plan) as DeleteOutcome.Failed
        assertTrue("${stillThere.cause}", stillThere.cause is RemoveResultUnknown)
        assertEquals(BackupStatus.BOTH_GONE to GONE_ACKNOWLEDGED, state())
        afterNasDelete = {}
        endRequest()
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        // The share is unmounted after the checks: the file looks gone, but no remove was confirmed.
        beforeNasDelete = {
            nas.dirs.remove("/photo")
            nas.files.remove(path)
        }
        val unknown = executor().execute(plan) as DeleteOutcome.Failed

        assertTrue("${unknown.cause}", unknown.cause is NasDeleteUnknown)
        assertEquals(BackupStatus.BOTH_GONE to GONE_ACKNOWLEDGED, state())
        assertEquals(path, db.contentIndex().find("sha1")?.remotePath)
        assertTrue(cleanupFailures.isEmpty())
    }

    @Test
    fun `regression - a last NAS copy is kept and its locks are free when a connect gets no answer in time`() = runBlocking {
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        // The connects of a delete: the look at the base folder, the look at the file, the remove.
        for (hangs in 1..3) {
            val answer = CountDownLatch(1)
            val connects = AtomicInteger()
            val scope = CoroutineScope(SupervisorJob())
            val connect = {
                if (connects.incrementAndGet() >= hangs) answer.await()
                nasFiles()
            }
            val sessions = NasSessionProvider({ settings }, scope, { connect }, connectLimitMillis = 500)
            val locks = List(3) { Mutex() }
            val delete = scope.async {
                executor(runLock = locks[0], scanLock = locks[1], nasLock = locks[2], sessions = sessions)
                    .execute(DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0)))
            }

            val result = withTimeoutOrNull(10_000) { runCatching { delete.await() } }
            val locked = locks.any { it.isLocked }
            answer.countDown()

            val cause = result?.fold({ (it as? DeleteOutcome.Failed)?.cause }, { it })
            assertTrue("$hangs: $result", cause is RemoteFsException)
            assertFalse(locked)
            assertEquals(hangs, connects.get())
            assertTrue(path in nas.files)
            assertEquals(BackupStatus.PHONE_GONE to null, db.files().get("media:1")!!.let { it.status to it.lastError })
            scope.cancel()
        }
    }

    @Test
    fun `regression - a remove of a last NAS copy that gets no answer in time is sent once and stays unknown`() = runBlocking {
        // The NAS did it or not: without an answer nobody knows.
        for (done in listOf(true, false)) {
            nas.put(path, byteArrayOf(1))
            db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
            val away = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob())
            val removes = AtomicInteger()
            val connect = {
                if (removes.get() > 0) away.await()
                val base = nas.connect()
                object : RemoteFs by base {
                    override fun removeFile(path: String) {
                        removes.incrementAndGet()
                        if (done) base.removeFile(path)
                        base.close()
                        throw RemoteFsException("SFTP removeFile $path failed: Timeout expired")
                    }

                    override fun stat(path: String) =
                        if (removes.get() > 0) throw RemoteFsException("connection closed") else base.stat(path)
                }
            }
            val sessions = NasSessionProvider({ settings }, scope, { connect }, connectLimitMillis = 1_000)
            // The shared connection is in use already, so it would reconnect and repeat.
            sessions.use { it.stat("/") }

            val delete = scope.async { executor(sessions = sessions).execute(DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0))) }
            // A wrongly repeated connect may go on now, so that a second remove is seen.
            val outcome = withTimeoutOrNull(5_000) { delete.await() } ?: away.countDown().let { delete.await() }

            assertEquals(1, removes.get())
            assertTrue("$outcome", (outcome as DeleteOutcome.Failed).cause is NasDeleteUnknown)
            assertEquals(BackupStatus.BOTH_GONE to GONE_ACKNOWLEDGED, db.files().get("media:1")!!.let { it.status to it.lastError })
            assertEquals(!done, path in nas.files)
            endRequest()
            away.countDown()
            scope.cancel()
        }
    }

    @Test
    fun `regression - a photo taken back from the trash stays after the answer on the delete of its last NAS copy was lost`() = runTest {
        mode = PhoneDeleteMode.PHONE_IF_ON_NAS
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        // The NAS removes the file, then the connection is gone for good.
        afterNasDelete = { nas.failConnects = 1; throw RemoteFsException("connection dropped") }

        val outcome = executor().execute(DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0))) as DeleteOutcome.Failed
        db.files().applyScan("media", listOf(ScannedFile("media:1", "media", "content://media/1", "a.jpg", "DCIM/Camera/a.jpg", 1, 1, 1))) { true }

        assertFalse(path in nas.files)
        assertEquals(DeleteDecision.NotOnNas, executor().decide(DeleteTarget.Phone(target(1))))
        assertEquals(BackupStatus.NAS_GONE, db.files().get("media:1")!!.status)
        assertTrue("${outcome.cause}", outcome.cause is NasDeleteUnknown)
        assertTrue(trashed.isEmpty())
    }

    @Test
    fun `regression - trashing a photo backed up in the NAS folder set now keeps its record when a twin is backed up in an earlier one`() = runTest {
        mode = PhoneDeleteMode.PHONE_ONLY
        db.files().upsert(listOf(row(1, "/other/a.jpg"), row(2)))
        changeFolder()

        executor().execute(planFor(DeleteTarget.Phone(target(1))))

        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")?.status)
        assertEquals("/other/a.jpg", db.files().get("media:1")?.remotePath)
    }

    @Test
    fun `a NAS delete of the older copy of a changed file asks about no phone copy and leaves the file waiting`() = runTest {
        db.files().upsert(listOf(row(1, source = "folder:x", status = BackupStatus.PENDING)))
        nas.put(path, byteArrayOf(1))
        assertEquals(DeleteDecision.ConfirmNas(path), executor().decide(DeleteTarget.Nas(path)))

        executor().execute(planFor(DeleteTarget.Nas(path, confirmed = true)))

        val after = db.files().get("folder:x:1")!!
        assertEquals(listOf(BackupStatus.PENDING, null, null), listOf(after.status, after.sha256, after.remotePath))
    }

    /** Backs up one photo, excludes it, deletes its NAS copy while keeping it on the phone, and returns the next backup. */
    private suspend fun keepExcludedPhoto(rules: ExclusionStore): suspend () -> BackupOutcome {
        val photo = ScannedFile("media:1", "media", "content://media/1", "a.jpg", "DCIM/Camera/a.jpg", 3, 1, 1)
        val coordinator = BackupCoordinator(
            dao = db.files(), index = RoomUploadIndex(db.contentIndex()), scanMedia = { listOf(photo) }, scanFolder = { emptyList() },
            openFile = { e -> TestFile(e.name, byteArrayOf(1, 2, 3), Instant.ofEpochMilli(e.capturedAt), e.relativePath, e.key, "Camera") },
            connector = { { nas.connect() } }, exclusions = { rules.exclusions.first() },
        )
        nas.files.clear()
        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), coordinator.run(settings))
        rules.excludePhotos(listOf(photo))
        val ex = executor(excluded = { rules.exclusions.first().excludes(it) })
        val nasPath = nas.files.keys.single()
        assertEquals(
            DeleteDecision.AskPhoneCopies(canDeleteFromPhone = true, canBackUpAgain = false, whileExcluded = true),
            ex.decide(DeleteTarget.Nas(nasPath)),
        )
        val plan = (ex.decide(DeleteTarget.Nas(nasPath, PhoneCopyChoice.KEEP_WHILE_EXCLUDED)) as DeleteDecision.Delete).plan
        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), ex.execute(plan))
        val row = db.files().get("media:1")!!
        assertEquals(listOf(BackupStatus.PENDING, null, null), listOf(row.status, row.sha256, row.remotePath))
        return { coordinator.run(settings) }
    }

    private fun exclusionStore(scope: CoroutineScope) =
        ExclusionStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.root.resolve("rules.preferences_pb") })

    @Test
    fun `regression - an excluded photo kept on the phone without its NAS copy is uploaded once included again, not before`() = runTest {
        val rules = exclusionStore(backgroundScope)
        val backup = keepExcludedPhoto(rules)

        assertEquals(BackupOutcome.Finished(0, 0, 0), backup())
        assertTrue(nas.files.isEmpty())

        rules.includePhotos(setOf("media:1"))
        assertEquals(BackupOutcome.Finished(uploaded = 1, alreadyPresent = 0, failed = 0), backup())
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `regression - keeping copies without a backup never backs up one of them, also not an excluded one or with unreadable rules`() = runTest {
        db.files().upsert(listOf(row(1), row(2)))
        val mixed = executor(excluded = { it.key == "media:1" })
        mixed.execute((mixed.decide(DeleteTarget.Nas(path, PhoneCopyChoice.KEEP_EXCLUDED)) as DeleteDecision.Delete).plan)
        assertEquals(listOf(BackupStatus.EXCLUDED, BackupStatus.EXCLUDED), listOf("media:1", "media:2").map { db.files().get(it)!!.status })

        nas.put(path, byteArrayOf(1))
        db.files().upsert(listOf(row(1), row(2)))
        val unreadable = executor(excluded = { null })
        unreadable.execute((unreadable.decide(DeleteTarget.Nas(path, PhoneCopyChoice.KEEP_EXCLUDED)) as DeleteDecision.Delete).plan)
        assertEquals(listOf(BackupStatus.EXCLUDED, BackupStatus.EXCLUDED), listOf("media:1", "media:2").map { db.files().get(it)!!.status })
    }
}
