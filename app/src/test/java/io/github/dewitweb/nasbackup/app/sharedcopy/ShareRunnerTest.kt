// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.delete.DeleteDecision
import io.github.dewitweb.nasbackup.app.delete.DeleteExecutor
import io.github.dewitweb.nasbackup.app.delete.DeleteTarget
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareFixture.Companion.DAY
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareFixture.Companion.data
import io.github.dewitweb.nasbackup.core.backup.LocalFileException
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CountDownLatch

@RunWith(AndroidJUnit4::class)
class ShareRunnerTest {
    private val f = ShareFixture()
    private val nas get() = f.nas

    @After
    fun tearDown() = f.db.close()

    private fun run() = runBlocking { f.runner().run() }

    @Test
    fun `a photo that is in the backup already is copied with its date and changes no backup record`() = runBlocking<Unit> {
        val data = f.approved(1)
        val before = f.backupTables()

        assertEquals(ShareRun(shared = 1, failed = 0, waiting = 0), run())

        assertEquals(setOf("$DAY/1.jpg"), f.shared().keys)
        assertArrayEquals(data, nas.files["$DAY/1.jpg"])
        assertEquals(Instant.ofEpochMilli(ShareFixture.CAPTURED), nas.modifiedTimes["$DAY/1.jpg"])
        assertEquals("$DAY/1.jpg", f.copies.get("1")!!.finalPath)
        assertNull(f.copies.get("1")!!.timeProblem)
        assertEquals(before, f.backupTables())
        assertEquals(ShareRun(0, 0, 0), run())
    }

    @Test
    fun `a shared copy frees no delete of the phone file`() = runBlocking<Unit> {
        val data = f.approved(1)
        run()
        // The backup is gone; only the shared copy is left on the NAS.
        f.db.files().upsert(listOf(f.file(1, data).copy(status = BackupStatus.PENDING, sha256 = null, remotePath = null)))
        val executor = DeleteExecutor(f.db, { _, _ -> }, { true }, { true }, settings = { f.settings })

        assertEquals(DeleteDecision.NotOnNas, executor.decide(DeleteTarget.Phone(PhoneTarget("media:1", "content://media/1"))))
        assertFalse(f.settings.isInNasRoot("media", "$DAY/1.jpg"))
    }

    @Test
    fun `a file time that cannot be set is reported and the copy is done`() = runBlocking<Unit> {
        f.approved(1)
        nas.modifiedAtFailure = UnsupportedOperationException("no times")
        run()
        assertEquals(SharedCopyState.DONE to "no times", f.copies.get("1")!!.let { it.state to it.timeProblem })
    }

    private class Killed : Error("the process died")

    @Test
    fun `the process can die before or after every NAS call without loss or a second copy`() = runBlocking<Unit> {
        var calls = 0
        fun size() = 300_000
        f.approved(1, data(1, size()))
        f.before = { _, _, _ -> calls++ }
        run()
        assertTrue("$calls", calls > 10)

        for (afterCall in listOf(false, true)) for (at in 1..calls) {
            val phone = ShareFixture()
            try {
                val data = phone.approved(1, data(1, size()))
                var n = 0
                if (afterCall) phone.after = { _, _ -> if (++n == at) throw Killed() } else phone.before = { _, _, _ -> if (++n == at) throw Killed() }
                val died = runCatching { phone.runner().run() }.exceptionOrNull()
                assertTrue("$at $afterCall $died", generateSequence(died) { it.cause }.any { it is Killed })
                assertEquals(SharedCopyState.PENDING, phone.state(1))
                phone.before = { _, _, _ -> }
                phone.after = { _, _ -> }

                assertEquals("$at $afterCall", ShareRun(1, 0, 0), phone.runner().run())

                assertEquals("$at $afterCall", setOf("$DAY/1.jpg"), phone.shared().keys)
                assertArrayEquals(data, phone.nas.files["$DAY/1.jpg"])
                assertEquals("$DAY/1.jpg", phone.copies.get("1")!!.finalPath)
            } finally {
                phone.db.close()
            }
        }
    }

