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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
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

    private fun executor() = DeleteExecutor(
        db,
        deleteOnNas = { p ->
            nas.connect().use { NasDeleter().delete(it, p) }
            afterNasDelete()
        },
        existsOnNas = { p -> nas.connect().use { it.stat(p) != null } },
        trashPhone = { uris -> trashed += uris; confirmTrash },
        settings = { settings.copy(phoneSwipeDelete = mode) },
    )

    private fun row(id: Int, remotePath: String? = path, status: BackupStatus = BackupStatus.DONE, source: String = "media") = BackupFileEntity(
        key = "$source:$id", source = source, uri = "content://media/$id", name = "a.jpg", relativePath = "DCIM/Camera/a.jpg",
        size = 1, modifiedAt = 1, capturedAt = 1, status = status, sha256 = "sha$id", remotePath = remotePath,
    )

    private fun target(id: Int) = PhoneTarget("media:$id", "content://media/$id")

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        nas.put(path, byteArrayOf(1))
        nas.put("/photo/Camera/2026/12/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(2))
    }

    @After
    fun tearDown() = db.close()

    private suspend fun planFor(target: DeleteTarget) = (executor().decide(target) as DeleteDecision.Delete).plan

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
    fun `deleting from the phone too trashes all phone copies first and forgets their rows`() = runTest {
        db.files().upsert(listOf(row(1), row(2)))
        val outcome = executor().execute(planFor(DeleteTarget.Nas(path, PhoneCopyChoice.DELETE_FROM_PHONE)))

        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = true), outcome)
        assertEquals(listOf(listOf("content://media/1", "content://media/2")), trashed)
        assertNull(db.files().get("media:1"))
        assertNull(db.files().get("media:2"))
    }

    @Test
    fun `declining Android's trash confirmation keeps everything`() = runTest {
        db.files().upsert(listOf(row(1)))
        confirmTrash = false
        val outcome = executor().execute(planFor(DeleteTarget.Phone(target(1))))
        assertEquals(DeleteOutcome.Cancelled, outcome)
        assertTrue(path in nas.files)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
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
    fun `ask mode with phone and NAS chosen deletes both, or nothing when Android's trash dialog is declined`() = runTest {
        mode = PhoneDeleteMode.ASK
        db.files().upsert(listOf(row(1)))
        val plan = planFor(DeleteTarget.Phone(target(1), PhoneChoice.PHONE_AND_NAS))
        assertEquals(path, plan.nasPath)

        confirmTrash = false
        assertEquals(DeleteOutcome.Cancelled, executor().execute(plan))
        assertTrue(path in nas.files)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)

        confirmTrash = true
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = true), executor().execute(plan))
        assertFalse(path in nas.files)
    }

    @Test
    fun `the app's own phone delete is never reported as removed by another app`() = runTest {
        db.files().upsert(listOf(row(1), row(2)))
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
    fun `evidence of a file trashed in the app does not keep the NAS file of another phone copy as shared`() = runTest {
        db.files().upsert(listOf(row(1), row(2, source = "folder")))
        assertEquals(NasKeepReason.SHARED, planFor(DeleteTarget.Phone(target(1))).nasKept)
        executor().execute(planFor(DeleteTarget.Phone(target(1))))
        assertEquals(DELETED_IN_APP, db.files().get("media:1")!!.lastError)

        val other = PhoneTarget("folder:2", "content://media/2")
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = true), executor().execute(planFor(DeleteTarget.Phone(other))))
        assertFalse(path in nas.files)
        assertNull(db.files().get("media:1"))
        assertNull(db.files().get("folder:2"))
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
    fun `phone tab delete removes both copies when the NAS file is its own`() = runTest {
        db.files().upsert(listOf(row(1)))
        val outcome = executor().execute(planFor(DeleteTarget.Phone(target(1))))
        assertEquals(DeleteOutcome.Done(phoneTrashed = true, nasDeleted = true), outcome)
        assertFalse(path in nas.files)
        assertNull(db.files().get("media:1"))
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
}
