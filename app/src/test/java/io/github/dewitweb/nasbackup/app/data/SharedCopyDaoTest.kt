// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import android.database.sqlite.SQLiteConstraintException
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
class SharedCopyDaoTest {
    private lateinit var db: BackupDatabase
    private val dao get() = db.sharedCopies()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private fun copy(id: String, at: Long = 1, sha256: String = "sha") = SharedCopyEntity(
        id = id, partId = "part-$id", sourceKey = "media:1", host = "SHA256:x", sharedDir = "/photos", sha256 = sha256, size = 3,
        name = "a.jpg", capturedAt = 5, yearFolder = "2026", folder = "20261231", createdAt = at, updatedAt = at,
    )

    private suspend fun enqueue(vararg copies: SharedCopyEntity) = dao.enqueue(copies.toList())

    private fun count() = db.query("SELECT COUNT(*) FROM shared_copies", null).use { it.moveToFirst(); it.getInt(0) }

    @Test
    fun `an approved copy that waits is not queued twice, any other target, content or name is its own copy`() = runTest {
        enqueue(copy("1"), copy("2"))
        enqueue(copy("3", at = 9))
        assertEquals(1, count())
        assertEquals(copy("1"), dao.get("1"))

        enqueue(
            copy("a").copy(host = "other"), copy("b").copy(sharedDir = "/other"), copy("c").copy(yearFolder = "2025"),
            copy("d").copy(folder = "20261231 party"), copy("e", sha256 = "other"), copy("f").copy(name = "b.jpg"),
        )
        assertEquals(7, count())
    }

    @Test
    fun `approving a failed copy or one without source again keeps its part and takes the new source and date`() = runTest {
        enqueue(copy("1"), copy("2", sha256 = "sha2"))
        for (id in listOf("1", "2")) assertEquals(1, dao.recordLost(id, 2, 7, 1))
        assertEquals(1, dao.markFailed("1", "offline", 2))
        assertEquals(1, dao.markSourceGone("2", "changed", 2))
        assertNull(dao.nextPending())

        enqueue(copy("8", at = 3).copy(sourceKey = "media:8", capturedAt = 6), copy("9", at = 3, sha256 = "sha2").copy(sourceKey = null))

        assertEquals(2, count())
        assertEquals(copy("1", at = 3).copy(sourceKey = "media:8", capturedAt = 6), dao.get("1"))
        assertEquals(copy("2", at = 3, sha256 = "sha2").copy(sourceKey = null), dao.get("2"))
    }

    @Test
    fun `a finished copy can be shared again and keeps its record`() = runTest {
        enqueue(copy("1"))
        dao.markDone("1", "/photos/2026/20261231/a.jpg", null, 2)
        val done = dao.get("1")

        enqueue(copy("2", at = 3), copy("3", at = 3))

        assertEquals(done, dao.get("1"))
        assertEquals("2", dao.nextPending()!!.id)
        assertEquals(2, count())
        // A failure of the second copy is resumed, not added as a third.
        dao.markFailed("2", "offline", 4)
        enqueue(copy("4", at = 5))
        assertEquals("part-2", dao.nextPending()!!.partId)
        assertEquals(2, count())
    }

    @Test
    fun `regression - an approval that cannot be stored completely queues nothing`() = runTest {
        val error = runCatching { enqueue(copy("1"), copy("1", sha256 = "sha2")) }
        assertTrue(error.isFailure)
        assertEquals(0, count())
    }

    @Test
    fun `regression - two copies never share a part and a refused one leaves the whole approval out`() = runTest {
        enqueue(copy("1"))
        val error = runCatching { enqueue(copy("2", sha256 = "s2"), copy("3", sha256 = "s3").copy(partId = "part-1")) }
        assertTrue("${error.exceptionOrNull()}", error.exceptionOrNull() is SQLiteConstraintException)
        assertEquals(1, count())
        assertEquals(copy("1"), dao.get("1"))
    }

    @Test
    fun `only a new copy can be queued`() = runTest {
        val finished = SharedCopyState.entries.filter { it != SharedCopyState.PENDING }.map { copy("2", sha256 = "s2").copy(state = it) }
        for (bad in finished + copy("2", sha256 = "s2").copy(finalPath = "/photos/a.jpg")) {
            val error = runCatching { enqueue(copy("1"), bad) }
            assertTrue("$bad", error.exceptionOrNull() is IllegalArgumentException)
            assertEquals(0, count())
        }
    }

