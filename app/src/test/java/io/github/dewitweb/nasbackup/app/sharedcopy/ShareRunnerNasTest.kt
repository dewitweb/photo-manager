// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareFixture.Companion.DAY
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareFixture.Companion.data
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.CountDownLatch

/** [ShareRunner] with the backup on the NAS as the source. [ShareFixture.BackupGuard] fails each test that changes the backup. */
@RunWith(AndroidJUnit4::class)
class ShareRunnerNasTest {
    private val f = ShareFixture()
    private val nas get() = f.nas
    private var open = 0

    @After
    fun tearDown() = f.db.close()

    private fun run() = runBlocking { f.runner().run() }

    /** Photo [n] is only on the NAS and was chosen there. */
    private suspend fun onNas(n: Int, data: ByteArray = data(n)): ByteArray {
        f.approved(n, data)
        f.phone.content.remove("content://media/$n")
        f.db.files().upsert(listOf(f.file(n, data).copy(uri = "", status = BackupStatus.PHONE_GONE)))
        assertEquals(1, f.db.openHelper.writableDatabase.compileStatement("UPDATE shared_copies SET source_key = NULL WHERE id = '$n'").executeUpdateDelete())
        return data
    }

    /** Counts the open connections, and passes what is read of the backup to [onRead] with the connection. */
    private fun watch(onRead: (RemoteFs) -> Unit = {}) {
        val connect = f.connect
        f.connect = { configs ->
            val base = connect(configs)
            open++
            object : RemoteFs by base {
                private var closed = false

                override fun openRead(path: String, offset: Long): InputStream {
                    val input = base.openRead(path, offset)
                    if (!path.startsWith("/photo/")) return input
                    return object : FilterInputStream(input) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int = onRead(base).let { super.read(b, off, len) }
                    }
                }

                override fun close() {
                    base.close()
                    if (!closed) open--
                    closed = true
                }
            }
        }
    }

    @Test
    fun `a photo that is only on the NAS is copied from its backup, over a second connection that is made only then`() = runBlocking<Unit> {
        f.approved(1)
        watch()
        run()
        assertEquals("a phone photo needs one", 1, nas.connects)

        val chosen = onNas(2)
        val data = f.approved(3)
        f.phone.content.remove("content://media/3")
        val before = f.backupTables()
        val backup = nas.files.filterKeys { it.startsWith("/photo/") }.mapValues { it.value.copyOf() }

        assertEquals(ShareRun(2, 0, 0), run())

        assertEquals("both are used again for the next photo", 3, nas.connects)
        assertEquals("all are closed", 0, open)
        assertArrayEquals(chosen, nas.files["$DAY/2.jpg"])
        assertArrayEquals(data, nas.files["$DAY/3.jpg"])
        assertEquals(Instant.ofEpochMilli(ShareFixture.CAPTURED), nas.modifiedTimes["$DAY/2.jpg"])
        assertEquals(before, f.backupTables())
        backup.forEach { (path, content) -> assertArrayEquals(path, content, nas.files[path]) }
        assertEquals(backup.keys, nas.files.keys.filter { it.startsWith("/photo/") }.toSet())
    }

    @Test
    fun `a phone file that changed or cannot be used does not stop the copy of its proven backup`() = runBlocking<Unit> {
        val cases = listOf<() -> Unit>(
            { f.phone.content["content://media/1"] = data(5) },
            { f.phone.content["content://media/1"] = data(5); f.phone.originals = false },
            { f.phone.failure = IOException("EACCES") },
            { f.phone.failure = SecurityException("no access"); f.phone.scanFailure = SecurityException("no access") },
            { f.phone.content.clear(); f.phone.sees = false },
        )
        for ((i, case) in cases.withIndex()) {
            val phone = ShareFixture()
            try {
                val data = phone.approved(1)
                f.phone.apply { content.clear(); failure = null; scanFailure = null; sees = true; originals = true }
                case()
                phone.phone.content.apply { clear(); putAll(f.phone.content) }
                phone.phone.apply { failure = f.phone.failure; scanFailure = f.phone.scanFailure; sees = f.phone.sees; originals = f.phone.originals }
                assertEquals("$i", ShareRun(1, 0, 0), phone.runner().run())
                assertArrayEquals(data, phone.nas.files["$DAY/1.jpg"])
            } finally {
                phone.db.close()
            }
        }
    }

    @Test
    fun `a backup that changed or is gone makes no folder`() = runBlocking<Unit> {
        for (n in 1..3) onNas(n)
        nas.put("/photo/2026/12/1.jpg", data(9))
        nas.put("/photo/2026/12/2.jpg", data(9, 500))
        f.loseBackup(3)
        assertEquals(ShareRun(0, 3, 0, firstProblem = ShareProblem.BACKUP_CHANGED), run())
        val problems = listOf(ShareProblem.BACKUP_CHANGED, ShareProblem.BACKUP_CHANGED, ShareProblem.SOURCE_MISSING)
        assertEquals(problems.map { SharedCopyState.SOURCE_GONE to it }, (1..3).map { f.state(it) to f.problem(it) })
        assertTrue(nas.dirs.none { it.startsWith("/photos/") })
    }

    @Test
    fun `regression - the phone is listed once for a run with many photos`() = runBlocking<Unit> {
        for (n in 1..5) onNas(n)
        assertEquals(ShareRun(5, 0, 0), run())
        assertEquals(1, f.phone.lists)
        onNas(6)
        run()
        assertEquals("a new run lists again", 2, f.phone.lists)
    }

    @Test
    fun `a photo that moves on the phone during the run is still found, and one that goes away is gone`() = runBlocking<Unit> {
        fun content(n: Int) = data(n, 1_000 + n)
        for (n in 1..4) onNas(n, content(n))
        for (n in 2..4) f.loseBackup(n)
        // The third is listed at the start and goes away after that; the fourth stays listed but does not open.
        f.phone.listed += listOf(f.file(13, content(3)), f.file(14, content(4)))
        f.phone.onList = {
            if (f.phone.lists == 2) f.phone.listed.removeAll { it.key == "media:13" }
            if (f.phone.lists == 1) {
                f.phone.listed += f.file(12, content(2))
                f.phone.content["content://media/12"] = content(2)
            }
        }
        run()
        assertEquals(
            listOf(
                SharedCopyState.DONE to null, SharedCopyState.DONE to null,
                SharedCopyState.SOURCE_GONE to ShareProblem.SOURCE_MISSING, SharedCopyState.FAILED to ShareProblem.SOURCE_UNREADABLE,
            ),
            (1..4).map { f.state(it) to f.problem(it) },
        )
        assertArrayEquals(content(2), nas.files["$DAY/2.jpg"])
    }

    @Test
    fun `a phone file in a list of earlier in the run is copied only with the approved content`() = runBlocking<Unit> {
        onNas(1)
        onNas(2)
        f.loseBackup(2)
        f.phone.listed += f.file(12, data(2))
        f.phone.content["content://media/12"] = data(7)
        run()
        assertEquals(SharedCopyState.SOURCE_GONE to ShareProblem.SOURCE_MISSING, f.state(2) to f.problem(2))
        assertEquals(setOf("$DAY/1.jpg"), f.shared().keys)
    }

    @Test
    fun `a backup that cannot be read, or whose folder is away, can be tried again`() = runBlocking<Unit> {
        val data = onNas(1)
        f.before = { op, path, _ -> if (op == "openRead" && path.startsWith("/photo/")) throw RemoteFsException("permission denied") }
        run()
        assertEquals(SharedCopyState.FAILED to ShareProblem.SOURCE_UNREADABLE, f.state(1) to f.problem(1))

        // The disk is not mounted.
        f.before = { _, _, _ -> }
        f.copies.retry("1", 5)
        f.loseBackup(1)
        nas.dirs.removeAll { it == "/photo" || it.startsWith("/photo/") }
        run()
        assertEquals(SharedCopyState.FAILED to ShareProblem.SOURCE_UNREADABLE, f.state(1) to f.problem(1))

        nas.put("/photo/2026/12/1.jpg", data)
        f.copies.retry("1", 5)
        assertEquals(ShareRun(1, 0, 0), run())
    }

    @Test
    fun `a copy of the backup in the shared folder or an earlier folder is no source`() = runBlocking<Unit> {
        val data = onNas(1)
        f.loseBackup(1)
        for ((n, path) in listOf(8 to "/photos/other/1.jpg", 9 to "/earlier/1.jpg")) {
            nas.put(path, data)
            f.db.files().upsert(listOf(f.file(n, data).copy(uri = "", remotePath = path)))
        }
        run()
        assertEquals(SharedCopyState.SOURCE_GONE to ShareProblem.SOURCE_MISSING, f.state(1) to f.problem(1))
        assertEquals(setOf("/photos/other/1.jpg"), f.shared().keys)
    }

    @Test
    fun `a source lost at any point is tried again in the same run and goes on from the part`() = runBlocking<Unit> {
        val size = 300_000
        var reads = 0
        watch { reads++ }
        onNas(1, data(1, size))
        run()
        assertTrue("$reads", reads > 8)
        for (at in 1..reads) {
            val n = at + 1
            val data = onNas(n, data(n, size))
            var read = 0
            val connect = f.connect
            watch { fs -> if (++read == at) { fs.close(); throw RemoteFsException("reset") } }
            val written = nas.bytesWritten
            val connects = nas.connects
            assertEquals("$at", ShareRun(1, 0, 0), run())
            assertEquals("$at: both are made again", 4, nas.connects - connects)
            assertEquals("$at: nothing is sent twice", size.toLong(), nas.bytesWritten - written)
            assertArrayEquals(data, nas.files["$DAY/$n.jpg"])
            f.connect = connect
        }
        assertEquals(0, open)
    }

    @Test
    fun `regression - a source that is lost in each run ends as a failure of the NAS, not of the photo`() = runBlocking<Unit> {
        onNas(1)
        val connect = f.connect
        watch { fs -> fs.close(); throw RemoteFsException("reset") }
        repeat(ShareRunner.MAX_LOST_RUNS - 1) { assertEquals(ShareRun(0, 0, 1, ShareWait.OFFLINE), run()) }
        assertEquals(ShareRun(0, 1, 0, firstProblem = ShareProblem.NAS_ERROR), run())
        assertTrue(nas.dirs.none { it.startsWith("/photos/") })
        f.connect = connect
        f.copies.retry("1", 5)
        assertEquals(ShareRun(1, 0, 0), run())
    }

    @Test
    fun `a NAS that allows one connection neither blocks nor waits forever, and phone photos go on`() = runBlocking<Unit> {
        onNas(1)
        f.approved(2)
        watch()
        val connect = f.connect
        f.connect = { if (open > 0) throw RemoteFsException("too many connections") else connect(it) }
        assertEquals(ShareRun(1, 0, 1, ShareWait.OFFLINE), run())
        assertEquals(SharedCopyState.DONE, f.state(2))
        repeat(ShareRunner.MAX_LOST_RUNS - 1) { run() }
        assertEquals(SharedCopyState.FAILED to ShareProblem.NAS_ERROR, f.state(1) to f.problem(1))
        assertEquals(0, open)
        assertFalse(f.nasLock.isLocked || f.runLock.isLocked)
    }

    @Test
    fun `a refused login of the second connection leaves the copy waiting for the user`() = runBlocking<Unit> {
        onNas(1)
        watch()
        val connect = f.connect
        var refused = 0
        f.connect = { if (open > 0) { refused++; throw AuthenticationFailedException("no") } else connect(it) }
        val run = run()
        assertEquals(Triple(ShareWait.NEEDS_USER, 1, 0), Triple(run.wait, run.waiting, run.failed))
        assertEquals("not tried again", 1, refused)
        assertEquals(0, open)
    }

    @Test
    fun `an edited phone file does not cost the part of an earlier attempt`() = runBlocking<Unit> {
        val data = f.approved(1, data(1, 300_000))
        f.phone.content["content://media/1"] = data(5, 300_000)
        nas.dropAfterBytes = 200_000
        assertEquals(ShareRun(1, 0, 0), run())
        assertEquals(300_000L, nas.bytesWritten)
        assertArrayEquals(data, nas.files["$DAY/1.jpg"])
    }

    @Test
    fun `a cancel while the backup is read closes both connections and gives back the locks`() = runBlocking<Unit> {
        val data = onNas(1, data(1, 300_000))
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val connect = f.connect
        watch { reading.countDown(); release.await() }
        val job = launch(Dispatchers.IO) { f.runner().run() }
        reading.await()
        job.cancel()
        assertTrue(f.nasLock.isLocked)
        release.countDown()
        job.join()
        assertEquals(0, open)
        assertFalse(f.nasLock.isLocked || f.runLock.isLocked)
        assertEquals(SharedCopyState.PENDING, f.state(1))
        f.connect = connect
        assertEquals(ShareRun(1, 0, 0), run())
        assertArrayEquals(data, nas.files["$DAY/1.jpg"])
    }
}