    @Test
    fun `another phone that takes the name with other content leaves both, with equal content one`() = runBlocking<Unit> {
        val own = f.approved(1)
        val other = byteArrayOf(9)
        f.before = { op, path, _ -> if (op == "rename" && path == "$DAY/1.jpg") nas.put(path, other) }
        run()
        assertEquals(setOf("$DAY/1.jpg", "$DAY/1 (1).jpg"), f.shared().keys)
        assertArrayEquals(other, nas.files["$DAY/1.jpg"])
        assertArrayEquals(own, nas.files["$DAY/1 (1).jpg"])
        assertEquals("$DAY/1 (1).jpg", f.copies.get("1")!!.finalPath)

        val same = f.approved(2)
        f.before = { op, path, _ -> if (op == "rename" && path == "$DAY/2.jpg") nas.put(path, same) }
        run()
        assertEquals(setOf("$DAY/1.jpg", "$DAY/1 (1).jpg", "$DAY/2.jpg"), f.shared().keys)
        assertEquals("$DAY/2.jpg", f.copies.get("2")!!.finalPath)
    }

    @Test
    fun `a name that is taken each time is tried three times more, then the next photo goes on`() = runBlocking<Unit> {
        f.approved(1)
        f.approved(2)
        var renames = 0
        f.before = { op, path, _ -> if (op == "rename" && path.startsWith("$DAY/1")) nas.put(path, byteArrayOf(renames++.toByte())) }

        assertEquals(ShareRun(1, 1, 0, firstProblem = ShareProblem.NAME_TAKEN), run())

        assertEquals(4, renames)
        assertEquals(SharedCopyState.FAILED to ShareProblem.NAME_TAKEN, f.state(1) to f.problem(1))
        assertEquals(SharedCopyState.DONE, f.state(2))
    }

    @Test
    fun `another error of the final rename is not tried again with a new name`() = runBlocking<Unit> {
        f.approved(1)
        var renames = 0
        f.before = { op, _, _ -> if (op == "rename") { renames++; throw RemoteFsException("permission denied") } }
        run()
        assertEquals(1, renames)
        assertEquals(SharedCopyState.FAILED to ShareProblem.NAS_ERROR, f.state(1) to f.problem(1))

        // The user tries again: the own part is used and nothing is left behind.
        f.before = { _, _, _ -> }
        f.copies.retry("1", 5)
        val written = nas.bytesWritten
        run()
        assertEquals(written, nas.bytesWritten)
        assertEquals(setOf("$DAY/1.jpg"), f.shared().keys)
    }

    @Test
    fun `files of other phones stay as they are`() = runBlocking<Unit> {
        val foreign = listOf("$DAY/.nas-backup-other.part", "$DAY/.nas-backup-old-0123456789abcdef", "$DAY/1.jpg")
        foreign.forEach { nas.put(it, byteArrayOf(7)) }
        f.approved(1)
        run()
        foreign.forEach { assertArrayEquals(it, byteArrayOf(7), nas.files[it]) }
        assertEquals(foreign.toSet() + "$DAY/1 (1).jpg", f.shared().keys)
    }

    @Test
    fun `a photo that changed after the approval leaves no folder`() = runBlocking<Unit> {
        f.approved(1)
        f.phone.content["content://media/1"] = data(5)
        nas.put("/photo/2026/12/1.jpg", data(5))
        run()
        assertEquals(SharedCopyState.SOURCE_GONE to ShareProblem.SOURCE_CHANGED, f.state(1) to f.problem(1))
        assertTrue(nas.dirs.none { it.startsWith("/photos/") })
        assertTrue(f.shared().isEmpty())
    }

    @Test
    fun `without access to photo locations other content does not mean that the photo changed`() = runBlocking<Unit> {
        f.approved(1)
        f.phone.content["content://media/1"] = data(5)
        f.phone.originals = false
        f.loseBackup(1)
        run()
        assertEquals(SharedCopyState.FAILED to ShareProblem.SOURCE_UNREADABLE, f.state(1) to f.problem(1))
    }