    @Test
    fun `approving again never changes a waiting or finished copy`() = runTest {
        enqueue(copy("1"), copy("2", sha256 = "s2"))
        dao.markDone("2", "/photos/a.jpg", null, 2)
        val before = listOf("1", "2").map { dao.get(it) }

        assertEquals(listOf(0, 0), listOf("1", "2").map { dao.approveAgain(it, "media:9", 9, 9, 9) })

        assertEquals(before, listOf("1", "2").map { dao.get(it) })
    }

    @Test
    fun `queueing tells per approved copy what happened, in order`() = runTest {
        enqueue(copy("w", sha256 = "waits"), copy("f", sha256 = "failed"), copy("g", sha256 = "gone"), copy("d", sha256 = "done"))
        dao.markFailed("f", "offline", 2)
        dao.markSourceGone("g", "changed", 2)
        dao.markDone("d", "/photos/a.jpg", null, 2)

        val approved = listOf("waits", "failed", "new", "gone", "done", "new").mapIndexed { i, sha -> copy("n$i", at = 3, sha256 = sha) }

        assertEquals(
            listOf(
                EnqueueResult.ALREADY_WAITING, EnqueueResult.APPROVED_AGAIN, EnqueueResult.ADDED,
                EnqueueResult.APPROVED_AGAIN, EnqueueResult.ADDED, EnqueueResult.ALREADY_WAITING,
            ),
            dao.enqueue(approved),
        )
        assertEquals(copy("w", sha256 = "waits"), dao.get("w"))
    }

    @Test
    fun `the longest waiting copy is next until it is finished, also among copies of one approval`() = runTest {
        enqueue(copy("c", at = 2, sha256 = "s1"), copy("b", at = 2, sha256 = "s2"), copy("z", at = 1, sha256 = "s3"))
        val order = buildList {
            while (true) {
                val next = dao.nextPending() ?: break
                assertEquals(next, dao.nextPending())
                add(next.id)
                dao.markFailed(next.id, "x", 3)
            }
        }
        assertEquals(listOf("z", "b", "c"), order)
    }

    @Test
    fun `a late worker cannot change a copy that is no longer waiting`() = runTest {
        enqueue(copy("1"), copy("2", sha256 = "s2"), copy("3", sha256 = "s3"))
        dao.markDone("1", "/photos/a.jpg", "time not set", 2)
        dao.markFailed("2", "settings changed", 2)
        dao.markSourceGone("3", "changed", 2)
        val before = listOf("1", "2", "3").map { dao.get(it) }
        assertEquals("time not set", before[0]!!.timeProblem)

        for (id in listOf("1", "2", "3")) {
            assertEquals(0, dao.markDone(id, "/late.jpg", null, 9))
            assertEquals(0, dao.markFailed(id, "late", 9))
            assertEquals(0, dao.markSourceGone(id, "late", 9))
            assertEquals(0, dao.recordLost(id, 1, 9, 1))
        }

        assertEquals(before, listOf("1", "2", "3").map { dao.get(it) })
    }

    @Test
    fun `retry queues only a failed copy and keeps its part`() = runTest {
        enqueue(copy("1"), copy("2", sha256 = "s2"), copy("3", sha256 = "s3"), copy("4", sha256 = "s4"))
        dao.recordLost("1", 2, 7, 1)
        dao.markFailed("1", "offline", 2)
        dao.markDone("2", "/photos/a.jpg", null, 2)
        dao.markSourceGone("3", "changed", 2)

        assertEquals(listOf(1, 0, 0, 0), listOf("1", "2", "3", "4").map { dao.retry(it, 3) })

        assertEquals(copy("1").copy(updatedAt = 3), dao.get("1"))

        dao.recordLost("1", 2, 7, 1)
        dao.markFailed("1", "offline", 4)
        assertEquals(1, dao.retryContent("SHA256:x", "/photos", "sha", 5))
        assertEquals(copy("1").copy(updatedAt = 5), dao.get("1"))
    }

    @Test
    fun `the status of a content is waiting first, else its latest result in this shared folder`() = runTest {
        suspend fun status() = dao.observeStatus("SHA256:x", "/photos").first().associate { it.sha256 to (it.state to it.error) }
        enqueue(copy("1"), copy("2").copy(folder = "20261230"), copy("3", sha256 = "s3").copy(sharedDir = "/other"))
        dao.markDone("1", "/photos/a.jpg", null, 5)
        assertEquals(mapOf("sha" to (SharedCopyState.PENDING to null)), status())
        dao.markFailed("2", "offline", 6)
        assertEquals(mapOf("sha" to (SharedCopyState.FAILED to "offline")), status())
        dao.retry("2", 7)
        dao.markDone("2", "/photos/b.jpg", null, 8)
        assertEquals(mapOf("sha" to (SharedCopyState.DONE to null)), status())
    }

