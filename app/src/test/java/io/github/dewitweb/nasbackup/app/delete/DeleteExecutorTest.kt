// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.gallery.PhonePresence
import io.github.dewitweb.nasbackup.app.gallery.PhonePresenceIndex
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import io.github.dewitweb.nasbackup.core.media.NasDeleter
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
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

@RunWith(AndroidJUnit4::class)
class DeleteExecutorTest {
    private lateinit var db: BackupDatabase
    private val nas = FakeNas()
    private val path = "/photo/Camera/2026/12/a.jpg"
    private val trashed = mutableListOf<List<String>>()
    private var confirmTrash = true
    private var mode = PhoneDeleteMode.PHONE_AND_NAS
    private var settings = NasSettings(listOf(NasAddress("nas.local")), "w", "p", photoBaseDir = "/photo")

    private var afterNasDelete: () -> Unit = {}
    private var beforeNasDelete: () -> Unit = {}
    private val cleanupFailures = mutableListOf<Exception>()

    @get:Rule
    val tmp = TemporaryFolder()

    /** Phone URIs MediaStore reports in the trash after a confirmed [DeleteExecutor.execute]. */
    private val inTrash = mutableSetOf<String>()
    private lateinit var queue: NasDeleteQueue

    private fun executor(
        runLock: Mutex? = null, scanLock: Mutex = Mutex(), restoring: Set<String> = emptySet(),
        originalContent: suspend (String) -> OriginalContent? = { null },
    ) = DeleteExecutor(
        db,
        deleteOnNas = { p ->
            nas.connect().use { NasDeleter().delete(it, p) }
            afterNasDelete()
        },
        existsOnNas = { p -> nas.connect().use { it.stat(p) != null } },
        trashPhone = { uris ->
            trashed += uris
            if (confirmTrash) inTrash += uris
            confirmTrash
        },
        settings = { settings.copy(phoneSwipeDelete = mode) },
        mediaScanLock = scanLock,
        phoneState = { uris -> uris.associateWith { PhoneItemState(trashed = it in inTrash, size = 1, modifiedAt = 1) } },
        statOnNas = { p -> nas.connect().use { it.stat(p) } },
        runLock = runLock,
        restoring = { restoring },
        deleteSoleOnNas = { p ->
            beforeNasDelete()
            nas.connect().use { NasDeleter().deleteSoleCopy(it, p) { e -> cleanupFailures += e } }
        },
        queue = queue,
        originalContent = originalContent,
    )

    // One content for every row: phone files that share a NAS file have the same backup.
    private fun row(id: Int, remotePath: String? = path, status: BackupStatus = BackupStatus.DONE, source: String = "media") = BackupFileEntity(
        key = "$source:$id", source = source, uri = "content://media/$id", name = "a.jpg", relativePath = "DCIM/Camera/a.jpg",
        size = 1, modifiedAt = 1, capturedAt = 1, status = status, sha256 = "sha1", remotePath = remotePath,
    )

    private fun target(id: Int) = PhoneTarget("media:$id", "content://media/$id")

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        queue = NasDeleteQueue(db, InstallIdentity(tmp.newFolder("install"), syncDir = {}), scope = { settings.deleteScope() })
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
        val plan = (executor.decide(DeleteTarget.Nas(path)) as DeleteDecision.Delete).plan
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
        val plan = planFor(DeleteTarget.Nas(path))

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

