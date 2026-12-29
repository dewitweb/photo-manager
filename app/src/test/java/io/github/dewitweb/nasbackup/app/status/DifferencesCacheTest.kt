// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ApplicationProvider
import androidx.room.Room
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.IntentOrigin
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.delete.PendingNasDelete
import io.github.dewitweb.nasbackup.app.gallery.PhonePresenceIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DifferencesCacheTest {
    private val dir = File("build/differences-cache-tests/${UUID.randomUUID()}").apply { mkdirs() }
    private val file = File(dir, "comparison.json")
    private val row = BackupFileEntity(
        key = "a", source = "media", uri = "content://a", name = "a.jpg", relativePath = "DCIM/a.jpg",
        size = 10, modifiedAt = 20, capturedAt = 30, status = BackupStatus.PHONE_GONE,
        sha256 = "sha", remotePath = "/nas/a.jpg",
    )
    private val comparison = SavedComparison(
        "nas", 200, 100, mapOf("a" to SavedDiffRow(RowFingerprint.of(row), DiffSide.NAS_ONLY, DiffReason.PHONE_MISSING)),
    )

    @After
    fun cleanup() { dir.deleteRecursively() }

    @Test
    fun `restart restores display times and current queue but changed identities and scope stay unknown`() {
        DifferencesCache(file).write(comparison)
        val saved = DifferencesCache(file).read()!!
        val intent = PendingNasDelete(
            "request", listOf("a"), "/nas/a.jpg", "a.jpg", 30, IntentOrigin.NAS_ONLY,
            IntentState.WAITING, null, null, false, 1, 1,
        )
        fun build(r: BackupFileEntity, scope: String? = "nas", intents: List<PendingNasDelete> = emptyList()) =
            DifferencesIndex.saved(listOf(r), emptyList(), scope, intents, saved)

        val restored = build(row, intents = listOf(intent))
        assertTrue(restored.cached)
        assertEquals(200L, restored.checkedAt)
        assertEquals(100L, restored.scannedAt)
        assertEquals(DiffSide.NAS_ONLY, restored.entries.single().side)
        assertEquals("request", restored.entries.single().intentId)
        assertNull(build(row).entries.single().intentId)
        val changed = listOf(
            row.copy(source = "other"), row.copy(uri = "content://other"), row.copy(relativePath = "DCIM/b.jpg"),
            row.copy(size = 11), row.copy(modifiedAt = 21), row.copy(capturedAt = 31),
            row.copy(status = BackupStatus.DONE), row.copy(remotePath = "/nas/b.jpg"), row.copy(sha256 = "other"),
            row.copy(lastError = "deleted-in-app"),
        )
        changed.forEach { assertEquals(DiffSide.UNKNOWN, build(it).entries.single().side) }
        assertEquals(DiffSide.NAS_ONLY, build(row).entries.single().side)
        assertEquals(DiffCacheProblem.SCOPE_CHANGED, build(row, scope = "other").cacheProblem)
        assertEquals(DiffSide.UNKNOWN, build(row, scope = null).entries.single().side)
        val untracked = DifferencesIndex.saved(listOf(row), listOf(ContentIndexEntity("b", "/nas/b", 1, 1)), "nas", emptyList(), saved)
        assertEquals(DiffSide.UNKNOWN, untracked.entries.single { it.row == null }.side)
    }

    @Test
    fun `bad version malformed and oversized files report errors and do not become empty success`() {
        listOf("{", """{"version":2}""", """{"version":1} trailing""").forEach { text ->
            file.writeText(text)
            assertReadFails()
        }
        RandomAccessFile(file, "rw").use { it.setLength(DifferencesCache.MAX_BYTES.toLong() + 1) }
        assertReadFails()
    }

    @Test
    fun `a stored not backed up side is refused`() {
        listOf("/nas/a.jpg", null).forEach { path ->
            val pending = row.copy(status = BackupStatus.PENDING, sha256 = null, remotePath = path)
            DifferencesCache(file).write(
                comparison.copy(rows = mapOf("a" to SavedDiffRow(RowFingerprint.of(pending), DiffSide.NOT_BACKED_UP, null))),
            )
            assertReadFails()
        }
    }

    @Test
    fun `failed save retains old file and reports unsaved comparison`() = runBlocking {
        DifferencesCache(file).write(comparison)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val state = DifferencesCacheState(scope, DifferencesCache(file)::read) { throw IOException("disk full") }
            state.ready()
            state.save(comparison.copy(checkedAt = 300))
            assertEquals(DiffCacheProblem.WRITE, state.state.value.problem)
            assertEquals(comparison, state.state.value.saved)
            assertEquals(comparison, DifferencesCache(file).read())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `write row limit reports error without replacing the saved comparison`() {
        val cache = DifferencesCache(file)
        cache.write(comparison)
        val value = comparison.rows.getValue("a")
        val many = (0..DifferencesCache.MAX_ROWS).associate { it.toString() to value }
        assertTrue(runCatching { cache.write(comparison.copy(rows = many)) }.exceptionOrNull() is IOException)
        assertEquals(comparison, cache.read())
    }

    @Test
    fun `post scan drift cannot replace saved categories or original times`() = runBlocking {
        val cache = DifferencesCache(file)
        cache.write(comparison)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val state = DifferencesCacheState(scope, cache::read, cache::write)
        state.ready()
        val scanned = row.copy(status = BackupStatus.DONE)
        val phone = PhoneEvidence(1, 100, PhonePresenceIndex(setOf("/nas/a.jpg"), emptySet()),
            mapOf("a" to RowFingerprint.of(scanned)))
        val nas = NasEvidence("nas", 200, mapOf("a" to NasFact("a", "/nas/a.jpg", "sha", BackupStatus.DONE, true)))
        assertNotNull(DifferencesIndex.comparison(listOf(scanned), emptyList(), phone, nas, "nas"))
        val changes = listOf(
            listOf(scanned.copy(status = BackupStatus.PENDING, remotePath = null)),
            listOf(scanned.copy(uri = "content://changed")),
            listOf(scanned, scanned.copy(key = "b", uri = "content://b")),
            emptyList(),
        )
        try {
            changes.forEach { current ->
                assertEquals(false, state.saveIfComplete(current, emptyList(), phone, nas, "nas"))
                assertEquals(comparison, state.state.value.saved)
                assertEquals(comparison, cache.read())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `same count record and index changes reach observers`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            db.files().upsert(listOf(row))
            db.contentIndex().put("sha", "/old", 10, null)
            val files = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(10_000) { db.imports().observeFiles().first { it.singleOrNull()?.uri == "content://changed" } }
            }
            val index = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(10_000) { db.imports().observeIndex().first { it.singleOrNull()?.remotePath == "/new" } }
            }
            db.files().upsert(listOf(row.copy(uri = "content://changed")))
            db.contentIndex().put("sha", "/new", 10, null)
            assertEquals(1, files.await().size)
            assertEquals(1, index.await().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `startup load completes before a newer comparison is saved`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            var stored: SavedComparison? = comparison
            val state = DifferencesCacheState(scope, {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                comparison
            }, { stored = it })
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val newer = comparison.copy(checkedAt = 300)
            val save = async(Dispatchers.IO) { state.save(newer) }
            release.countDown()
            save.await()
            assertEquals(newer, stored)
            assertEquals(newer, state.state.value.saved)
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test
    fun `scope changed during a completed write never shows the saved classification as current proof`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val cache = DifferencesCache(file)
            val state = DifferencesCacheState(scope, cache::read) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                cache.write(it)
            }
            val save = async(Dispatchers.IO) { state.save(comparison) }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val currentScope = "other"
            release.countDown()
            save.await()
            val saved = cache.read()!!
            val other = DifferencesIndex.saved(listOf(row), emptyList(), currentScope, emptyList(), saved)
            assertEquals(DiffSide.UNKNOWN, other.entries.single().side)
            assertEquals(DiffCacheProblem.SCOPE_CHANGED, other.cacheProblem)
            val original = DifferencesIndex.saved(listOf(row), emptyList(), "nas", emptyList(), saved)
            assertTrue(original.cached)
            assertEquals(DiffSide.NAS_ONLY, original.entries.single().side)
            assertEquals(200L, original.checkedAt)
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    private fun assertReadFails() {
        val error = runCatching { DifferencesCache(file).read() }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error is IOException)
    }
}