    @Test
    fun `a photo that moved is found by its content, among the records or on the phone`() = runBlocking<Unit> {
        val a = f.approved(1)
        val b = f.approved(2)
        f.phone.content.clear()
        f.phone.content["content://media/11"] = a
        f.phone.content["content://media/20"] = data(9)
        f.phone.content["content://media/22"] = b
        f.db.files().upsert(listOf(f.file(11, a)))
        f.phone.listed += listOf(f.file(20, data(9)), f.file(22, b)).map { it.copy(status = BackupStatus.PENDING, sha256 = null, remotePath = null) }

        assertEquals(ShareRun(2, 0, 0), run())

        assertArrayEquals(a, nas.files["$DAY/1.jpg"])
        assertArrayEquals(b, nas.files["$DAY/2.jpg"])
    }

    @Test
    fun `an original that is not on the phone is gone, also when none was ever there`() = runBlocking<Unit> {
        f.approved(1)
        f.approved(2)
        f.phone.content.clear()
        for (n in 1..2) f.loseBackup(n)
        // From a restored database backup: a record without a phone file.
        f.db.files().upsert(listOf(f.file(2, data(2)).copy(uri = "")))
        run()
        for (n in 1..2) assertEquals(SharedCopyState.SOURCE_GONE to ShareProblem.SOURCE_MISSING, f.state(n) to f.problem(n))
        assertTrue(f.shared().isEmpty())
    }

    @Test
    fun `a phone file that cannot be read now is not gone`() = runBlocking<Unit> {
        val cases = listOf<() -> Unit>(
            { f.phone.failure = IOException("EACCES") },
            { f.phone.failure = SecurityException("no access") },
            // A memory card that was taken out.
            { f.phone.content.clear(); f.phone.sees = false },
            { f.phone.content.clear(); f.phone.scanFailure = SecurityException("selected photos only") },
            // Android still lists it.
            { f.phone.content.clear(); f.phone.listed += f.file(1, data(1)) },
        )
        for ((i, case) in cases.withIndex()) {
            f.phone.apply { failure = null; scanFailure = null; sees = true; listed.clear() }
            if (i == 0) f.approved(1) else f.copies.retry("1", 5)
            f.phone.content["content://media/1"] = data(1)
            f.loseBackup(1)
            case()
            run()
            assertEquals("$i", SharedCopyState.FAILED to ShareProblem.SOURCE_UNREADABLE, f.state(1) to f.problem(1))
        }
    }

    @Test
    fun `a refusal by the guard is not taken for an unreadable or missing photo`() = runBlocking<Unit> {
        f.approved(1, name = ".hidden.jpg")
        run()
        assertEquals(SharedCopyState.FAILED to ShareProblem.REFUSED, f.state(1) to f.problem(1))
        assertTrue(f.shared().keys.none { it.endsWith("hidden.jpg") })
    }

    @Test
    fun `without a proven backup in the current folder nothing is copied and a retry checks again`() = runBlocking<Unit> {
        val data = f.approved(1)
        val row = f.file(1, data)
        val unproven = listOf(
            row.copy(status = BackupStatus.NAS_GONE), row.copy(status = BackupStatus.PENDING), row.copy(remotePath = null),
            row.copy(remotePath = "/earlier/1.jpg"), row.copy(remotePath = "/photos/1.jpg"), row.copy(size = 7), row.copy(sha256 = "other"),
            row.copy(lastError = IMPORT_UNSETTLED),
        )
        for (bad in unproven) {
            f.db.files().upsert(listOf(bad))
            run()
            assertEquals("$bad", SharedCopyState.FAILED to ShareProblem.NOT_BACKED_UP, f.state(1) to f.problem(1))
            f.copies.retry("1", 5)
        }
        assertEquals(0, nas.connects)

        // The backup of a file that a scan did not find on the phone is still a backup.
        f.db.files().upsert(listOf(row.copy(status = BackupStatus.PHONE_GONE)))
        assertEquals(ShareRun(1, 0, 0), run())
    }