        db.files().applyScan("media", emptyList(), covers = { it.key == "media:1" })

        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
        assertTrue(db.files().gone().first().isEmpty())
        assertEquals(0, db.files().countNewPhoneGone())
    }

    @Test
    fun `regression - a file trashed in the app keeps its backup as evidence, is absent on the NAS tab, and a restore resolves it`() = runTest {
        mode = PhoneDeleteMode.PHONE_ONLY
        db.files().upsert(listOf(row(1)))
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false), executor().execute(planFor(DeleteTarget.Phone(target(1)))))
        db.files().applyScan("media", emptyList())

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
        db.files().acknowledgeGone(listOf("media:1"))
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)

        // The NAS copy is back: still the app's own delete, never reported as removed by another app.
        assertEquals(1, db.files().transition("media:1", BackupStatus.BOTH_GONE, BackupStatus.PHONE_GONE, path))
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)
        assertTrue(db.files().gone().first().none { it.key == "media:1" })
        assertEquals(0, db.files().countNewPhoneGone())
        val presence = PhonePresenceIndex.of(db.files().bySource("media"), emptySet(), { true }, { true })
        assertEquals(PhonePresence.ABSENT, presence.of(path))

        // A file removed by another app still gets a new warning when its NAS copy goes missing.
        assertEquals(1, db.files().transition("folder:2", BackupStatus.PHONE_GONE, BackupStatus.BOTH_GONE, path))
        assertEquals(listOf("folder:2"), newWarnings().map { it.key })
    }

    @Test
    fun `evidence of a file trashed in the app keeps the NAS file of another phone copy as shared`() = runTest {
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

        val outcome = executor().execute(planFor(DeleteTarget.Nas(path)))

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
    fun `regression - rows are updated when the NAS delete fails after the file itself was removed`() = runTest {
        db.files().upsert(listOf(row(1), row(2)))
        db.contentIndex().put(ContentIndexEntity("sha1", path, 1))
        afterNasDelete = { throw RemoteFsException("connection dropped") }

        val outcome = executor().execute(planFor(DeleteTarget.Nas(path, PhoneCopyChoice.KEEP_BACK_UP_AGAIN)))

        assertEquals(DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true), outcome)
        assertTrue(db.files().byRemotePath(path).isEmpty())
        assertEquals(BackupStatus.PENDING, db.files().get("media:2")!!.status)
        assertNull(db.contentIndex().find("sha1"))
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

    private fun batchExecutor(max: Int = PhoneTrash.MAX_URIS_PER_REQUEST) = DeleteExecutor(
        db,
        deleteOnNas = { p ->
            nas.connect().use { NasDeleter().delete(it, p) }
            afterNasDelete()
        },
        existsOnNas = { p -> nas.connect().use { it.stat(p) != null } },
        trashPhone = { uris ->
            // Neither the operation gate nor the scan lock is held while Android's confirmation is on screen.
            assertEquals(0, gateActive)
            assertFalse(scanLock.isLocked)
            trashed += uris
            answer(uris)
        },
        settings = { settings.copy(phoneSwipeDelete = mode) },
        mediaScanLock = scanLock,
        phoneState = { uris -> uris.mapNotNull { u -> phone[u]?.let { u to it } }.toMap() },
        statOnNas = { p -> nas.connect().use { it.stat(p) } },
        maxUrisPerRequest = max,
        requestTrash = { id, uris ->
            // Android's request is built under the gate; it is shown and awaited only after the gate is free again.
            assertEquals(1, gateActive)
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

    @Test
    fun `regression - a last NAS copy is kept unless it is unchanged since shown, alone and no other work runs`() = runTest {
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        val plan = DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0))
        val busy = Mutex().also { it.lock() }

        assertTrue(executor().execute(plan.copy(nasPin = null)) is DeleteOutcome.Failed)
        assertTrue(executor().execute(plan.copy(nasPin = NasPin(1, 5))) is DeleteOutcome.Failed)
        assertTrue(executor(runLock = busy).execute(plan) is DeleteOutcome.Failed)
        assertTrue(executor(scanLock = busy).execute(plan) is DeleteOutcome.Failed)
        assertTrue(executor(restoring = setOf(path)).execute(plan) is DeleteOutcome.Failed)
        db.contentIndex().put(ContentIndexEntity("other", path, 1))
        assertTrue(executor().execute(plan) is DeleteOutcome.Failed)
        db.contentIndex().deleteByPath(path)
        nas.dirs.remove("/photo")
        assertTrue(executor().execute(plan) is DeleteOutcome.Failed)

        assertTrue(path in nas.files)
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `regression - a last NAS copy counts as deleted only when the NAS confirmed its remove`() = runTest {
        db.files().upsert(listOf(row(1, status = BackupStatus.PHONE_GONE)))
        db.contentIndex().put(ContentIndexEntity("sha1", path, 1))
        val plan = DeletePlan(nasPath = path, soleRef = "media:1", nasPin = NasPin(1, 0))

        // The connection drops before the NAS answered.
        beforeNasDelete = { throw RemoteFsException("connection dropped") }
        assertTrue(executor().execute(plan) is DeleteOutcome.Failed)
        assertTrue(path in nas.files)
        // The share is unmounted after the checks: the file looks gone, but no remove was confirmed.
        beforeNasDelete = {
            nas.dirs.remove("/photo")
            nas.files.remove(path)
        }
        assertTrue(executor().execute(plan) is DeleteOutcome.Failed)

        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
        assertEquals(path, db.contentIndex().find("sha1")?.remotePath)
        assertTrue(cleanupFailures.isEmpty())
    }
}
