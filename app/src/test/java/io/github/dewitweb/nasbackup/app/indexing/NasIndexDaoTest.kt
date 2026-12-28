// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class NasIndexDaoTest {
    private lateinit var db: BackupDatabase
    private val dao get() = db.nasIndex()
    private val run = NasIndexRun("run", "address\nuser\nhost-pin\n/photos\n", "/photos", "/photos/album", 7)
    private val binding get() = run.binding()
    private val node = RemoteNode(RemoteNodeType.FILE, 3, Instant.ofEpochSecond(1))

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries().build()
        assertTrue(dao.start(run))
        assertEquals(1, dao.claim(run.id, run.generation, "first"))
    }

    @After fun tearDown() = db.close()

    @Test fun `same hash retains distinct paths and checkpoints`() {
        val folder = NasIndexFolder(run.selectedRoot, emptyList(), listOf("/photos/album/a.jpg", "/photos/album/b.jpg"))
        assertTrue(dao.saveFolder(run.id, binding, "first", folder))
        for (path in folder.files) assertTrue(dao.saveFile(run.id, binding, "first", NasIndexFile(path, node, "same")))
        assertEquals(2L, dao.count(run.scope, "/photos"))
        assertEquals(folder.files, dao.candidates(run.scope, "/photos", "same").map { it.path })
        assertTrue(dao.finish(run.id, binding, "first"))
    }

    @Test fun `new attempt and cancellation block stale checkpoint`() {
        val folder = NasIndexFolder(run.selectedRoot, listOf("/photos/album/child"), emptyList())
        assertEquals(1, dao.claim(run.id, run.generation, "second"))
        assertFalse(dao.saveFolder(run.id, binding, "first", folder))
        assertEquals(run.selectedRoot, dao.next(run.id)!!.path)
        assertEquals(1, dao.pause(run.id, run.generation, "CANCELLED"))
        assertFalse(dao.saveFolder(run.id, binding, "second", folder))
        assertEquals(1, dao.resume(run.id, run.generation))
        assertEquals(1, dao.claim(run.id, run.generation, "third"))
        assertTrue(dao.saveFolder(run.id, binding, "third", folder))
        assertEquals("/photos/album/child", dao.next(run.id)!!.path)
    }

    @Test fun `incomplete run never retires existing paths`() {
        val path = "/photos/album/a.jpg"
        assertTrue(dao.saveFolder(run.id, binding, "first", NasIndexFolder(run.selectedRoot, emptyList(), listOf(path))))
        assertTrue(dao.saveFile(run.id, binding, "first", NasIndexFile(path, node, "sha")))
        assertTrue(dao.finish(run.id, binding, "first"))
        val next = run.copy(id = "next", generation = 8)
        assertTrue(dao.start(next))
        assertEquals(1, dao.claim(next.id, next.generation, "next attempt"))
        assertEquals(1, dao.pause(next.id, next.generation, "UNREADABLE"))
        assertEquals(1L, dao.count(run.scope, "/photos"))
    }

    @Test fun `only a successfully listed directory retires its missing direct files`() {
        val path = "/photos/album/a.jpg"
        assertTrue(dao.saveFolder(run.id, binding, "first", NasIndexFolder(run.selectedRoot, emptyList(), listOf(path))))
        assertTrue(dao.saveFile(run.id, binding, "first", NasIndexFile(path, node, "sha")))
        assertTrue(dao.finish(run.id, binding, "first"))
        val next = run.copy(id = "next", generation = 8)
        assertTrue(dao.start(next))
        assertEquals(1, dao.claim(next.id, next.generation, "second"))
        assertTrue(dao.saveFolder(next.id, next.binding(), "second", NasIndexFolder(next.selectedRoot, emptyList(), emptyList())))
        assertEquals(0L, dao.count(run.scope, "/photos"))
    }

    @Test fun `discard retains indexed files and pending restrictions and invalidates late workers`() {
        val saved = "/photos/album/saved.jpg"
        val pending = "/photos/album/pending.jpg"
        assertTrue(dao.saveFolder(run.id, binding, "first", NasIndexFolder(run.selectedRoot, emptyList(), listOf(saved, pending))))
        db.nasOriginals().protect("host-pin", "/photos", listOf(saved))
        db.nasOriginals().recordManaged(NasManagedUpload(run.scope, pending, "sha", 3, 1000))
        assertTrue(dao.saveFile(run.id, binding, "first", NasIndexFile(saved, node, "sha")))
        assertEquals(1, dao.pause(run.id, run.generation, "UNREADABLE"))
        val other = run.copy(id = "other", selectedRoot = "/photos/other", generation = 8)
        assertFalse(dao.start(other))
        assertTrue(dao.discard(run.id, run.generation))
        assertEquals(null, dao.run(run.id))
        assertEquals(null, dao.next(run.id))
        assertEquals(1L, dao.count(run.scope, "/photos"))
        assertEquals(setOf(NasOriginal("host-pin", "/photos", saved), NasOriginal("host-pin", "/photos", pending)),
            db.nasOriginals().all().toSet())
        assertFalse(dao.saveFile(run.id, binding, "first", NasIndexFile(pending, node, "sha")))
        assertFalse(dao.saveFolder(run.id, binding, "first", NasIndexFolder(run.selectedRoot, emptyList(), listOf(pending))))
        assertEquals(0, dao.claim(run.id, run.generation, "late"))
        assertTrue(dao.start(other))
        assertEquals(0, dao.pause(run.id, run.generation, "CANCELLED"))
        assertEquals("QUEUED", dao.run(other.id)!!.state)
    }

    @Test fun `complete parent listing retires missing subtrees without touching matching sibling or restrictions`() {
        val oldDir = "/photos/album/Trip"
        val sibling = "/photos/album/Trips"
        val old = "$oldDir/nested/a.jpg"
        val kept = "$sibling/b.jpg"
        assertTrue(dao.saveFolder(run.id, binding, "first", NasIndexFolder(run.selectedRoot, listOf(oldDir, sibling), emptyList())))
        assertTrue(dao.saveFolder(run.id, binding, "first", NasIndexFolder(oldDir, listOf("$oldDir/nested"), emptyList())))
        assertTrue(dao.saveFolder(run.id, binding, "first", NasIndexFolder("$oldDir/nested", emptyList(), listOf(old))))
        assertTrue(dao.saveFolder(run.id, binding, "first", NasIndexFolder(sibling, emptyList(), listOf(kept))))
        assertTrue(dao.saveFile(run.id, binding, "first", NasIndexFile(old, node, "same")))
        assertTrue(dao.saveFile(run.id, binding, "first", NasIndexFile(kept, node, "same")))
        db.nasOriginals().protect("host-pin", "/photos", listOf(old))
        assertTrue(dao.finish(run.id, binding, "first"))

        val partial = run.copy(id = "partial", generation = 8)
        assertTrue(dao.start(partial))
        assertEquals(1, dao.claim(partial.id, partial.generation, "partial"))
        assertEquals(1, dao.pause(partial.id, partial.generation, "UNREADABLE"))
        assertEquals(2L, dao.count(run.scope, "/photos"))
        assertTrue(dao.discard(partial.id, partial.generation))

        val next = run.copy(id = "next", generation = 9)
        val moved = "/photos/album/NewTrip/a.jpg"
        assertTrue(dao.start(next))
        assertEquals(1, dao.claim(next.id, next.generation, "next"))
        assertTrue(dao.saveFolder(next.id, next.binding(), "next", NasIndexFolder(next.selectedRoot, listOf(sibling, "/photos/album/NewTrip"), emptyList())))
        assertEquals(listOf(kept), dao.candidates(run.scope, "/photos", "same").map { it.path })
        assertTrue(dao.saveFolder(next.id, next.binding(), "next", NasIndexFolder("/photos/album/NewTrip", emptyList(), listOf(moved))))
        assertTrue(dao.saveFile(next.id, next.binding(), "next", NasIndexFile(moved, node, "same")))
        assertEquals(setOf(kept, moved), dao.candidates(run.scope, "/photos", "same").map { it.path }.toSet())
        assertTrue(db.nasOriginals().blocks(old, false))
    }
}
