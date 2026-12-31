// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.media.NasDeleter
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class NasDeleteRunnerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val name = "runner-${System.nanoTime()}.db"
    private lateinit var db: BackupDatabase
    private lateinit var identity: InstallIdentity
    private lateinit var queue: NasDeleteQueue
    private val nas = FakeNas()
    private val path = "/photo/Camera/2026/12/a.jpg"
    private val content = byteArrayOf(1, 2, 3)
    private val uri = "content://media/1"
    private val before = PhoneItemState(trashed = false, size = 3, modifiedAt = 10)
    private val phone = mutableMapOf(uri to before.copy(trashed = true))
    private var settings = NasSettings(listOf(NasAddress("nas.local")), "w", "p", photoBaseDir = "/photo")
    private var connect: () -> RemoteFs = { nas.connect() }
    private var removes = 0
    private val reported = mutableListOf<String>()
    private var remove: (RemoteFs, String) -> Boolean = { remote, p -> NasDeleter().deleteSoleCopy(remote, p) {} }
    private var gateOpen = true
    private val scanLock = Mutex()
    private val nasLock = Mutex()

    @Before
    fun setUp() {
        db = Room.databaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java, name)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()
        identity = InstallIdentity(tmp.newFolder("install"), syncDir = {})
        queue = NasDeleteQueue(db, identity, scope = { settings.deleteScope() }, phoneStates = { uris -> phone.filterKeys { it in uris } })
        nas.put(path, content)
    }

    @After
    fun tearDown() = db.close()

    private fun runner(runLock: Mutex = Mutex()): NasDeleteRunner {
        val executor = DeleteExecutor(db, deleteOnNas = { _, _ -> }, existsOnNas = { true }, trashPhone = { false }, settings = { settings })
        return NasDeleteRunner(
            queue, identity, settings = { settings }, connect = { connect() }, forget = executor::forgetSent,
            gate = { if (gateOpen) AutoCloseable {} else null }, runLock = runLock, mediaScanLock = scanLock, nasLock = nasLock,
            phoneStates = { uris -> phone.filterKeys { it in uris } },
            remove = { remote, p ->
                removes++
                remove(remote, p)
            },
            nasRemoved = { reported += it },
            pollMs = 10, stallMs = 300, hashLimitMs = { 10_000 }, opMs = 300,
        )
    }

    /** A BOTH delete whose phone item Android trashed: it waits for the NAS. */
    private suspend fun queued(): String {
        db.files().upsert(
            listOf(
                BackupFileEntity(
                    key = "media:1", source = "media", uri = uri, name = "a.jpg", relativePath = "DCIM/Camera", size = 3,
                    modifiedAt = 10, capturedAt = 1, status = BackupStatus.PHONE_GONE, sha256 = Sha256.of(content), remotePath = path,
                    lastError = DELETED_IN_APP,
                ),
            ),
        )
        val item = ArmItem(
            path, Sha256.of(content), 3, "a.jpg", 1, AfterNasDelete.BACK_UP_AGAIN, listOf(ArmMember("media:1", uri, "r1", before)),
        )
        val id = queue.arm("approval", settings.deleteScope(), listOf(item)).armed.getValue(path)
        queue.onTrashResult("r1", ok = true, states = phone)
        return id
    }

    private suspend fun intent() = queue.intents.first().single()

    @Test
    fun `a queued delete removes the NAS file after the whole content was checked and forgets its rows`() = runBlocking<Unit> {
        queued()

        assertEquals(NasDeleteRun(ended = 1, wait = null), runner().run())

        assertTrue(path !in nas.files)
        assertEquals(IntentState.DONE, intent().state)
        assertTrue(intent().sent)
        assertNull(db.files().get("media:1"))
        assertEquals(1, removes)
    }

    @Test
    fun `an acknowledged queued remove reports its NAS path once`() = runBlocking<Unit> {
        queued()

        runner().run()
        assertEquals(NasDeleteRun(ended = 0, wait = null), runner().run())

        assertEquals(listOf(path), reported)
    }

    @Test
    fun `a refused queued remove reports no NAS path`() = runBlocking<Unit> {
        queued()
        remove = { remote, p ->
            val refusing = object : RemoteFs by remote {
                override fun removeFile(path: String) = throw RemoveRefusedException("permission denied")
            }
            NasDeleter().deleteSoleCopy(refusing, p) {}
        }

        runner().run()

        assertTrue(path in nas.files)
        assertEquals(emptyList<String>(), reported)
    }

    @Test
    fun `a queued delete the NAS cannot be reached for reports no NAS path`() = runBlocking<Unit> {
        queued()
        connect = { throw IOException("unreachable") }

        assertEquals(NasDeleteRun(ended = 0, wait = WaitReason.OFFLINE), runner().run())

        assertTrue(path in nas.files)
        assertEquals(emptyList<String>(), reported)
    }

    @Test
    fun `a queued remove without the NAS's answer reports no NAS path`() = runBlocking<Unit> {
        queued()
        remove = { remote, p ->
            val lostAnswer = object : RemoteFs by remote {
                override fun removeFile(path: String) {
                    remote.removeFile(path)
                    throw IOException("connection dropped")
                }
            }
            NasDeleter().deleteSoleCopy(lostAnswer, p) {}
        }

        runner().run()

        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.SENT_UNKNOWN, intent().let { it.state to it.note })
        assertEquals(emptyList<String>(), reported)
    }

    @Test
    fun `a remove without the NAS's answer needs review and is never sent again`() = runBlocking<Unit> {
        queued()
        remove = { _, _ -> throw IOException("connection dropped") }

        assertEquals(NasDeleteRun(ended = 1, wait = null), runner().run())
        assertEquals(NasDeleteRun(ended = 0, wait = null), runner().run())

        assertEquals(1, removes)
        assertEquals(IntentState.NEEDS_REVIEW, intent().state)
        assertEquals(IntentNote.SENT_UNKNOWN, intent().note)
    }

    @Test
    fun `a NAS file with other content, another size or none at all is never removed`() = runBlocking<Unit> {
        queued()
        nas.put(path, byteArrayOf(9, 9, 9))
        runner().run()
        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.HASH_CHANGED, intent().let { it.state to it.note })

        assertEquals(CloseResult.CLOSED, queue.closeReview(intent().id, ReviewDecision.KEEP_NAS))
        val second = queued()
        nas.put(path, byteArrayOf(1, 2, 3, 4))
        runner().run()
        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.NAS_CHANGED, queue.intents.first().single { it.id == second }.let { it.state to it.note })

        assertEquals(0, removes)
        assertTrue(path in nas.files)
    }

    @Test
    fun `a missing NAS file is not taken as deleted, and a missing base folder means the NAS is offline`() = runBlocking<Unit> {
        queued()
        nas.dirs.remove("/photo")
        assertEquals(NasDeleteRun(ended = 0, wait = WaitReason.OFFLINE), runner().run())
        assertEquals(IntentState.WAITING, intent().state)

        nas.dirs += "/photo"
        nas.files.remove(path)
        assertEquals(NasDeleteRun(ended = 1, wait = null), runner().run())
        assertEquals(IntentState.ABSENT_NO_REMOVE, intent().state)
        assertEquals(0, removes)
        // Only the NAS's acknowledgement forgets the rows.
        assertEquals(path, db.files().get("media:1")!!.remotePath)
    }

    @Test
    fun `a delete approved for another NAS, a phone item back from the trash, other content at its URI or a refused login sends nothing`() = runBlocking<Unit> {
        val first = queued()
        settings = settings.copy(addresses = listOf(NasAddress("other.local")))
        runner().run()
        assertEquals(IntentState.BLOCKED to IntentNote.SCOPE_CHANGED, intent().let { it.state to it.note })

        assertEquals(CancelResult.Cancelled, queue.cancel(first))
        settings = settings.copy(addresses = listOf(NasAddress("nas.local")))
        val second = queued()
        // The user took the phone item out of Android's trash.
        phone[uri] = before
        runner().run()
        assertEquals(IntentState.CANCELLED to IntentNote.PHONE_RESTORED, queue.intents.first().single { it.id == second }.let { it.state to it.note })

        phone[uri] = before.copy(trashed = true)
        val third = queued()
        connect = { throw AuthenticationFailedException("wrong password") }
        runner().run()
        assertEquals(IntentState.BLOCKED to IntentNote.NEEDS_USER, queue.intents.first().single { it.id == third }.let { it.state to it.note })

        assertEquals(CancelResult.Cancelled, queue.cancel(third))
        connect = { nas.connect() }
        val fourth = queued()
        // The phone item's URI now shows other content: that is no proof the original came back.
        phone[uri] = before.copy(size = 9)
        runner().run()
        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.PHONE_NOT_TRASHED, queue.intents.first().single { it.id == fourth }.let { it.state to it.note })

        assertEquals(0, removes)
        assertTrue(path in nas.files)
    }

    @Test
    fun `a queued delete at or below the shared folder sends nothing until that folder is elsewhere`() = runBlocking<Unit> {
        queued()
        var connects = 0
        connect = { connects++; nas.connect() }
        // The last one is invalid: any file may be in it.
        listOf("/photo/camera", "/photo", path, "/photo/../x").forEach {
            settings = settings.copy(sharedDir = it)
            assertEquals(it, NasDeleteRun(ended = 1, wait = null), runner().run())
            assertEquals(it, IntentState.BLOCKED to IntentNote.IN_SHARED_FOLDER, intent().let { i -> i.state to i.note })
        }
        assertEquals(0, connects)
        assertEquals(0, removes)
        assertTrue(path in nas.files)

        settings = settings.copy(sharedDir = "/photos")
        runner().run()
        assertEquals(IntentState.DONE, intent().state)
    }

    @Test
    fun `a shared folder set while a queued delete is checked still stops its remove`() = runBlocking<Unit> {
        queued()
        connect = {
            // After the claim, before the remove is recorded as sent.
            settings = settings.copy(sharedDir = "/photo/Camera")
            nas.connect()
        }

        assertEquals(NasDeleteRun(ended = 1, wait = null), runner().run())

        assertEquals(IntentState.BLOCKED to IntentNote.IN_SHARED_FOLDER, intent().let { it.state to it.note })
        assertFalse(intent().sent)
        assertEquals(0, removes)
        assertTrue(path in nas.files)
    }

    @Test
    fun `a phone item in the trash with another size or date is no proof of the original and sends nothing`() = runBlocking<Unit> {
        queued()
        // The original came back outside the app, was changed and trashed again: only the new content is in the trash.
        phone[uri] = before.copy(trashed = true, modifiedAt = 99)

        assertEquals(NasDeleteRun(ended = 1, wait = null), runner().run())

        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.REF_CHANGED, intent().let { it.state to it.note })
        assertEquals(0, removes)
        assertTrue(path in nas.files)
    }

    @Test
    fun `an unreachable NAS, a pending update or other work leaves the delete waiting`() = runBlocking<Unit> {
        queued()
        nas.failConnects = 1
        assertEquals(NasDeleteRun(ended = 0, wait = WaitReason.OFFLINE), runner().run())
        assertEquals(IntentState.WAITING, intent().state)

        gateOpen = false
        assertEquals(NasDeleteRun(ended = 0, wait = WaitReason.UPDATE_PENDING), runner().run())
        gateOpen = true
        val busy = Mutex().also { it.lock() }
        assertEquals(NasDeleteRun(ended = 0, wait = WaitReason.BUSY), runner(runLock = busy).run())

        assertEquals(IntentState.WAITING, intent().state)
        assertEquals(0, removes)
    }

    @Test
    fun `a NAS read that hangs is stopped by closing the connection and tried later`() = runBlocking<Unit> {
        queued()
        val hanging = Hanging(nas.connect())
        connect = { hanging }

        val started = System.nanoTime()
        assertEquals(NasDeleteRun(ended = 0, wait = WaitReason.BACKOFF), runner().run())

        assertTrue(System.nanoTime() - started < 5_000_000_000L)
        assertEquals(0L, hanging.closed.count)
        assertTrue(!scanLock.isLocked && !nasLock.isLocked)
        assertEquals(IntentState.WAITING, intent().state)
        assertEquals(0, removes)
        assertTrue(path in nas.files)
    }

    @Test
    fun `a remove whose answer is lost on the connection needs review and leaves the rows to the user`() = runBlocking<Unit> {
        queued()
        remove = { remote, p ->
            val lostAnswer = object : RemoteFs by remote {
                override fun removeFile(path: String) {
                    remote.removeFile(path)
                    throw IOException("connection dropped")
                }
            }
            NasDeleter().deleteSoleCopy(lostAnswer, p) {}
        }

        assertEquals(NasDeleteRun(ended = 1, wait = null), runner().run())

        assertEquals(1, removes)
        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.SENT_UNKNOWN, intent().let { it.state to it.note })
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `a queued remove the NAS refused keeps the file, needs review and is not sent again`() = runBlocking<Unit> {
        queued()
        remove = { remote, p ->
            val refusing = object : RemoteFs by remote {
                override fun removeFile(path: String) = throw RemoveRefusedException("permission denied")
            }
            NasDeleter().deleteSoleCopy(refusing, p) {}
        }

        assertEquals(NasDeleteRun(ended = 1, wait = null), runner().run())
        assertEquals(NasDeleteRun(ended = 0, wait = null), runner().run())

        assertEquals(1, removes)
        assertTrue(path in nas.files)
        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.SENT_UNKNOWN, intent().let { it.state to it.note })
        assertEquals(BackupStatus.PHONE_GONE to path, db.files().get("media:1")!!.let { it.status to it.remotePath })
    }

    @Test
    fun `a remove the NAS never answers is sent once, needs review and gives the locks back in time`() = runBlocking<Unit> {
        queued()
        val never = CountDownLatch(1)
        remove = { _, _ ->
            never.await()
            true
        }
        val runLock = Mutex()

        val started = System.nanoTime()
        assertEquals(NasDeleteRun(ended = 1, wait = null), runner(runLock).run())

        // One NAS call deadline (300 ms) for the remove and one for the close, with room for a slow test machine.
        assertTrue(System.nanoTime() - started < 5_000_000_000L)
        assertTrue(!runLock.isLocked && !scanLock.isLocked && !nasLock.isLocked)
        assertEquals(IntentState.NEEDS_REVIEW to IntentNote.SENT_UNKNOWN, intent().let { it.state to it.note })
        assertTrue(intent().sent)
        assertEquals(NasDeleteRun(ended = 0, wait = null), runner().run())
        assertEquals(1, removes)
        never.countDown()
    }

    @Test
    fun `a restore that starts while the NAS file is read stops the delete before anything is sent`() = runBlocking<Unit> {
        val id = queued()
        val paused = AtomicBoolean(false)
        val hanging = Hanging(nas.connect()) {
            if (!paused.getAndSet(true)) runBlocking { queue.pauseForRestore(listOf(path)) }
        }
        connect = { hanging }

        assertEquals(NasDeleteRun(ended = 0, wait = null), runner().run())

        assertEquals(0L, hanging.closed.count)
        assertEquals(IntentState.BLOCKED to IntentNote.RESTORE_QUEUED, intent().let { it.state to it.note })
        assertTrue(!intent().sent)
        assertEquals(0, removes)
        // The restore failed: the request stays paused for the user and is never cancelled as restored.
        assertEquals(NasDeleteRun(ended = 0, wait = null), runner().run())
        assertEquals(IntentState.BLOCKED, queue.intents.first().single { it.id == id }.state)
        assertTrue(path in nas.files)
    }

    /** A NAS connection whose reads hang until it is closed, like a stalled SFTP channel. */
    private class Hanging(private val fs: RemoteFs, private val onRead: () -> Unit = {}) : RemoteFs by fs {
        val closed = CountDownLatch(1)

        override fun openRead(path: String, offset: Long): InputStream = object : InputStream() {
            override fun read(): Int = read(ByteArray(1), 0, 1)

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                onRead()
                closed.await()
                throw IOException("connection closed")
            }
        }

        override fun close() {
            closed.countDown()
            fs.close()
        }
    }
}
