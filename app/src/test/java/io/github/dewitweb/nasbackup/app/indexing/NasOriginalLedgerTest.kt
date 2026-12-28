// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class NasOriginalLedgerTest {
    private lateinit var db: BackupDatabase
    private val ledger get() = db.nasOriginals()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun close() = db.close()

    @Test
    fun `protects source target and containing folders without blocking sibling`() {
        ledger.protect("host-a", "/photo", listOf("/photo/2026/a.jpg"))
        assertTrue(ledger.blocks("/photo/2026/a.jpg", false))
        assertTrue(ledger.blocks("/photo/2026", true))
        assertTrue(ledger.blocks("/", true))
        assertFalse(ledger.blocks("/photo/2026", false))
        assertFalse(ledger.blocks("/photo/2026/a.jpg2", true))
    }

    @Test
    fun `portable restrictions add without importing host trust`() {
        ledger.protect("host-a", "/photo", listOf("/photo/a.jpg"))
        ledger.importRestrictions(listOf(NasOriginal("another-host", "/other", "/other/b.jpg")))
        assertTrue(ledger.blocks("/photo/a.jpg", false))
        assertTrue(ledger.blocks("/other/b.jpg", false))
        assertFalse(ledger.blocks("/other/c.jpg", false))
        assertTrue(ledger.all().any { it.host.isEmpty() && it.path == "/other/b.jpg" })
    }

    @Test
    fun `managed file stays mutation protected while its current content is checked`() {
        val run = NasIndexRun("run", "scope", "/photo", "/photo", 1)
        val path = "/photo/managed.jpg"
        ledger.recordManaged(NasManagedUpload("scope", path, "sha", 3, 1000))
        assertTrue(db.nasIndex().start(run))
        assertTrue(db.nasIndex().claim(run.id, run.generation, "attempt") == 1)
        assertTrue(db.nasIndex().saveFolder(run.id, run.binding(), "attempt", NasIndexFolder("/photo", emptyList(), listOf(path))))
        assertTrue(ledger.hasRestrictions())
        assertTrue(ledger.blocks(path, false))
        val file = NasIndexFile(path, RemoteNode(RemoteNodeType.FILE, 3, Instant.ofEpochSecond(1)), "sha")
        assertTrue(db.nasIndex().saveFile(run.id, run.binding(), "attempt", file))
        assertFalse(ledger.blocks(path, false))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects imported traversal outside its root`() {
        ledger.importRestrictions(listOf(NasOriginal("", "/photo", "/photo/../private")))
    }
}
