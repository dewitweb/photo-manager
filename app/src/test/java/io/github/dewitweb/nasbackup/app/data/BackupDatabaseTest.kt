// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertEquals(2, dao.applyScan("media", listOf(scanned(1), scanned(2))))
        assertEquals(listOf("media:2", "media:1"), dao.pending().map { it.key })
    }

    @Test
    fun `unchanged done files stay done`() = runTest {
        dao.applyScan("media", listOf(scanned(1)))
        dao.markDone("media:1", "abc", "/photo/2026/03/IMG_1.jpg", at = 9)
        assertEquals(0, dao.applyScan("media", listOf(scanned(1))))
        val entity = dao.get("media:1")!!
        assertEquals(BackupStatus.DONE, entity.status)
        assertEquals("/photo/2026/03/IMG_1.jpg", entity.remotePath)
    }

    @Test
    fun `regression - modified file is backed up again`() = runTest {
        dao.applyScan("media", listOf(scanned(1)))
        dao.markDone("media:1", "abc", "/p", at = 9)
        assertEquals(1, dao.applyScan("media", listOf(scanned(1, size = 200, modified = 2_000))))
        val entity = dao.get("media:1")!!
        assertEquals(BackupStatus.PENDING, entity.status)
        assertNull(entity.sha256)
    }

    @Test
    fun `rename only updates metadata and keeps done state`() = runTest {
        dao.applyScan("media", listOf(scanned(1)))
        dao.markDone("media:1", "abc", "/p", at = 9)
        dao.applyScan("media", listOf(scanned(1, name = "renamed.jpg")))
        val entity = dao.get("media:1")!!
        assertEquals("renamed.jpg", entity.name)
        assertEquals(BackupStatus.DONE, entity.status)
    }

    @Test
    fun `files deleted locally are forgotten only for the scanned source`() = runTest {
        dao.applyScan("media", listOf(scanned(1), scanned(2)))
        dao.upsert(listOf(BackupFileEntity("folder:x:1", "folder:x", "content://docs/1", "a.pdf", "a.pdf", 1, 1, 1)))
        dao.applyScan("media", listOf(scanned(2)))
        assertNull(dao.get("media:1"))
        assertEquals("a.pdf", dao.get("folder:x:1")!!.name)
    }

    @Test
    fun `large scans with many deletions work`() = runTest {
        dao.applyScan("media", (1..1_200).map { scanned(it) })
        dao.applyScan("media", listOf(scanned(1)))
        assertEquals(listOf("media:1"), dao.bySource("media").map { it.key })
    }

    @Test
    fun `failures count attempts and can be retried`() = runTest {
        dao.applyScan("media", listOf(scanned(1)))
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
        dao.applyScan("media", listOf(scanned(1), scanned(2), scanned(3)))
        dao.markDone("media:1", "a", "/p", 1)
        dao.markFailed("media:2", "x")
        val counts = dao.statusCounts().first().associate { it.status to it.count }
        assertEquals(mapOf(BackupStatus.DONE to 1, BackupStatus.FAILED to 1, BackupStatus.PENDING to 1), counts)
    }

    @Test
    fun `excluded file is not pending and stays excluded after it changed`() = runTest {
        dao.applyScan("media", listOf(scanned(1), scanned(2)))
        dao.markDone("media:1", "abc", "/p", at = 9)
        dao.markExcluded("media:1")
        assertEquals(listOf("media:2"), dao.pending().map { it.key })

        assertEquals(1, dao.applyScan("media", listOf(scanned(1, size = 200, modified = 2_000), scanned(2))))
        val entity = dao.get("media:1")!!
        assertEquals(BackupStatus.EXCLUDED, entity.status)
        assertEquals(200, entity.size)
        assertNull(entity.remotePath)
        assertEquals(listOf("media:2"), dao.pending().map { it.key })
    }

    @Test
    fun `by remote path finds all files sharing a nas file`() = runTest {
        dao.applyScan("media", listOf(scanned(1), scanned(2), scanned(3)))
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
        dao.applyScan("media", listOf(scanned(1), scanned(2)))
        dao.markDone("media:1", "abc", "/p/a.jpg", at = 9)
        dao.markDone("media:2", "def", "/p/b.jpg", at = 9)
        db.contentIndex().put("abc", "/p/a.jpg", 1, 42)
        db.contentIndex().put("def", "/p/b.jpg", 1, null)
        val paths = (1..1000).map { "/p/other/$it.jpg" } + listOf("/p/a.jpg", "/p/b.jpg", "/p/c.jpg")

        assertEquals(mapOf("/p/a.jpg" to 42L, "/p/b.jpg" to 5_002L), db.contentIndex().capturedAt(paths))
    }

    @Test
    fun `known capture date comes from the content first, then from the NAS path`() = runTest {
        dao.applyScan("media", listOf(scanned(1)))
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
}
