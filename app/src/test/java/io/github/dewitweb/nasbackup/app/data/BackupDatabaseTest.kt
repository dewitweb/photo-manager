// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import android.database.SQLException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupDatabaseTest {
    private lateinit var db: BackupDatabase
    private val dao get() = db.files()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private fun scanned(id: Int, size: Long = 100, modified: Long = 1_000, name: String = "IMG_$id.jpg") =
        ScannedFile("media:$id", "media", "content://media/external/file/$id", name, name, size, modified, capturedAt = 5_000L + id)

    @Test
    fun `new files become pending`() = runTest {
        assertEquals(2, dao.applyScan("media", listOf(scanned(1), scanned(2))) { true })
        assertEquals(listOf("media:2", "media:1"), dao.pending().map { it.key })
    }

    @Test
    fun `unchanged done files stay done`() = runTest {
        dao.applyScan("media", listOf(scanned(1))) { true }
        dao.markDone("media:1", "abc", "/photo/2026/03/IMG_1.jpg", at = 9)
        assertEquals(0, dao.applyScan("media", listOf(scanned(1))) { true })
        val entity = dao.get("media:1")!!
        assertEquals(BackupStatus.DONE, entity.status)
        assertEquals("/photo/2026/03/IMG_1.jpg", entity.remotePath)
    }

    @Test
    fun `regression - modified file is backed up again`() = runTest {
        dao.applyScan("media", listOf(scanned(1))) { true }
        dao.markDone("media:1", "abc", "/p", at = 9)
        assertEquals(1, dao.applyScan("media", listOf(scanned(1, size = 200, modified = 2_000))) { true })
        val entity = dao.get("media:1")!!
        assertEquals(BackupStatus.PENDING, entity.status)
        assertNull(entity.sha256)
    }

    @Test
    fun `rename only updates metadata and keeps done state`() = runTest {
        dao.applyScan("media", listOf(scanned(1))) { true }
        dao.markDone("media:1", "abc", "/p", at = 9)
        dao.applyScan("media", listOf(scanned(1, name = "renamed.jpg"))) { true }
        val entity = dao.get("media:1")!!
        assertEquals("renamed.jpg", entity.name)
        assertEquals(BackupStatus.DONE, entity.status)
    }

    @Test
    fun `files deleted locally are forgotten only for the scanned source`() = runTest {
        dao.applyScan("media", listOf(scanned(1), scanned(2))) { true }
        dao.upsert(listOf(BackupFileEntity("folder:x:1", "folder:x", "content://docs/1", "a.pdf", "a.pdf", 1, 1, 1)))
        dao.applyScan("media", listOf(scanned(2))) { true }
        assertNull(dao.get("media:1"))
        assertEquals("a.pdf", dao.get("folder:x:1")!!.name)
    }

    @Test
    fun `large scans with many deletions work`() = runTest {
        dao.applyScan("media", (1..1_200).map { scanned(it) }) { true }
        dao.applyScan("media", listOf(scanned(1))) { true }
        assertEquals(listOf("media:1"), dao.bySource("media").map { it.key })
    }

    private suspend fun backedUp(vararg ids: Int) {
        dao.applyScan("media", ids.map { scanned(it) }) { true }
        ids.forEach { dao.markDone("media:$it", "sha$it", "/p/$it.jpg", at = 9) }
    }

    @Test
    fun `a backed-up file removed by another app keeps its evidence, a file without backup is forgotten`() = runTest {
        backedUp(1)
        dao.applyScan("media", listOf(scanned(1), scanned(2))) { true }

        dao.applyScan("media", emptyList()) { true }

        val gone = dao.get("media:1")!!
        assertEquals(BackupStatus.PHONE_GONE, gone.status)
        assertEquals("/p/1.jpg", gone.remotePath)
        assertEquals("sha1", gone.sha256)
        assertNull(dao.get("media:2"))
        assertEquals(listOf("media:1"), dao.gone().first().map { it.key })
        assertEquals(0, dao.pending().size)
    }

    @Test
    fun `files outside the scan are never taken for removed`() = runTest {
        backedUp(1, 2)
        dao.applyScan("media", listOf(scanned(1), scanned(2), scanned(9))) { true }
        dao.markExcluded("media:9")

        dao.applyScan("media", emptyList(), covers = { it.key == "media:2" }) { true }

        assertEquals(BackupStatus.DONE, dao.get("media:1")!!.status)
        assertEquals(BackupStatus.PHONE_GONE, dao.get("media:2")!!.status)
        assertEquals(BackupStatus.EXCLUDED, dao.get("media:9")!!.status)
    }

    @Test
    fun `waiting files outside the scan are not kept for upload, consented and excluded files keep their state`() = runTest {
        backedUp(2)
        dao.applyScan("media", listOf(scanned(1), scanned(2), scanned(3))) { true }
        dao.markExcluded("media:3")
        dao.transition("media:2", BackupStatus.DONE, BackupStatus.NAS_GONE, "/p/2.jpg")
        assertEquals(1, dao.rebackup(listOf("media:2")))

        dao.applyScan("media", emptyList(), covers = { false }) { true }

        assertNull(dao.get("media:1"))
        assertEquals(listOf("media:2"), dao.pending().map { it.key })
        assertEquals(BackupStatus.EXCLUDED, dao.get("media:3")!!.status)

        dao.applyScan("media", emptyList()) { true }

        assertEquals(BackupStatus.BOTH_GONE, dao.get("media:2")!!.status)
        assertEquals("sha2", dao.get("media:2")!!.sha256)
        assertNull(dao.get("media:3"))
        assertEquals(0, dao.pending().size)
    }

    @Test
    fun `a backed-up file under a new key is matched by content and not reported missing`() = runTest {
        backedUp(1)
        dao.applyScan("media", listOf(scanned(100, name = "IMG_1.jpg"))) { true }

        assertEquals(BackupStatus.DONE, dao.get("media:1")!!.status)
        assertEquals(emptyList<BackupFileEntity>(), dao.gone().first())

        // What must follow the file could not be stored: nothing changes.
        val before = dao.bySource("media")
        val told = mutableListOf<Move>()
        assertEquals(Settled(blocked = true), dao.settleMoves("media", setOf("media:100"), { true }, { true }, { told += it; false }) { "sha1" })
        assertEquals(listOf("media:1" to "media:100"), told.map { it.old.key to it.found.key })
        assertEquals(before, dao.bySource("media"))

        val settled = dao.settleMoves("media", setOf("media:100"), { true }, { true }) { "sha1" }

        assertEquals(listOf("media:1" to "media:100"), settled.moved)
        assertNull(dao.get("media:1"))
        val moved = dao.get("media:100")!!
        assertEquals(BackupStatus.DONE, moved.status)
        assertEquals("/p/1.jpg", moved.remotePath)
        assertEquals("sha1", moved.sha256)
        assertEquals(0, dao.pending().size)
        assertEquals(emptyList<BackupFileEntity>(), dao.gone().first())
    }

    @Test
    fun `a new file of the same size and name with other content does not hide a removed file`() = runTest {
        backedUp(1)
        dao.applyScan("media", listOf(scanned(100, name = "IMG_1.jpg"))) { true }

        dao.settleMoves("media", setOf("media:100"), { true }, { true }) { "other" }

        assertEquals(BackupStatus.PHONE_GONE, dao.get("media:1")!!.status)
        assertEquals(listOf("media:100"), dao.pending().map { it.key })
    }

    @Test
    fun `a missing file stays held while a new file of its size cannot be read`() = runTest {
        backedUp(1)
        dao.applyScan("media", listOf(scanned(100))) { true }

        val failed = dao.settleMoves("media", setOf("media:100"), { true }, { true }) { throw java.io.IOException("busy") }

        assertEquals(Settled(unreadable = 1), failed)
        assertEquals(BackupStatus.DONE, dao.get("media:1")!!.status)
        assertEquals(emptyList<BackupFileEntity>(), dao.gone().first())

        dao.applyScan("media", listOf(scanned(100))) { true }
        dao.settleMoves("media", setOf("media:100"), { true }, { true }) { "sha1" }
        assertEquals(BackupStatus.DONE, dao.get("media:100")!!.status)
        assertNull(dao.get("media:1"))
    }

    @Test
    fun `a file already reported missing is settled when its content is found under a new key`() = runTest {
        backedUp(1)
        dao.applyScan("media", emptyList()) { true }
        assertEquals(BackupStatus.PHONE_GONE, dao.get("media:1")!!.status)

        dao.applyScan("media", listOf(scanned(100))) { true }
        dao.settleMoves("media", setOf("media:100"), { true }, { true }) { "sha1" }

        assertNull(dao.get("media:1"))
        assertEquals(BackupStatus.DONE, dao.get("media:100")!!.status)
        assertEquals(emptyList<BackupFileEntity>(), dao.gone().first())
    }

    @Test
    fun `regression - a moved file and its lock settle together or not at all`() = runTest {
        backedUp(1)
        db.locks().lock(LockEntity(LockScope.PHONE, "media:1"))
        dao.applyScan("media", listOf(scanned(100))) { true }
        val before = dao.bySource("media")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_lock BEFORE UPDATE ON locks BEGIN SELECT RAISE(ABORT, 'no lock move'); END")

        val failed = runCatching { dao.settleMoves("media", setOf("media:100"), { true }, { true }) { "sha1" } }.exceptionOrNull()

        assertTrue("$failed", failed is SQLException)
        assertEquals(before, dao.bySource("media"))
        assertEquals(listOf("media:1"), db.locks().locked(LockScope.PHONE).first())

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_lock")
        dao.settleMoves("media", setOf("media:100"), { true }, { true }) { "sha1" }
        assertNull(dao.get("media:1"))
        assertEquals(BackupStatus.DONE, dao.get("media:100")!!.status)
        assertEquals(listOf("media:100"), db.locks().locked(LockScope.PHONE).first())
    }

    @Test
    fun `settling leaves rows alone that changed after they were read`() = runTest {
        backedUp(1)
        dao.applyScan("media", listOf(scanned(100))) { true }
        val old = dao.get("media:1")!!
        val found = dao.get("media:100")!!
        dao.markDone("media:100", "sha100", "/p/100.jpg", at = 10)

        assertEquals(emptyList<Pair<String, String>>(), dao.settle(listOf(Move(old, found)), listOf(old.copy(size = 1))) { true })

        assertEquals(old, dao.get("media:1"))
        assertEquals("/p/100.jpg", dao.get("media:100")!!.remotePath)
    }

    @Test
    fun `acknowledging keeps the evidence and a new case warns again`() = runTest {
        backedUp(1)
        dao.applyScan("media", emptyList()) { true }
        dao.acknowledgeGone(listOf("media:1"), BackupStatus.PHONE_GONE)
        assertEquals(GONE_ACKNOWLEDGED, dao.get("media:1")!!.lastError)
        assertEquals(BackupStatus.PHONE_GONE, dao.get("media:1")!!.status)
        assertEquals(0, dao.countNewPhoneGone())

        dao.applyScan("media", listOf(scanned(1))) { true }
        assertEquals(BackupStatus.DONE, dao.get("media:1")!!.status)
        dao.applyScan("media", emptyList()) { true }
        assertNull(dao.get("media:1")!!.lastError)
        assertEquals(1, dao.countNewPhoneGone())

        assertEquals(1, dao.transition("media:1", BackupStatus.PHONE_GONE, BackupStatus.BOTH_GONE, "/p/1.jpg"))
        dao.applyScan("media", listOf(scanned(1))) { true }
        assertEquals(BackupStatus.NAS_GONE, dao.get("media:1")!!.status)
    }

    private suspend fun listed() = dao.gone().first().map { it.key }.toSet()

    private suspend fun missingCount() = dao.statusCounts().first().filter { it.status.isGone }.sumOf { it.count }

    @Test
    fun `a file gone from both leaves the list and the count once seen, a file that can still be saved stays`() = runTest {
        val states = listOf(BackupStatus.PHONE_GONE, BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE)
        dao.upsert(states.mapIndexed { i, status -> scannedRow(i + 1).copy(status = status, sha256 = "s$i", remotePath = "/p/$i.jpg") })
        assertEquals(setOf("media:1", "media:2", "media:3"), listed())
        assertEquals(3, missingCount())

        states.forEachIndexed { i, status -> dao.acknowledgeGone(listOf("media:${i + 1}"), status) }
        assertEquals(setOf("media:1", "media:2"), listed())
        assertEquals(2, missingCount())
        assertEquals("s2" to "/p/2.jpg", dao.get("media:3")!!.let { it.sha256 to it.remotePath })

        // Back on the phone: reported again, as gone from the NAS only.
        dao.applyScan("media", listOf(scanned(2), scanned(3))) { true }
        assertEquals(BackupStatus.NAS_GONE to null, dao.get("media:3")!!.let { it.status to it.lastError })
        assertTrue("media:3" in listed())
    }

    @Test
    fun `a file seen while one copy was left is shown and warned about again once both are gone`() = runTest {
        backedUp(1, 2)
        dao.transition("media:2", BackupStatus.DONE, BackupStatus.NAS_GONE, "/p/2.jpg")
        dao.applyScan("media", listOf(scanned(2))) { true }
        dao.acknowledgeGone(listOf("media:1"), BackupStatus.PHONE_GONE)
        dao.acknowledgeGone(listOf("media:2"), BackupStatus.NAS_GONE)

        dao.transition("media:1", BackupStatus.PHONE_GONE, BackupStatus.BOTH_GONE, "/p/1.jpg")
        dao.applyScan("media", emptyList()) { true }

        assertEquals(List(2) { BackupStatus.BOTH_GONE to null }, listOf("media:1", "media:2").map { key -> dao.get(key)!!.let { it.status to it.lastError } })
        assertEquals(setOf("media:1", "media:2"), listed())
        assertEquals(2, missingCount())
    }

    @Test
    fun `regression - a seen file whose NAS path gets other content is shown again as gone from both`() = runTest {
        dao.upsert(listOf(scannedRow(1).copy(status = BackupStatus.PHONE_GONE, sha256 = "old", remotePath = "/p/a.jpg", lastError = GONE_ACKNOWLEDGED)))
        dao.disproveOthers("/p/a.jpg", "new")
        assertEquals(BackupStatus.BOTH_GONE to null, dao.get("media:1")!!.let { it.status to it.lastError })
        assertEquals(setOf("media:1"), listed())
    }

    @Test
    fun `regression - OK on a warning never hides a loss that came after it was shown`() = runTest {
        backedUp(1)
        dao.applyScan("media", emptyList()) { true }
        dao.transition("media:1", BackupStatus.PHONE_GONE, BackupStatus.BOTH_GONE, "/p/1.jpg")

        // The warning still showed the file as gone from the phone only.
        dao.acknowledgeGone(listOf("media:1"), BackupStatus.PHONE_GONE)

        assertNull(dao.get("media:1")!!.lastError)
        assertEquals(setOf("media:1"), listed())
    }

    @Test
    fun `a file missing on the NAS is only backed up again with consent, also after it changed`() = runTest {
        backedUp(1)
        dao.transition("media:1", BackupStatus.DONE, BackupStatus.NAS_GONE, "/p/1.jpg")
        assertEquals(0, dao.applyScan("media", listOf(scanned(1, size = 200, modified = 2_000))) { true })
        assertEquals(BackupStatus.NAS_GONE, dao.get("media:1")!!.status)

        dao.applyScan("media", emptyList()) { true }
        assertEquals(BackupStatus.BOTH_GONE, dao.get("media:1")!!.status)
        assertEquals(0, dao.rebackup(listOf("media:1")))

        dao.applyScan("media", listOf(scanned(1))) { true }
        assertEquals(1, dao.rebackup(listOf("media:1")))
        assertEquals(listOf("media:1"), dao.pending().map { it.key })
        assertNull(dao.get("media:1")!!.remotePath)
    }

    @Test
    fun `a status change wins over a late upload result and a stale check`() = runTest {
        backedUp(1)
        dao.applyScan("media", emptyList()) { true }
        dao.markDone("media:1", "other", "/q", at = 10)
        dao.markFailed("media:1", "late")
        assertEquals(BackupStatus.PHONE_GONE, dao.get("media:1")!!.status)
        assertEquals("/p/1.jpg", dao.get("media:1")!!.remotePath)

        assertEquals(0, dao.transition("media:1", BackupStatus.DONE, BackupStatus.NAS_GONE, "/p/1.jpg"))
        assertEquals(0, dao.transition("media:1", BackupStatus.PHONE_GONE, BackupStatus.BOTH_GONE, "/elsewhere"))
        assertEquals(BackupStatus.PHONE_GONE, dao.get("media:1")!!.status)
    }

    @Test
    fun `missing phone files are resolved only when their content is back`() = runTest {
        backedUp(1, 2)
        dao.applyScan("media", emptyList()) { true }

        // Restore queued or failed: nothing changes.
        assertEquals(BackupStatus.PHONE_GONE, dao.get("media:1")!!.status)

        val restored = dao.get("media:1")!!.copy(key = "media:50", uri = "content://media/external_primary/file/50", status = BackupStatus.DONE, lastError = null)
        dao.recordRestored(restored)
        assertNull(dao.get("media:1"))
        assertEquals(BackupStatus.DONE, dao.get("media:50")!!.status)

        dao.applyScan("media", listOf(scanned(50), scanned(60))) { true }
        dao.markDone("media:60", "sha2", "/p/60.jpg", at = 9)
        assertNull(dao.get("media:2"))
    }

    /** Rows with content "old" and "new" in every backed-up or missing state on [path]. */
    private suspend fun recordsOn(path: String) {
        fun row(id: Int, sha: String, status: BackupStatus, lastError: String? = null) =
            BackupFileEntity("media:$id", "media", "u$id", "a.jpg", "a", 100, 1, 1, status, sha, path, lastError = lastError)
        dao.upsert(
            listOf(
                row(1, "old", BackupStatus.DONE), row(2, "old", BackupStatus.PHONE_GONE, DELETED_IN_APP),
                row(3, "old", BackupStatus.NAS_GONE, GONE_ACKNOWLEDGED), row(4, "old", BackupStatus.BOTH_GONE),
                row(5, "new", BackupStatus.DONE), row(6, "new", BackupStatus.NAS_GONE),
            ),
        )
    }

    private suspend fun assertOnlyNewContentOn(path: String) {
        assertEquals(
            listOf(
                BackupStatus.NAS_GONE to null, BackupStatus.BOTH_GONE to DELETED_IN_APP,
                BackupStatus.NAS_GONE to GONE_ACKNOWLEDGED, BackupStatus.BOTH_GONE to null,
            ),
            (1..4).map { id -> dao.get("media:$id")!!.let { it.status to it.lastError } },
        )
        (1..4).forEach { id -> dao.get("media:$id")!!.let { assertNull(it.sha256); assertNull(it.remotePath) } }
        assertEquals(
            listOf(BackupStatus.DONE, BackupStatus.NAS_GONE),
            (5..6).map { id -> dao.get("media:$id")!!.also { assertEquals("new" to path, it.sha256 to it.remotePath) }.status },
        )
    }

    @Test
    fun `regression - a NAS path that holds new content proves no backup of the old content, however that was found`() = runTest {
        val path = "/p/a.jpg"
        recordsOn(path)
        dao.upsert(listOf(scannedRow(9)))
        dao.markDone("media:9", "new", path, at = 9)
        assertOnlyNewContentOn(path)

        // The upload is on the NAS, also when its row changed meanwhile.
        recordsOn(path)
        dao.upsert(listOf(scannedRow(9).copy(status = BackupStatus.EXCLUDED)))
        dao.markDone("media:9", "new", path, at = 9)
        assertOnlyNewContentOn(path)

        recordsOn(path)
        dao.recordRestored(scannedRow(9).copy(status = BackupStatus.DONE, sha256 = "new", remotePath = path))
        assertOnlyNewContentOn(path)

        dao.delete(listOf("media:9"))
        recordsOn(path)
        assertEquals(true, dao.saveFound(scanned(9), "new", path))
        assertOnlyNewContentOn(path)
        dao.upsert(listOf(scannedRow(9)))
        recordsOn(path)
        assertEquals(true, dao.saveFound(scanned(9), "new", path))
        assertOnlyNewContentOn(path)

        recordsOn(path)
        dao.upsert(listOf(scannedRow(9).copy(status = BackupStatus.DONE, sha256 = "new", remotePath = "/p/from.jpg")))
        dao.moveRemotePath("/p/from.jpg", path)
        assertOnlyNewContentOn(path)
        assertEquals(path, dao.get("media:9")!!.remotePath)
    }

    private fun scannedRow(id: Int) = scanned(id).let {
        BackupFileEntity(it.key, it.source, it.uri, it.name, it.relativePath, it.size, it.modifiedAt, it.capturedAt)
    }

    @Test
    fun `failures count attempts and can be retried`() = runTest {
        dao.applyScan("media", listOf(scanned(1))) { true }
        dao.markFailed("media:1", "timeout")
        dao.markFailed("media:1", "timeout")
        assertEquals(2, dao.get("media:1")!!.attempts)
        assertEquals(listOf("media:1"), dao.failed().first().map { it.key })

        dao.retryFailed()
        val entity = dao.get("media:1")!!
        assertEquals(BackupStatus.PENDING, entity.status)
        assertEquals(0, entity.attempts)
    }

    @Test
    fun `status counts per status`() = runTest {
        dao.applyScan("media", listOf(scanned(1), scanned(2), scanned(3))) { true }
        dao.markDone("media:1", "a", "/p", 1)
        dao.markFailed("media:2", "x")
        val counts = dao.statusCounts().first().associate { it.status to it.count }
        assertEquals(mapOf(BackupStatus.DONE to 1, BackupStatus.FAILED to 1, BackupStatus.PENDING to 1), counts)
    }

    @Test
    fun `status counts keep files of different NAS folders and sources apart`() = runTest {
        val paths = listOf("/A/2026/a.jpg", "/A/2026/b_%.jpg", "/AB/2026/c.jpg", "/my_100%/d.jpg", "/myX100%/e.jpg")
        dao.upsert(paths.mapIndexed { i, path -> scannedRow(i).copy(status = BackupStatus.DONE, sha256 = "s$i", remotePath = path) })
        dao.upsert(listOf(scannedRow(9).copy(key = "folder:9", source = "folder", status = BackupStatus.DONE, sha256 = "s9", remotePath = "/A/2026/f.jpg")))

        assertEquals(
            setOf(
                StatusCount(BackupStatus.DONE, "media", "/A/2026/a.jpg", 2), StatusCount(BackupStatus.DONE, "media", "/AB/2026/c.jpg", 1),
                StatusCount(BackupStatus.DONE, "media", "/my_100%/d.jpg", 1), StatusCount(BackupStatus.DONE, "media", "/myX100%/e.jpg", 1),
                StatusCount(BackupStatus.DONE, "folder", "/A/2026/f.jpg", 1),
            ),
            dao.statusCounts().first().toSet(),
        )
    }

    @Test
    fun `excluded file is not pending and stays excluded after it changed`() = runTest {
        dao.applyScan("media", listOf(scanned(1), scanned(2))) { true }
        dao.markDone("media:1", "abc", "/p", at = 9)
        dao.markExcluded("media:1")
        assertEquals(listOf("media:2"), dao.pending().map { it.key })

        assertEquals(1, dao.applyScan("media", listOf(scanned(1, size = 200, modified = 2_000), scanned(2))) { true })
        val entity = dao.get("media:1")!!
        assertEquals(BackupStatus.EXCLUDED, entity.status)
        assertEquals(200, entity.size)
        assertNull(entity.remotePath)
        assertEquals(listOf("media:2"), dao.pending().map { it.key })
    }

    /** A row of phone file [id] with the old content, recorded with [status] and a NAS copy. */
    private suspend fun recorded(id: Int, status: BackupStatus) {
        dao.upsert(listOf(scannedRow(id).copy(status = status, sha256 = "sha$id", remotePath = "/p/$id.jpg")))
    }

    /** Phone files 1, 2 and 3 with [EXCLUDED], [NAS_GONE] and [BOTH_GONE], scanned together, so no row is missing by accident. */
    private suspend fun recordedExcludedAndGone(): List<Pair<Int, BackupStatus>> {
        val statuses = listOf(BackupStatus.EXCLUDED, BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE)
        statuses.forEachIndexed { index, status -> recorded(index + 1, status) }
        return statuses.mapIndexed { index, status -> (index + 1) to status }
    }

    @Test
    fun `regression - a reused MediaStore id with another photo is pending for every excluded or gone status`() = runTest {
        val rows = recordedExcludedAndGone()
        dao.applyScan("media", rows.map { (id, _) -> scanned(id, name = "IMG_77.jpg", size = 200, modified = 2_000) }) { true }
        rows.forEach { (id, status) ->
            val entity = dao.get("media:$id")!!
            assertEquals("status before: $status", BackupStatus.PENDING, entity.status)
            assertNull("sha256 before: $status", entity.sha256)
            assertNull("remotePath before: $status", entity.remotePath)
            assertEquals("IMG_77.jpg", entity.name)
        }
    }

    @Test
    fun `regression - a reused MediaStore id in another folder is pending for every excluded or gone status`() = runTest {
        val rows = recordedExcludedAndGone()
        dao.applyScan("media", rows.map { (id, _) -> scanned(id, size = 200, modified = 2_000).copy(relativePath = "Camera/IMG_$id.jpg") }) { true }
        rows.forEach { (id, status) ->
            val entity = dao.get("media:$id")!!
            assertEquals("status before: $status", BackupStatus.PENDING, entity.status)
            assertNull("sha256 before: $status", entity.sha256)
            assertNull("remotePath before: $status", entity.remotePath)
        }
    }

    @Test
    fun `an edit in place keeps the status of an excluded or NAS gone file`() = runTest {
        val rows = recordedExcludedAndGone().filter { it.second != BackupStatus.BOTH_GONE }
        dao.applyScan("media", rows.map { (id, _) -> scanned(id, size = 200, modified = 2_000) }) { true }
        rows.forEach { (id, status) ->
            val entity = dao.get("media:$id")!!
            assertEquals("status: $status", status, entity.status)
            assertEquals("size: $status", 200L, entity.size)
        }
    }

    @Test
    fun `a rename without content change keeps the status of every excluded or gone file`() = runTest {
        val rows = recordedExcludedAndGone()
        dao.applyScan("media", rows.map { (id, _) -> scanned(id, name = "renamed_$id.jpg") }) { true }
        rows.forEach { (id, status) ->
            val entity = dao.get("media:$id")!!
            // A BOTH_GONE file that is on the phone again becomes NAS_GONE; that rule is unchanged.
            val expected = if (status == BackupStatus.BOTH_GONE) BackupStatus.NAS_GONE else status
            assertEquals("status: $status", expected, entity.status)
            assertEquals("renamed_$id.jpg", entity.name)
            assertEquals("sha$id", entity.sha256)
            assertEquals("/p/$id.jpg", entity.remotePath)
        }
    }

    @Test
    fun `by remote path finds all files sharing a nas file`() = runTest {
        dao.applyScan("media", listOf(scanned(1), scanned(2), scanned(3))) { true }
        dao.markDone("media:1", "abc", "/p/a.jpg", at = 9)
        dao.markDone("media:2", "abc", "/p/a.jpg", at = 9)
        dao.markDone("media:3", "def", "/p/b.jpg", at = 9)
        assertEquals(setOf("media:1", "media:2"), dao.byRemotePath("/p/a.jpg").map { it.key }.toSet())
    }

    @Test
    fun `content index entry can be deleted by path`() {
        val index = RoomUploadIndex(db.contentIndex())
        index.record("abc", "/p/a.jpg", 10, null)
        index.record("def", "/p/b.jpg", 10, null)
        db.contentIndex().deleteByPath("/p/a.jpg")
        assertNull(index.findPath("abc"))
        assertEquals("/p/b.jpg", index.findPath("def"))
    }

    @Test
    fun `room upload index stores and finds content`() {
        val index = RoomUploadIndex(db.contentIndex())
        assertNull(index.findPath("abc"))
        index.record("abc", "/photo/2026/03/a.jpg", 10, null)
        index.record("abc", "/photo/2026/04/a.jpg", 10, null)
        assertEquals("/photo/2026/04/a.jpg", index.findPath("abc"))
    }

    @Test
    fun `regression - recording content again never changes a known capture date`() = runTest {
        val index = RoomUploadIndex(db.contentIndex())
        index.record("abc", "/photo/2026/03/a.jpg", 10, 7_000)
        index.record("abc", "/photo/Camera/2026/03/a.jpg", 10, null)
        assertEquals(7_000L, db.contentIndex().find("abc")!!.capturedAt)
        assertEquals(mapOf("/photo/Camera/2026/03/a.jpg" to 7_000L), db.contentIndex().capturedAt(listOf("/photo/Camera/2026/03/a.jpg")))
        index.record("abc", "/photo/Camera/2026/03/a.jpg", 10, 8_000)
        assertEquals(7_000L, db.contentIndex().find("abc")!!.capturedAt)
        index.record("new", "/photo/Camera/2026/03/b.jpg", 10, 8_000)
        assertEquals(8_000L, db.contentIndex().find("new")!!.capturedAt)
    }

    @Test
    fun `capture dates come from the content index, else from the backed-up phone files, for many paths`() = runTest {
        dao.applyScan("media", listOf(scanned(1), scanned(2))) { true }
        dao.markDone("media:1", "abc", "/p/a.jpg", at = 9)
        dao.markDone("media:2", "def", "/p/b.jpg", at = 9)
        db.contentIndex().put("abc", "/p/a.jpg", 1, 42)
        db.contentIndex().put("def", "/p/b.jpg", 1, null)
        val paths = (1..1000).map { "/p/other/$it.jpg" } + listOf("/p/a.jpg", "/p/b.jpg", "/p/c.jpg")

        assertEquals(mapOf("/p/a.jpg" to 42L, "/p/b.jpg" to 5_002L), db.contentIndex().capturedAt(paths))
    }

    @Test
    fun `known capture date comes from the content first, then from the NAS path`() = runTest {
        dao.applyScan("media", listOf(scanned(1))) { true }
        dao.markDone("media:1", "old", "/p/a.jpg", at = 9)
        assertEquals(5_001L, db.contentIndex().knownCapturedAt("new", "/p/a.jpg"))
        db.contentIndex().put("other", "/p/a.jpg", 1, 42)
        assertEquals(42L, db.contentIndex().knownCapturedAt("new", "/p/a.jpg"))
        db.contentIndex().put("new", "/p/elsewhere.jpg", 1, 7)
        assertEquals(7L, db.contentIndex().knownCapturedAt("new", "/p/a.jpg"))
        db.contentIndex().put("dateless", "/p/a.jpg", 1, null)
        assertEquals(42L, db.contentIndex().knownCapturedAt("dateless", "/p/a.jpg"))
        assertNull(db.contentIndex().knownCapturedAt("none", "/p/none.jpg"))
    }

    @Test
    fun `search match is saved only for a free record with the same file`() = runTest {
        dao.applyScan("media", listOf(scanned(1), scanned(2), scanned(3), scanned(4), scanned(5))) { true }
        dao.markExcluded("media:2")
        dao.markDone("media:3", "other", "/p/elsewhere.jpg", at = 9)
        dao.upsert(listOf(dao.get("media:4")!!.copy(status = BackupStatus.NAS_GONE)))

        assertEquals(true, dao.saveFound(scanned(1), "abc", "/p/a.jpg"))
        assertEquals(false, dao.saveFound(scanned(2), "abc", "/p/a.jpg"))
        assertEquals(false, dao.saveFound(scanned(3), "abc", "/p/a.jpg"))
        assertEquals(false, dao.saveFound(scanned(4), "abc", "/p/a.jpg"))
        // The phone file changed after it was hashed.
        assertEquals(false, dao.saveFound(scanned(5, modified = 2_000), "abc", "/p/a.jpg"))
        // Not yet scanned: a new record.
        assertEquals(true, dao.saveFound(scanned(6), "abc", "/p/a.jpg"))

        val saved = dao.get("media:1")!!
        assertEquals(BackupStatus.DONE, saved.status)
        assertEquals("abc", saved.sha256)
        assertEquals("/p/a.jpg", saved.remotePath)
        assertEquals(BackupStatus.EXCLUDED, dao.get("media:2")!!.status)
        assertEquals("/p/elsewhere.jpg", dao.get("media:3")!!.remotePath)
        assertEquals(BackupStatus.NAS_GONE, dao.get("media:4")!!.status)
        assertEquals(BackupStatus.PENDING, dao.get("media:5")!!.status)
        assertEquals(BackupStatus.DONE, dao.get("media:6")!!.status)
    }

    @Test
    fun `search match is not saved while an import holds the content`() = runTest {
        dao.applyScan("media", listOf(scanned(1), scanned(9))) { true }
        dao.upsert(listOf(dao.get("media:9")!!.copy(key = "${IMPORTED_PREFIX}9", status = BackupStatus.EXCLUDED, sha256 = "abc")))

        assertEquals(false, dao.saveFound(scanned(1), "abc", "/p/a.jpg"))
        assertEquals(BackupStatus.PENDING, dao.get("media:1")!!.status)
    }

    @Test
    fun `regression - a backup in an earlier NAS folder does not make a missing file with a copy in the folder set now forgotten`() = runTest {
        val inNasRoot = { e: BackupFileEntity -> e.remotePath?.startsWith("/new/") == true }
        suspend fun resolved(gone: String, vararg done: String): Boolean {
            dao.delete(dao.bySource("media").map { it.key })
            dao.applyScan("media", (1..1 + done.size).map { scanned(it) }) { true }
            dao.markDone("media:1", "abc", gone, at = 9)
            dao.upsert(listOf(dao.get("media:1")!!.copy(status = BackupStatus.PHONE_GONE)))
            done.forEachIndexed { i, path ->
                dao.upsert(listOf(dao.get("media:${i + 2}")!!.copy(status = BackupStatus.DONE, sha256 = "abc", remotePath = path)))
            }
            val before = dao.bySource("media")
            val kept = listOf<suspend () -> Unit>(
                { dao.applyScan("media", done.indices.map { scanned(it + 2) }, inNasRoot = inNasRoot) },
                { dao.forgetTrashed(emptyList(), inNasRoot) },
                { dao.settle(emptyList(), emptyList(), inNasRoot) },
            ).map { step ->
                dao.upsert(before)
                step()
                dao.get("media:1") != null
            }
            assertEquals(1, kept.distinct().size)
            return !kept.first()
        }

        assertEquals(false, resolved("/new/a.jpg", "/old/b.jpg"))
        assertTrue(resolved("/new/a.jpg", "/old/b.jpg", "/new/c.jpg"))
        assertTrue(resolved("/old/a.jpg", "/old/b.jpg"))
        assertTrue(resolved("/old/a.jpg", "/new/b.jpg"))
    }

    private suspend fun lockPhone(vararg keys: String) = keys.forEach { db.locks().lock(LockEntity(LockScope.PHONE, it)) }

    private suspend fun phoneLocks() = db.locks().locked(LockScope.PHONE).first().sorted()

    /** A row with content "same", backed up to [path] unless its status says otherwise. */
    private fun same(id: Int, status: BackupStatus = BackupStatus.DONE, path: String = "/p/$id.jpg", lastError: String? = null) =
        scannedRow(id).copy(status = status, sha256 = "same", remotePath = path, lastError = lastError)

    @Test
    fun `regression - a restored photo takes over the lock in the transaction that records it, or nothing changes`() = runTest {
        val gone = same(1, BackupStatus.PHONE_GONE)
        dao.upsert(listOf(gone))
        lockPhone("media:1")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_lock BEFORE UPDATE ON locks BEGIN SELECT RAISE(ABORT, 'no lock move'); END")

        val failed = runCatching { dao.recordRestored(same(50, path = "/p/1.jpg")) }.exceptionOrNull()

        assertTrue("$failed", failed is SQLException)
        assertEquals(listOf(gone), dao.bySource("media"))
        assertEquals(listOf("media:1"), phoneLocks())

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_lock")
        dao.recordRestored(same(50, path = "/p/1.jpg"))
        assertEquals(listOf("media:50"), dao.bySource("media").map { it.key })
        assertEquals(listOf("media:50"), phoneLocks())
    }

    @Test
    fun `regression - the locks of missing photos go to the identical photo that is backed up`() = runTest {
        val gone = listOf(same(1, BackupStatus.PHONE_GONE), same(2, BackupStatus.BOTH_GONE), same(3))
        dao.upsert(gone + scannedRow(9))
        lockPhone("media:1", "media:2", "media:3")

        dao.markDone("media:9", "same", "/p/9.jpg", at = 9)

        assertEquals(listOf("media:3", "media:9"), dao.bySource("media").map { it.key }.sorted())
        // The lock of the identical photo that is still on the phone stays.
        assertEquals(listOf("media:3", "media:9"), phoneLocks())
    }

    @Test
    fun `regression - the lock of a missing photo goes to the identical photo that is copied to another NAS folder`() = runTest {
        dao.upsert(listOf(same(1, BackupStatus.PHONE_GONE, "/new/1.jpg"), same(9, path = "/old/9.jpg")))
        lockPhone("media:1")

        dao.markCopied("media:9", "/old/9.jpg", "same", "/new/9.jpg", at = 9)

        assertNull(dao.get("media:1"))
        assertEquals(listOf("media:9"), phoneLocks())
    }

    @Test
    fun `a missing photo that is not resolved keeps its lock`() = runTest {
        dao.upsert(listOf(same(1, BackupStatus.PHONE_GONE), same(9, BackupStatus.EXCLUDED)))
        lockPhone("media:1")

        dao.markDone("media:9", "same", "/p/9.jpg", at = 9)

        assertEquals(BackupStatus.PHONE_GONE, dao.get("media:1")!!.status)
        assertEquals(listOf("media:1"), phoneLocks())
    }

    @Test
    fun `regression - the lock of a photo that disappears goes to one identical photo that is still on the phone`() = runTest {
        dao.upsert(listOf(same(1), same(3), same(2)))
        lockPhone("media:1")

        dao.applyScan("media", listOf(scanned(2), scanned(3))) { true }

        assertNull(dao.get("media:1"))
        assertEquals(listOf("media:2"), phoneLocks())
    }

    @Test
    fun `regression - the lock goes to the identical photo whose backup in the folder set now resolved the missing one`() = runTest {
        dao.upsert(listOf(same(1, path = "/new/1.jpg"), same(2, path = "/old/2.jpg"), same(3, path = "/new/3.jpg")))
        lockPhone("media:1")

        dao.applyScan("media", listOf(scanned(2), scanned(3))) { it.remotePath!!.startsWith("/new/") }

        assertNull(dao.get("media:1"))
        assertEquals(listOf("media:3"), phoneLocks())
    }

    @Test
    fun `a delete in the app never locks an identical photo, also when a lock came in between`() = runTest {
        dao.upsert(listOf(same(1), same(2)))
        dao.forgetTrashed(listOf("media:1")) { true }
        assertNull(dao.get("media:1"))
        assertEquals(emptyList<String>(), phoneLocks())

        dao.upsert(listOf(same(1)))
        lockPhone("media:1")
        dao.forgetTrashed(listOf("media:1")) { true }
        assertNull(dao.get("media:1"))
        assertTrue("media:2" !in phoneLocks())

        // Trashed without an identical photo on the phone, which is backed up later.
        dao.upsert(listOf(same(1, BackupStatus.PHONE_GONE, lastError = DELETED_IN_APP), scannedRow(9)))
        dao.markDone("media:9", "same", "/p/9.jpg", at = 9)
        assertNull(dao.get("media:1"))
        assertTrue("media:9" !in phoneLocks())

        // Also after the user saw that its NAS copy is gone too.
        dao.upsert(listOf(same(1, BackupStatus.BOTH_GONE, lastError = DELETED_IN_APP_ACKNOWLEDGED), scannedRow(8)))
        lockPhone("media:1")
        dao.markDone("media:8", "same", "/p/8.jpg", at = 9)
        assertNull(dao.get("media:1"))
        assertTrue("media:8" !in phoneLocks())
    }

    @Test
    fun `regression - a photo the user unlocked is not locked again by a scan or a backup`() = runTest {
        // Missing photo 1 stays: the only identical photo is backed up in an earlier NAS folder.
        val inNasRoot = { e: BackupFileEntity -> e.remotePath?.startsWith("/new/") == true }
        dao.upsert(listOf(same(1, BackupStatus.PHONE_GONE, "/new/1.jpg"), same(9, path = "/old/9.jpg"), same(5, path = "/old/5.jpg")))
        lockPhone("media:1", "media:9", "media:5")

        db.locks().unlock(LockScope.PHONE, "media:9")
        assertEquals(listOf("media:5"), phoneLocks())

        dao.applyScan("media", listOf(scanned(9), scanned(5)), inNasRoot = inNasRoot)
        assertEquals(BackupStatus.PHONE_GONE, dao.get("media:1")!!.status)
        dao.markCopied("media:9", "/old/9.jpg", "same", "/new/9.jpg", at = 9)
        dao.applyScan("media", listOf(scanned(9), scanned(5)), inNasRoot = inNasRoot)

        assertNull(dao.get("media:1"))
        assertEquals(listOf("media:5"), phoneLocks())
    }

    /** A file in a chosen folder with the content of [same]. */
    private fun sameInFolder(status: BackupStatus) = same(7, status).copy(key = "folder:x:7", source = "folder:x")

    @Test
    fun `regression - a file in a chosen folder does not resolve a missing photo with the same content or take its lock`() = runTest {
        val gone = listOf(same(1, BackupStatus.PHONE_GONE), same(2, BackupStatus.BOTH_GONE).copy(key = "${IMPORTED_PREFIX}media:2"))
        dao.upsert(gone + sameInFolder(BackupStatus.PENDING))
        lockPhone("media:1", "${IMPORTED_PREFIX}media:2")

        dao.markDone("folder:x:7", "same", "/p/7.jpg", at = 9)
        dao.markCopied("folder:x:7", "/p/7.jpg", "same", "/new/7.jpg", at = 10)

        assertEquals("/new/7.jpg", dao.get("folder:x:7")!!.remotePath)
        assertEquals(gone.toSet(), dao.bySource("media").toSet())
        assertEquals(listOf("${IMPORTED_PREFIX}media:2", "media:1"), phoneLocks())

        // A photo resolves both, also the imported one.
        dao.upsert(listOf(scannedRow(9)))
        dao.markDone("media:9", "same", "/p/9.jpg", at = 11)
        assertEquals(listOf("media:9"), dao.bySource("media").map { it.key })
        assertEquals(listOf("media:9"), phoneLocks())
    }

    @Test
    fun `regression - a restored photo does not resolve a missing file from a chosen folder`() = runTest {
        val gone = sameInFolder(BackupStatus.PHONE_GONE)
        dao.upsert(listOf(gone, same(1, BackupStatus.PHONE_GONE)))

        dao.recordRestored(same(50, path = "/p/1.jpg"))

        assertEquals(gone, dao.get("folder:x:7"))
        assertNull(dao.get("media:1"))
    }

    @Test
    fun `regression - a photo that disappears adds no lock when an identical photo is locked already`() = runTest {
        dao.upsert(listOf(same(1), same(2), same(3), same(4)))
        lockPhone("media:1", "media:3")

        dao.applyScan("media", listOf(scanned(2), scanned(3))) { true }

        assertEquals(listOf("media:2", "media:3"), dao.bySource("media").map { it.key }.sorted())
        assertEquals(listOf("media:3"), phoneLocks())
    }

    @Test
    fun `regression - photos that disappear without a lock need no lock update`() = runTest {
        db.close()
        val updates = java.util.concurrent.atomic.AtomicInteger()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback({ sql, _ -> if (sql.startsWith("UPDATE OR REPLACE locks")) updates.incrementAndGet() }, { it.run() })
            .build()
        dao.upsert(listOf(same(1), same(2), same(3), same(4)))
        lockPhone("media:1")

        dao.applyScan("media", listOf(scanned(2))) { true }

        assertEquals(listOf("media:2"), dao.bySource("media").map { it.key })
        assertEquals(listOf("media:2"), phoneLocks())
        assertEquals(1, updates.get())
    }

    @Test
    fun `regression - an excluded photo that changed loses its old hash, so unlocking it leaves the older version locked`() = runTest {
        dao.upsert(listOf(same(1, BackupStatus.PHONE_GONE), same(9, BackupStatus.EXCLUDED), same(8, BackupStatus.EXCLUDED)))
        lockPhone("media:1", "media:9")

        dao.applyScan("media", listOf(scanned(9, size = 200), scanned(8))) { true }
        db.locks().unlock(LockScope.PHONE, "media:9")

        assertEquals(BackupStatus.EXCLUDED, dao.get("media:9")!!.status)
        assertNull(dao.get("media:9")!!.sha256)
        assertEquals("same", dao.get("media:8")!!.sha256)
        assertEquals(listOf("media:1"), phoneLocks())
    }

    @Test
    fun `unlocking a photo without known content leaves other locks alone`() = runTest {
        dao.upsert(listOf(scannedRow(1).copy(status = BackupStatus.BOTH_GONE), scannedRow(9)))
        lockPhone("media:1", "media:9")

        db.locks().unlock(LockScope.PHONE, "media:9")

        assertEquals(listOf("media:1"), phoneLocks())
    }

    private suspend fun changedDoc(): BackupFileEntity {
        val file = ScannedFile("folder:x:1", "folder:x", "content://docs/1", "a.pdf", "a.pdf", 100, 1_000, 5_000)
        dao.applyScan("folder:x", listOf(file)) { true }
        dao.markDone(file.key, "old", "/f/a.pdf", at = 9)
        dao.applyScan("folder:x", listOf(file.copy(size = 200, modifiedAt = 2_000))) { true }
        return dao.get(file.key)!!
    }

    @Test
    fun `a changed file from a chosen folder keeps the evidence of its older copy until it is backed up, a photo does not`() = runTest {
        val row = changedDoc()
        assertEquals(listOf(BackupStatus.PENDING, "old", "/f/a.pdf"), listOf(row.status, row.sha256, row.remotePath))
        val again = ScannedFile(row.key, row.source, row.uri, row.name, row.relativePath, 300, 3_000, 5_000)
        dao.markFailed(row.key, "disk full")
        dao.applyScan("folder:x", listOf(again)) { true }
        assertEquals(listOf(300L, "old", "/f/a.pdf"), dao.get(row.key)!!.let { listOf(it.size, it.sha256, it.remotePath) })

        backedUp(1)
        dao.applyScan("media", listOf(scanned(1, size = 200, modified = 2_000))) { true }
        assertEquals(listOf(BackupStatus.PENDING, null, null), dao.get("media:1")!!.let { listOf(it.status, it.sha256, it.remotePath) })
    }

    @Test
    fun `other content at the path of an older copy takes that evidence and the file keeps waiting`() = runTest {
        val row = changedDoc()
        dao.markFailed(row.key, "disk full")
        dao.upsert(listOf(scannedRow(9)))
        dao.markDone("media:9", "new", "/f/a.pdf", at = 9)
        val after = dao.get(row.key)!!
        assertEquals(listOf(BackupStatus.FAILED, null, null, "disk full"), listOf(after.status, after.sha256, after.remotePath, after.lastError))
    }

    @Test
    fun `regression - a waiting changed file is no phone copy of the NAS file of its older version`() = runTest {
        val row = changedDoc()
        assertEquals(emptyList<String>(), dao.urisFor("/f/a.pdf"))
        dao.markFailed(row.key, "disk full")
        assertEquals(emptyList<String>(), dao.urisFor("/f/a.pdf"))
        dao.markDone(row.key, "new", "/f/a.pdf", at = 9)
        assertEquals(listOf(row.uri), dao.urisFor("/f/a.pdf"))
    }

    @Test
    fun `the hash of an older copy is not known content of this phone`() = runTest {
        changedDoc()
        backedUp(1)
        assertEquals(listOf("sha1"), db.imports().knownSha256())
    }
}
