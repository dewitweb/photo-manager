// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareFixture.Companion.data
import io.github.dewitweb.nasbackup.core.backup.Sha256
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareQueueTest {
    private val f = ShareFixture()
    private val settings = MutableStateFlow(f.settings)
    private var kicks = 0
    private var kick: () -> Unit = {}
    private val queue = ShareQueue(f.copies, f.db.files(), settings, kick = { kicks++; kick() }, clock = { 5 })
    private val target = ShareTarget(ShareFixture.HOST, "/photos")

    @After
    fun tearDown() = f.db.close()

    private fun item(n: Int, folder: String = "20261231", name: String = "$n.jpg") =
        ShareItem("media:$n", Sha256.of(data(n)).uppercase(), 1_000, name, ShareFixture.CAPTURED, folder.take(4), folder)

    private suspend fun backedUp(vararg n: Int) = f.db.files().upsert(n.map { f.file(it, data(it)) })

    @Test
    fun `approved photos with a backup are queued for the folder that was shown, the others are not`() = runBlocking<Unit> {
        backedUp(1, 2, 3)
        f.db.files().upsert(listOf(f.file(4, data(4)).copy(status = BackupStatus.NAS_GONE)))
        assertEquals(target, queue.target.first())

        val results = queue.enqueue(target, listOf(item(1), item(4), item(2, folder = "party"), item(3, name = ".x.jpg"), item(1)))

        assertEquals(
            listOf(
                ShareEnqueueResult.ADDED, ShareEnqueueResult.NOT_BACKED_UP, ShareEnqueueResult.INVALID, ShareEnqueueResult.INVALID,
                ShareEnqueueResult.ALREADY_WAITING,
            ),
            results,
        )
        val row = f.copies.get(f.copies.pendingIds().single())!!
        assertEquals(f.copy(1, data(1)).copy(id = row.id, partId = row.partId, createdAt = 5, updatedAt = 5), row)
        assertEquals(1, kicks)
    }

    @Test
    fun `nothing is queued for another target than the one that was shown or while sharing is off`() = runBlocking<Unit> {
        backedUp(1)
        for (changed in listOf(f.settings.copy(sharedDir = "/other"), f.settings.copy(hostKeyFingerprint = "SHA256:y"), f.settings.copy(username = "other"), f.settings.copy(sharedDir = ""))) {
            settings.value = changed
            assertEquals(listOf(ShareEnqueueResult.TARGET_CHANGED), queue.enqueue(target, listOf(item(1))))
        }
        assertNull(queue.target.first())
        assertEquals(0 to emptyList<String>(), kicks to f.copies.pendingIds())
    }

    @Test
    fun `the status names the problem and a retry waits again`() = runBlocking<Unit> {
        backedUp(1)
        kick = { throw IllegalStateException("no WorkManager") }
        queue.enqueue(target, listOf(item(1)))
        val sha = Sha256.of(data(1))
        val id = f.copies.pendingIds().single()
        f.copies.markFailed(id, ShareProblem.NAS_ERROR.stored("SFTP failure"), 6)
        assertEquals(mapOf(sha to ShareStatus(SharedCopyState.FAILED, ShareProblem.NAS_ERROR, false)), queue.statuses.first())

        assertEquals(1, queue.retry(sha))
        assertEquals(0, queue.retry(sha))
        assertEquals(mapOf(sha to ShareStatus(SharedCopyState.PENDING, null, false)), queue.statuses.first())
        assertEquals(2, kicks)

        f.copies.markFailed(id, "x", 7)
        settings.value = f.settings.copy(sharedDir = "/other")
        assertEquals(0, queue.retry(sha))
        assertTrue(queue.statuses.first().isEmpty())
    }

    @Test
    fun `photos of the same size are looked for only when the phone shows all photos`() {
        var readable = true
        val scanned = listOf(1L, 2L).map { ScannedFile("media:$it", "media", "content://media/$it", "$it.jpg", "$it.jpg", it, 1, 1) }
        val phone = MediaStoreSharePhone(
            scan = { scanned }, readable = { { _: BackupFileEntity -> readable } }, covers = { { true } }, originals = { true }, openFile = { error("not read") },
        )
        assertEquals(listOf("media:2"), phone.sameSize("a.jpg", 2).map { it.key })
        readable = false
        assertTrue(runCatching { phone.sameSize("a.jpg", 2) }.exceptionOrNull() is SecurityException)
    }

    @Test
    fun `one approval for two folders is one approval, also while the clock runs on`() = runBlocking<Unit> {
        backedUp(1)
        var now = 5L
        val ticking = ShareQueue(f.copies, f.db.files(), settings, kick = {}, clock = { now++ })
        ticking.enqueue(target, listOf(item(1), item(1, folder = "20261230")))
        for (id in f.copies.pendingIds()) f.copies.markFailed(id, "NAS_ERROR", now++)
        assertEquals(2, ticking.retry(Sha256.of(data(1))))
    }
}