    @Test
    fun `a shared folder that is not on the NAS is never created`() = runBlocking<Unit> {
        f.approved(1)
        nas.files.remove("/photos/keep.txt")
        nas.dirs.remove("/photos")
        run()
        assertEquals(SharedCopyState.FAILED to ShareProblem.FOLDER_MISSING, f.state(1) to f.problem(1))
        assertFalse("/photos" in nas.dirs)

        // It goes away while the photo is read.
        nas.dirs += "/photos"
        f.copies.retry("1", 5)
        var asked = 0
        f.before = { op, path, _ -> if (op == "stat" && path == "/photos" && ++asked == 2) nas.dirs.remove("/photos") }
        run()
        assertEquals(ShareProblem.FOLDER_MISSING, f.problem(1))
        assertTrue(nas.dirs.none { it.startsWith("/photos") })
    }

    @Test
    fun `other settings than at the approval copy nothing, another address of the same NAS does`() = runBlocking<Unit> {
        f.approved(1)
        val good = f.settings
        val cases = listOf(
            good.copy(hostKeyFingerprint = "SHA256:y") to ShareProblem.NAS_CHANGED,
            good.copy(username = "other") to ShareProblem.NAS_CHANGED,
            good.copy(username = "") to ShareProblem.NOT_SET_UP,
            good.copy(sharedDir = "/other") to ShareProblem.FOLDER_CHANGED,
            good.copy(sharedDir = "") to ShareProblem.NOT_SET_UP,
            good.copy(photoBaseDir = "/photos/backup") to ShareProblem.NOT_SET_UP,
            good.copy(hostKeyFingerprint = null) to ShareProblem.NOT_SET_UP,
        )
        for ((settings, problem) in cases) {
            f.settings = settings
            run()
            assertEquals(SharedCopyState.FAILED to problem, f.state(1) to f.problem(1))
            f.copies.retry("1", 5)
        }
        f.settings = good
        f.riskAccepted = false
        run()
        assertEquals(SharedCopyState.FAILED to ShareProblem.RISK_NOT_ACCEPTED, f.state(1) to f.problem(1))
        assertEquals(0, nas.connects)

        f.riskAccepted = true
        f.copies.retry("1", 5)
        f.settings = good.copy(addresses = listOf(NasAddress("10.0.0.2")), username = " w ", sharedDir = "/photos/")
        assertEquals(ShareRun(1, 0, 0), run())
    }

    @Test
    fun `settings that change during the copy stop it before the photo gets its name`() = runBlocking<Unit> {
        f.approved(1)
        f.before = { op, _, _ -> if (op == "write") f.settings = f.settings.copy(sharedDir = "/other") }
        run()
        assertEquals(SharedCopyState.FAILED to ShareProblem.FOLDER_CHANGED, f.state(1) to f.problem(1))
        assertEquals(setOf("$DAY/.nas-backup-part-1.part"), f.shared().keys)
    }

    @Test
    fun `an unreachable NAS leaves everything waiting after one attempt`() = runBlocking<Unit> {
        f.approved(1)
        f.approved(2)
        nas.failConnects = 5
        val run = run()
        assertEquals(Triple(ShareWait.OFFLINE, 2, 0), Triple(run.wait, run.waiting, run.ended))
        assertEquals(1, nas.connects)
        assertEquals(listOf("1", "2"), f.copies.pendingIds())
    }

    @Test
    fun `a problem only the user can solve leaves everything waiting`() = runBlocking<Unit> {
        f.approved(1)
        val runner = ShareRunner(
            f.copies, f.db.files(), { f.settings }, { true }, f.phone, connect = { throw AuthenticationFailedException("no") }, nasLock = f.nasLock, runLock = f.runLock,
        )
        val run = runner.run()
        assertEquals(ShareWait.NEEDS_USER to 1, run.wait to run.waiting)
        assertTrue(run.needsUser is AuthenticationFailedException)

        f.settings = f.settings.copy(password = "")
        assertEquals(ShareWait.NEEDS_USER, run().wait)
        assertEquals(SharedCopyState.PENDING, f.state(1))
    }

