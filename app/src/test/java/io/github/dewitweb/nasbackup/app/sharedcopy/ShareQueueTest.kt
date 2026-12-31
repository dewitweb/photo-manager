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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
    private val needsUserSince = MutableStateFlow<Long?>(null)
    private var now = 5L
    private val queue = ShareQueue(f.copies, f.db.files(), settings, kick = { kicks++; kick() }, clock = { now }, needsUserSince = needsUserSince)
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
    fun `a phone file has the status of its content and the summary counts what waits and failed`() = runBlocking<Unit> {
        backedUp(1, 2, 3)
        assertNull(queue.statusOf("media:1").first())
        assertNull(queue.statusOf("media:9").first())
        assertEquals(ShareSummary(), queue.summary.first())
        queue.enqueue(target, listOf(item(1), item(2), item(3)))
        val ids = f.copies.pendingIds().associateBy { f.copies.get(it)!!.sourceKey }
        f.copies.markFailed(ids.getValue("media:1"), "NAS_ERROR", 6)
        f.copies.markFailed(ids.getValue("media:2"), "NAS_ERROR", 6)
        queue.wait.value = ShareWait.OFFLINE

        val status = ShareStatus(SharedCopyState.FAILED, ShareProblem.NAS_ERROR, false)
        assertEquals(SharePhotoStatus(Sha256.of(data(1)), status), queue.statusOf("media:1").first())
        assertEquals(ShareSummary(1, 2, ShareWait.OFFLINE, listOf(ShareProblem.NAS_ERROR)), queue.summary.first())

        assertEquals(2, queue.retryAll())
        assertEquals(0, queue.retryAll())
        assertEquals(2, kicks)
        assertEquals(3 to 0, queue.summary.first().let { it.waiting to it.failed })
    }

    @Test
    fun `regression - after a restart the summary still tells that the user must solve something, as long as that holds`() = runBlocking<Unit> {
        backedUp(1)
        queue.enqueue(target, listOf(item(1)))
        assertNull("not known", queue.wait.value)
        assertNull(queue.summary.first().wait)
        needsUserSince.value = 5
        assertEquals(ShareWait.NEEDS_USER, queue.summary.first().wait)
        now += ShareStarter.NEEDS_USER_PAUSE_MS - 50
        assertEquals("ends by itself", listOf(ShareWait.NEEDS_USER, null), withTimeout(10_000) { queue.summary.map { it.wait }.take(2).toList() })
        queue.wait.value = ShareWait.OFFLINE
        assertEquals("what the last run said goes first", ShareWait.OFFLINE, queue.summary.first().wait)
        queue.wait.value = null
        now += 50
        assertNull(queue.summary.first().wait)
    }

    @Test
    fun `failures for an earlier target stay visible until the user hides them, and what was copied stays recorded`() = runBlocking<Unit> {
        backedUp(1, 2, 3)
        queue.enqueue(target, listOf(item(1), item(2), item(3)))
        val ids = f.copies.pendingIds().associateBy { f.copies.get(it)!!.sourceKey }
        f.copies.markFailed(ids.getValue("media:1"), "FOLDER_CHANGED", 6)
        f.copies.markDone(ids.getValue("media:2"), "/photos/2026/20261231/2.jpg", null, 6)
        assertEquals("the target of now", 0, queue.summary.first().failedElsewhere)
        assertEquals(0, queue.dismissElsewhere())
        val rows = ids.values.map { f.copies.get(it)!! }

        for (changed in listOf(f.settings.copy(username = "other"), f.settings.copy(sharedDir = "/other"))) {
            settings.value = changed
            assertEquals(
                ShareSummary(failedElsewhere = 1, problemsElsewhere = listOf(ShareProblem.FOLDER_CHANGED), canDismissElsewhere = true), queue.summary.first(),
            )
        }
        assertEquals(1, queue.dismissElsewhere())
        assertEquals(ShareSummary(), queue.summary.first())
        assertEquals(
            rows.map { if (it.state == SharedCopyState.FAILED) it.copy(state = SharedCopyState.SOURCE_GONE) else it },
            ids.values.map { f.copies.get(it)!! },
        )
    }

    @Test
    fun `regression - with sharing off a failure cannot be hidden, and it can be retried once sharing is on again`() = runBlocking<Unit> {
        backedUp(1)
        queue.enqueue(target, listOf(item(1)))
        f.copies.markFailed(f.copies.pendingIds().single(), "NAS_ERROR", 6)

        settings.value = f.settings.copy(sharedDir = "")
        assertEquals(ShareSummary(failedElsewhere = 1, problemsElsewhere = listOf(ShareProblem.NAS_ERROR), canDismissElsewhere = false), queue.summary.first())
        assertEquals(0, queue.dismissElsewhere())

        settings.value = f.settings
        assertEquals(1, queue.summary.first().failed)
        assertEquals(1, queue.retryAll())
    }

    @Test
    fun `a backup on the NAS has the status of its content, unless its content is not known`() = runBlocking<Unit> {
        backedUp(1, 2)
        val path = "/photo/2026/12/1.jpg"
        assertNull(queue.statusOfBackup(path).first())
        queue.enqueue(target, listOf(item(1).copy(sourceKey = null)))
        val status = SharePhotoStatus(Sha256.of(data(1)), ShareStatus(SharedCopyState.PENDING, null, false))
        assertEquals(status, queue.statusOfBackup(path).first())
        assertNull(queue.statusOfBackup("/photo/2026/12/2.jpg").first())
        // A second record at the path says that it is another file.
        f.db.files().upsert(listOf(f.file(3, data(3)).copy(remotePath = path)))
        assertNull(queue.statusOfBackup(path).first())
    }

    @Test
    fun `photos of the same size are looked for only when the phone shows all photos`() {
        var readable = true
        var scans = 0
        val scanned = listOf(1L, 2L).map { ScannedFile("media:$it", "media", "content://media/$it", "$it.jpg", "$it.jpg", it, 1, 1) }
        val phone = MediaStoreSharePhone(
            scan = { scans++; scanned }, readable = { { _: BackupFileEntity -> readable } }, covers = { { true } }, originals = { true }, openFile = { error("not read") },
        )
        val list = SharePhoneList(phone)
        assertEquals(listOf("media:2"), list.sameSize("a.jpg", 2).map { it.key })
        assertEquals(listOf("media:1"), list.sameSize("a.jpg", 1).map { it.key })
        assertEquals(1, scans)
        readable = false
        assertTrue(runCatching { list.sameSize("a.jpg", 2) }.exceptionOrNull() is SecurityException)
        readable = true
        list.refresh()
        assertTrue(list.sameSize("a.jpg", 3).isEmpty())
        assertEquals(2, scans)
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