    private suspend fun states(vararg ids: String) = ids.map { dao.get(it)!!.state }

    private suspend fun retryAll(at: Long) = dao.retryContent("SHA256:x", "/photos", "sha", at)

    @Test
    fun `regression - a failed copy approved for another folder does not come back in the first one`() = runTest {
        enqueue(copy("1"), copy("d").copy(folder = "20261229"), copy("o", sha256 = "other"))
        dao.markFailed("1", "offline", 2)
        dao.markDone("d", "/photos/2026/20261229/a.jpg", null, 2)
        dao.markFailed("o", "offline", 2)
        val done = dao.get("d")

        enqueue(copy("2", at = 3).copy(folder = "20261231 party"))
        assertEquals(listOf(SharedCopyState.SOURCE_GONE, SharedCopyState.PENDING, SharedCopyState.FAILED), states("1", "2", "o"))
        dao.markFailed("2", "offline", 4)
        assertEquals(1, retryAll(5))
        assertEquals(listOf(SharedCopyState.SOURCE_GONE, SharedCopyState.PENDING), states("1", "2"))
        assertEquals(done, dao.get("d"))

        // Back to the first folder: that approval is the latest then, with its own part.
        dao.markFailed("2", "offline", 6)
        enqueue(copy("3", at = 7))
        dao.markFailed("1", "offline", 8)
        assertEquals(1, retryAll(9))
        assertEquals(listOf(SharedCopyState.PENDING, SharedCopyState.SOURCE_GONE), states("1", "2"))
    }

    @Test
    fun `regression - a copy that was running at a later approval is left alone and not retried after it`() = runTest {
        suspend fun status() = dao.observeStatus("SHA256:x", "/photos").first().single().state
        enqueue(copy("1"))
        val running = dao.get("1")
        enqueue(copy("2", at = 3).copy(folder = "20261231 party"))
        assertEquals(running, dao.get("1"))
        dao.markDone("2", "/photos/2026/20261231 party/a.jpg", null, 4)
        dao.markFailed("1", "offline", 5)
        assertEquals(SharedCopyState.DONE, status())
        assertEquals(0, retryAll(6))
    }

    @Test
    fun `regression - of one approval for two folders the failed copy is told, also when the other one is done later`() = runTest {
        suspend fun status() = dao.observeStatus("SHA256:x", "/photos").first().single().state
        enqueue(copy("1"), copy("2").copy(folder = "20261231 party"))
        dao.markFailed("1", "offline", 2)
        dao.markDone("2", "/photos/2026/20261231 party/a.jpg", null, 3)
        assertEquals(SharedCopyState.FAILED, status())
        assertEquals(1, retryAll(4))
        dao.markDone("1", "/photos/2026/20261231/a.jpg", null, 5)
        assertEquals(SharedCopyState.DONE, status())
    }

    @Test
    fun `retrying everything takes the latest approval of each content in this shared folder only`() = runTest {
        enqueue(copy("old"), copy("b", sha256 = "s2"), copy("done", sha256 = "s3"), copy("x", sha256 = "s4").copy(sharedDir = "/other"))
        enqueue(copy("new", at = 3).copy(folder = "20261231 party"))
        dao.markDone("new", "/photos/2026/20261231 party/a.jpg", null, 4)
        dao.markDone("done", "/photos/a.jpg", null, 4)
        for (id in listOf("old", "b", "x")) dao.markFailed(id, "offline", 5)

        assertEquals(1, dao.retryAll("SHA256:x", "/photos", 6))

        assertEquals(
            listOf(SharedCopyState.FAILED, SharedCopyState.DONE, SharedCopyState.PENDING, SharedCopyState.DONE, SharedCopyState.FAILED),
            states("old", "new", "b", "done", "x"),
        )
    }

    @Test
    fun `one approval for two folders is retried in both, and only the folders of waiting and failed copies are told`() = runTest {
        suspend fun open() = dao.openFolders("SHA256:x", "/photos").map { it.folder to it.state }.toSet()
        enqueue(copy("1"), copy("2").copy(folder = "20261231 party"), copy("3").copy(host = "other", folder = "x"))
        assertEquals(setOf("20261231" to SharedCopyState.PENDING, "20261231 party" to SharedCopyState.PENDING), open())
        for (id in listOf("1", "2")) dao.markFailed(id, "offline", 2)
        assertEquals(setOf("20261231" to SharedCopyState.FAILED, "20261231 party" to SharedCopyState.FAILED), open())
        assertEquals(2, retryAll(3))
        for (id in listOf("1", "2")) dao.markDone(id, "/photos/$id.jpg", null, 4)
        assertTrue(open().isEmpty())
    }
}