    @Test
    fun `without the network the settings ask for nothing is copied`() = runBlocking<Unit> {
        f.approved(1)
        f.networkAllowed = false
        val run = run()
        assertEquals(ShareWait.NEEDS_WIFI to 1, run.wait to run.waiting)
        assertEquals(0, nas.connects)
    }

    @Test
    fun `a dropped connection resumes the part and finishes`() = runBlocking<Unit> {
        val data = f.approved(1, data(1, 300_000))
        nas.dropAfterBytes = 200_000
        assertEquals(ShareRun(1, 0, 0), run())
        assertEquals(2, nas.connects)
        assertEquals(300_000L, nas.bytesWritten)
        assertArrayEquals(data, nas.files["$DAY/1.jpg"])
    }

    @Test
    fun `a photo that breaks the connection each time keeps waiting and does not stop the next, two in a row end the run`() = runBlocking<Unit> {
        for (n in 1..4) f.approved(n)
        fun breaking(vararg parts: String) {
            f.before = { op, path, fs -> if (op == "write" && parts.any { path.endsWith("$it.part") }) { fs.close(); throw RemoteFsException("reset") } }
        }
        breaking("part-1")
        val first = run()
        assertEquals(ShareRun(3, 0, 1, ShareWait.OFFLINE), first)
        assertEquals(listOf("1"), f.copies.pendingIds())

        for (n in 5..7) f.approved(n)
        breaking("part-1", "part-5")
        val connects = nas.connects
        assertEquals(ShareRun(0, 0, 4, ShareWait.OFFLINE), run())
        assertEquals(connects + 2 * (1 + ShareRunner.MAX_RECONNECTS), nas.connects)
    }

    @Test
    fun `an unexpected error of one photo does not stop the rest`() = runBlocking<Unit> {
        f.approved(1)
        f.approved(2)
        f.before = { op, path, _ -> if (op == "write" && path.endsWith("part-1.part")) throw IllegalStateException("library bug") }
        assertEquals(ShareRun(1, 1, 0, firstProblem = ShareProblem.UNEXPECTED), run())
        assertEquals(SharedCopyState.FAILED, f.state(1))
    }

    @Test
    fun `a result that cannot be stored leaves the copy waiting and the next run finds it`() = runBlocking<Unit> {
        f.approved(1)
        f.db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER full BEFORE UPDATE ON shared_copies BEGIN SELECT RAISE(ABORT, 'disk full'); END",
        )
        assertTrue(runCatching { f.runner().run() }.exceptionOrNull() is android.database.SQLException)
        assertFalse(f.runLock.isLocked || f.nasLock.isLocked)
        assertEquals(SharedCopyState.PENDING, f.state(1))
        f.db.openHelper.writableDatabase.execSQL("DROP TRIGGER full")
        assertEquals(ShareRun(1, 0, 0), run())
        assertEquals(setOf("$DAY/1.jpg"), f.shared().keys)
    }

    @Test
    fun `a cancelled run keeps both locks until its NAS call ended`() = runBlocking<Unit> {
        val data = f.approved(1, data(1, 300_000))
        val inCall = CountDownLatch(1)
        val release = CountDownLatch(1)
        var writes = 0
        f.before = { op, _, _ ->
            if (op == "write" && ++writes == 2) {
                inCall.countDown()
                release.await()
            }
        }
        val first = launch(Dispatchers.IO) { f.runner().run() }
        inCall.await()
        first.cancel()
        // A second run starts while the first one still writes.
        val second = async(Dispatchers.IO, CoroutineStart.UNDISPATCHED) { f.runner().run() }

        assertTrue(f.runLock.isLocked && f.nasLock.isLocked)
        assertFalse(first.isCompleted || second.isCompleted)
        assertEquals(1, nas.connects)
        assertEquals(SharedCopyState.PENDING, f.state(1))

        release.countDown()
        first.join()
        assertTrue(first.isCancelled)
        assertEquals(ShareRun(1, 0, 0), second.await())
        assertEquals(300_000L, nas.bytesWritten)
        assertEquals(setOf("$DAY/1.jpg"), f.shared().keys)
        assertArrayEquals(data, nas.files["$DAY/1.jpg"])
        assertFalse(f.runLock.isLocked || f.nasLock.isLocked)
    }

    @Test
    fun `a cancel after the final rename still stores the result`() = runBlocking<Unit> {
        f.approved(1)
        f.approved(2)
        lateinit var job: Job
        f.after = { op, _ -> if (op == "rename") job.cancel() }
        job = launch(Dispatchers.IO, CoroutineStart.LAZY) { f.runner().run() }
        job.join()
        assertEquals(SharedCopyState.DONE to SharedCopyState.PENDING, f.state(1) to f.state(2))
    }

    @Test
    fun `other work with the NAS goes first between two photos`() = runBlocking<Unit> {
        f.approved(1)
        f.approved(2)
        val seen = CompletableDeferred<List<SharedCopyState>>()
        f.before = { op, path, _ ->
            if (op == "rename" && path == "$DAY/1.jpg") {
                // Waits for the lock from here on, before the first photo is done.
                launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                    f.nasLock.withLock { seen.complete(listOf(f.state(1), f.state(2))) }
                }
            }
        }
        assertEquals(ShareRun(2, 0, 0), run())
        assertEquals(listOf(SharedCopyState.DONE, SharedCopyState.PENDING), seen.await())
    }

    @Test
    fun `during a backup the copy waits, shows that, and uses the settings of after it`() = runBlocking<Unit> {
        f.approved(1)
        f.approved(2)
        for (changed in listOf(false, true)) {
            f.nasLock.lock()
            val waits = CompletableDeferred<Unit>()
            if (changed) f.copies.enqueue(listOf(f.copy(3, data(1)).copy(folder = "20261230", sourceKey = "media:1")))
            val connects = nas.connects
            val run = async(Dispatchers.IO) { f.runner().run { if (it.wait == ShareWait.NAS_BUSY) waits.complete(Unit) } }
            waits.await()
            assertEquals(connects, nas.connects)
            if (changed) f.settings = f.settings.copy(sharedDir = "/other")
            f.nasLock.unlock()
            assertEquals(if (changed) 0 else 2, run.await().shared)
        }
        assertEquals(SharedCopyState.FAILED to ShareProblem.FOLDER_CHANGED, f.state(3) to f.problem(3))
        assertEquals(setOf("$DAY/1.jpg", "$DAY/2.jpg"), f.shared().keys)
    }

    @Test
    fun `a photo that changes while it is read is tried again by the user, not called gone`() = runBlocking<Unit> {
        f.approved(1)
        f.phone.failure = LocalFileException("grew while uploading")
        f.loseBackup(1)
        run()
        assertEquals(SharedCopyState.FAILED to ShareProblem.SOURCE_UNREADABLE, f.state(1) to f.problem(1))
    }

    /** Leaves a part of photo 1 on the NAS and takes the photo off the phone and its backup off the NAS. */
    private suspend fun partWithoutSource() {
        f.approved(1, data(1, 300_000))
        nas.dropAfterBytes = nas.bytesWritten + 200_000
        f.before = { op, _, _ -> if (op == "write") nas.failConnects = 1 }
        run()
        f.before = { _, _, _ -> }
        nas.failConnects = 0
        assertEquals(setOf("$DAY/.nas-backup-part-1.part"), f.shared().keys)
        f.phone.content.clear()
        f.loseBackup(1)
    }

    @Test
    fun `regression - when the original is gone only its own part is removed`() = runBlocking<Unit> {
        partWithoutSource()
        val foreign = setOf("$DAY/.nas-backup-part-2.part", "$DAY/1.jpg", "/photos/2026/.nas-backup-part-1.part")
        foreign.forEach { nas.put(it, byteArrayOf(7)) }
        run()
        assertEquals(SharedCopyState.SOURCE_GONE to ShareProblem.SOURCE_MISSING, f.state(1) to f.problem(1))
        assertEquals(foreign, f.shared().keys)
    }

    @Test
    fun `a part that cannot be removed does not change that the original is gone`() = runBlocking<Unit> {
        partWithoutSource()
        f.before = { op, _, _ -> if (op == "delete") throw RemoteFsException("permission denied") }
        assertEquals(ShareRun(0, 1, 0, firstProblem = ShareProblem.SOURCE_MISSING), run())
        assertEquals(SharedCopyState.SOURCE_GONE, f.state(1))
    }

    @Test
    fun `a connection lost while the part is removed is made again`() = runBlocking<Unit> {
        partWithoutSource()
        var deletes = 0
        f.before = { op, _, fs -> if (op == "delete" && ++deletes == 1) { fs.close(); throw RemoteFsException("reset") } }
        run()
        assertEquals(SharedCopyState.SOURCE_GONE to 2, f.state(1) to deletes)
        assertTrue(f.shared().isEmpty())
    }

    @Test
    fun `regression - a copy that breaks the connection in each run fails, and a retry counts from the start`() = runBlocking<Unit> {
        f.approved(1)
        f.before = { op, _, fs -> if (op == "write") { fs.close(); throw RemoteFsException("reset") } }
        repeat(2) {
            repeat(ShareRunner.MAX_LOST_RUNS - 1) { assertEquals(ShareRun(0, 0, 1, ShareWait.OFFLINE), run()) }
            assertEquals(ShareRun(0, 1, 0, firstProblem = ShareProblem.NAS_ERROR), run())
            assertEquals(SharedCopyState.FAILED to ShareProblem.NAS_ERROR, f.state(1) to f.problem(1))
            assertEquals(1, f.copies.retry("1", 5))
        }
    }

    @Test
    fun `copies that fail for lost connections also end the run after two in a row`() = runBlocking<Unit> {
        for (n in 1..3) {
            f.approved(n)
            f.copies.recordLost("$n", ShareRunner.MAX_LOST_RUNS - 1, 0, 0)
        }
        f.before = { op, _, fs -> if (op == "write") { fs.close(); throw RemoteFsException("reset") } }
        assertEquals(ShareRun(0, 2, 1, ShareWait.OFFLINE, ShareProblem.NAS_ERROR), run())
    }

    @Test
    fun `a copy whose part grows in each run is never given up`() = runBlocking<Unit> {
        val data = f.approved(1, data(1, 1_500_000))
        var written = false
        f.before = { op, _, fs ->
            if (op == "openWrite") written = false
            if (op == "write") {
                if (written) { fs.close(); throw RemoteFsException("reset") }
                written = true
            }
        }
        var runs = 0
        while (f.state(1) == SharedCopyState.PENDING && runs < 20) {
            run()
            runs++
        }
        assertTrue("$runs", runs > ShareRunner.MAX_LOST_RUNS)
        assertEquals(SharedCopyState.DONE, f.state(1))
        assertArrayEquals(data, nas.files["$DAY/1.jpg"])
    }

    @Test
    fun `a NAS that cannot be reached does not count as a lost connection`() = runBlocking<Unit> {
        f.approved(1)
        nas.failConnects = Int.MAX_VALUE
        repeat(ShareRunner.MAX_LOST_RUNS + 1) { run() }
        nas.failConnects = 0
        // The connection is lost once and then the NAS is away.
        f.before = { op, _, fs -> if (op == "write") { fs.close(); nas.failConnects = 1; throw RemoteFsException("reset") } }
        repeat(ShareRunner.MAX_LOST_RUNS + 1) { assertEquals(ShareWait.OFFLINE, run().wait) }
        assertEquals(SharedCopyState.PENDING to 0, f.copies.get("1")!!.let { it.state to it.lostRuns })
    }

    @Test
    fun `regression - a backup that is missing on the NAS does not mean that the phone file is gone`() = runBlocking<Unit> {
        val data = f.approved(1)
        f.loseBackup(1)
        f.phone.content.clear()
        f.phone.sees = false
        // The content is proven by another record that has no phone file.
        f.db.files().upsert(listOf(f.file(1, data).copy(status = BackupStatus.NAS_GONE), f.file(2, data).copy(uri = "")))
        run()
        assertEquals(SharedCopyState.FAILED to ShareProblem.SOURCE_UNREADABLE, f.state(1) to f.problem(1))

        for (gone in listOf(BackupStatus.PHONE_GONE, BackupStatus.BOTH_GONE)) {
            f.copies.approveAgain("1", "media:1", data.size.toLong(), 1, 5)
            f.db.files().upsert(listOf(f.file(1, data).copy(status = gone)))
            run()
            assertEquals("$gone", SharedCopyState.SOURCE_GONE to ShareProblem.SOURCE_MISSING, f.state(1) to f.problem(1))
        }
    }

    @Test
    fun `regression - an unexpected error of the connect leaves the rest waiting and what is done is counted`() = runBlocking<Unit> {
        f.approved(1)
        f.approved(2)
        val bug = IllegalStateException("library bug")
        // Other addresses need a new connection for the second photo.
        f.after = { op, _ -> if (op == "rename") f.settings = f.settings.copy(addresses = listOf(NasAddress("10.0.0.2"))) }
        val connect = f.connect
        f.connect = { if (it.first().host == "10.0.0.2") throw bug else connect(it) }
        assertEquals(ShareRun(1, 0, 1, ShareWait.LATER, needsUser = bug), run())
        assertEquals(listOf("2"), f.copies.pendingIds())

        f.connect = { throw CancellationException("stopped") }
        assertTrue(runCatching { f.runner().run() }.exceptionOrNull() is CancellationException)
        assertEquals(SharedCopyState.PENDING, f.state(2))
    }

    @Test
    fun `the target tells every NAS key and user apart`() {
        fun host(key: String, user: String) = f.settings.copy(hostKeyFingerprint = key, username = user).shareTarget()!!.host
        assertEquals(ShareFixture.HOST, host("SHA256:x", "w"))
        assertEquals(4, setOf(host("a:b", "c"), host("a", "b:c"), host("a", "B:c"), host("a:1:b", "c")).size)
    }

    /** Each attempt loses its connection after [writes] writes. */
    private fun breakAfter(writes: () -> Int) {
        var written = 0
        f.before = { op, _, fs ->
            if (op == "openWrite") written = 0
            if (op == "write" && ++written > writes()) { fs.close(); throw RemoteFsException("reset") }
        }
    }

    @Test
    fun `regression - a part that started again is measured from its new size`() = runBlocking<Unit> {
        val data = f.approved(1, data(1, 1_500_000))
        // Almost complete before, now gone from the NAS.
        f.copies.recordLost("1", ShareRunner.MAX_LOST_RUNS - 1, 1_400_000, 0)
        breakAfter { 1 }
        assertEquals(ShareRun(0, 0, 1, ShareWait.OFFLINE), run())
        assertEquals(Triple(0, 2 * 65_536L, 1), f.copies.get("1")!!.let { Triple(it.lostRuns, it.partBytes, it.partRestarts) })
        var runs = 0
        while (f.state(1) == SharedCopyState.PENDING && runs++ < 20) run()
        assertEquals(SharedCopyState.DONE, f.state(1))
        assertArrayEquals(data, nas.files["$DAY/1.jpg"])
    }

    @Test
    fun `a part that grows and starts again each time is given up`() = runBlocking<Unit> {
        f.approved(1, data(1, 1_500_000))
        var runs = 0
        breakAfter { if (runs % 2 == 0) 4 else 1 }
        while (f.state(1) == SharedCopyState.PENDING && runs < 20) {
            run()
            nas.files.remove("$DAY/.nas-backup-part-1.part")
            runs++
        }
        assertEquals(SharedCopyState.FAILED to ShareProblem.NAS_ERROR, f.state(1) to f.problem(1))
        assertEquals(2 * ShareRunner.MAX_PART_RESTARTS, runs)
    }

    @Test
    fun `a run that never gets to the upload does not count as a part that started again`() = runBlocking<Unit> {
        f.approved(1)
        f.copies.recordLost("1", 0, 500, 0)
        f.before = { op, _, fs -> if (op == "mkdirs") { fs.close(); throw RemoteFsException("reset") } }
        run()
        assertEquals(Triple(1, 500L, 0), f.copies.get("1")!!.let { Triple(it.lostRuns, it.partBytes, it.partRestarts) })
    }
}
