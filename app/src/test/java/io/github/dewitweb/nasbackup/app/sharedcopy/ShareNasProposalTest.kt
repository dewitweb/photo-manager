// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.media.MediaDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareFixture.Companion.data
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import io.github.dewitweb.nasbackup.core.testing.OldAndroidInputStream
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.CountDownLatch

/** The proposal for photos chosen on the NAS, with their dates read from the files there. */
@RunWith(AndroidJUnit4::class)
class ShareNasProposalTest {
    private val f = ShareFixture()
    private val scope = CoroutineScope(SupervisorJob())
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val queue = ShareQueue(f.copies, f.db.files(), flow { emit(f.settings) }, kick = {}, clock = { 5 })
    private val sessions = NasSessionProvider({ f.settings }, scope, { configs -> { f.connect(configs) } })

    /** What is read of the backup files: called before each read, with its connection. */
    private var onRead: (path: String, fs: RemoteFs) -> Unit = { _, _ -> }
    private var bytesRead = 0L

    /** Android has no video parser in these tests: the text is the first block of the file. */
    private val videoText = { source: MediaDataSource ->
        try {
            ByteArray(20).let { if (source.readAt(0, it, 0, it.size) == it.size) String(it) else null }
        } catch (_: IOException) {
            // As Android does.
            null
        }
    }
    private val proposer = ShareProposer(
        f.db.files(), f.copies, queue,
        phone = { _, _ -> error("the phone is not asked") }, dates = { _, _ -> error("the phone is not read") },
        folders = ShareFolderLister(sessions, { f.settings }, f.nasLock, lockWaitMillis = 50),
        nas = SftpShareNasFiles(sessions, NasEmbeddedDates(videoText)),
        zone = { zone }, clock = { Instant.parse("2027-01-02T12:00:00Z").toEpochMilli() },
    )

    init {
        val connect = f.connect
        f.connect = { configs ->
            val base = connect(configs)
            object : RemoteFs by base {
                override fun openRead(path: String, offset: Long): InputStream = object : FilterInputStream(base.openRead(path, offset)) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        onRead(path, base)
                        return super.read(b, off, len).also { if (it > 0) bytesRead += it }
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        f.db.close()
    }

    private fun row(n: Int, path: String, content: ByteArray) =
        f.file(n, content).copy(uri = "", name = path.substringAfterLast('/'), remotePath = path, status = BackupStatus.PHONE_GONE)

    /** A backup at [path]. */
    private suspend fun backup(n: Int, path: String, content: ByteArray = data(n)): BackupFileEntity {
        f.nas.put(path, content)
        return row(n, path, content).also { f.db.files().upsert(listOf(it)) }
    }

    private fun taken(text: String, size: Int = 0) = exifJpeg(0x9003 to text) + ByteArray(size)

    private suspend fun prepare(vararg paths: String, progress: (Int) -> Unit = {}) =
        proposer.prepareFromNas(paths.toList(), f.settings, ShareLayout.PER_DAY, progress)!!

    private fun ShareProposal.leftOut() = notShareable.associate { it.key to it.obstacle }

    @Test
    fun `the date comes from the file, else from its name, else the user is asked with the month folder as a hint`() = runBlocking<Unit> {
        backup(1, "/photo/2026/06/a.jpg", taken("2026:12:31 23:30:00"))
        backup(2, "/photo/2026/06/IMG-20260412-WA0007.jpg")
        backup(3, "/photo/2026/06/picture.jpg")
        backup(4, "/photo/Camera/picture.jpg")
        backup(5, "/photo/2026/06/v.mp4", "20261231T120000.000Z".toByteArray() + ByteArray(100))
        val done = mutableListOf<Int>()

        val proposal = prepare(
            "/photo/2026/06/a.jpg", "/photo/2026/06/IMG-20260412-WA0007.jpg", "/photo/2026/06/picture.jpg", "/photo/Camera/picture.jpg", "/photo/2026/06/v.mp4",
        ) { done += it }

        assertEquals(
            listOf(LocalDate.of(2026, 4, 12) to listOf(ShareDateOrigin.FILE_NAME), LocalDate.of(2026, 12, 31) to listOf(ShareDateOrigin.FILE, ShareDateOrigin.FILE)),
            proposal.groups.map { g -> g.date to g.photos.map { it.date!!.origin } },
        )
        assertEquals(Instant.parse("2026-12-31T22:30:00Z"), proposal.photos.first().date!!.at)
        assertEquals(listOf(YearMonth.of(2026, 6), null), proposal.undated.map { it.month })
        assertTrue("no day is suggested", proposal.undated.all { it.suggestion == null })
        assertFalse(proposal.isComplete)
        assertTrue(proposal.notShareable.isEmpty())
        assertEquals((0..5).toList(), done)
        assertEquals("one to read and one to list", 2, f.nas.connects)
        assertTrue(f.shared().isEmpty())
    }

    @Test
    fun `of a large photo only the start is read, and of a video no more than the limit`() = runBlocking<Unit> {
        backup(1, "/photo/a.jpg", taken("2026:12:31 23:30:00", size = 3_000_000))
        assertEquals(1, prepare("/photo/a.jpg").groups.size)
        assertTrue("$bytesRead", bytesRead < 300_000)

        bytesRead = 0
        f.nas.put("/photo/v.mp4", ByteArray(3_000_000))
        val dates = NasEmbeddedDates({ source ->
            var at = 0L
            while (source.readAt(at, ByteArray(1000), 0, 1000) > 0) at += 1000
            null
        }, videoLimit = 1_000_000)
        assertNull(f.connect(emptyList()).use { dates.read(it, "/photo/v.mp4", 3_000_000, zone, StopCheck { true }) })
        assertTrue("$bytesRead", bytesRead in 1_000_000..1_300_000)
    }

    @Test
    fun `only a file that the records prove to be a backup of one content can be shared`() = runBlocking<Unit> {
        val good = "/photo/good.jpg"
        backup(1, good)
        val refused = LinkedHashMap<String, ShareObstacle>()
        fun no(name: String, obstacle: ShareObstacle = ShareObstacle.NAS_NOT_PROVEN) = "/photo/$name.jpg".also { refused[it] = obstacle }

        // Known to an index only: that does not tell that the app made it.
        no("index").let { f.nas.put(it, data(2)); f.db.contentIndex().put(ContentIndexEntity(Sha256.of(data(2)), it, 1000, 1)) }
        val files = f.db.files()
        files.upsert(listOf(backup(3, no("older")).copy(status = BackupStatus.PENDING)))
        files.upsert(listOf(backup(4, no("missing")).copy(status = BackupStatus.NAS_GONE)))
        files.upsert(listOf(backup(5, no("import")).copy(lastError = IMPORT_UNSETTLED)))
        files.upsert(listOf(backup(6, no("hash")).copy(sha256 = null)))
        backup(7, no("two"))
        files.upsert(listOf(row(8, "/photo/two.jpg", data(8))))
        backup(9, no("size", ShareObstacle.BACKUP_CHANGED))
        f.nas.put("/photo/size.jpg", data(9, 5))
        backup(10, no("gone", ShareObstacle.NAS_GONE))
        f.nas.files.remove("/photo/gone.jpg")
        for ((n, path) in listOf(11 to "/photos/2026/shared.jpg", 12 to "/earlier/x.jpg")) {
            backup(n, path)
            refused[path] = ShareObstacle.NAS_NOT_PROVEN
        }

        val proposal = prepare(*(refused.keys + good).toTypedArray())

        assertEquals(refused, proposal.leftOut())
        assertEquals(listOf(good), proposal.photos.map { it.key })
        assertEquals(good, proposal.photos.single().nasPath)
    }

    @Test
    fun `one bad file does not stop the others, and a lost connection is no photo without a date`() = runBlocking<Unit> {
        val paths = (1..4).map { "/photo/2026/06/IMG-2026041$it-WA0001.jpg" }
        paths.forEachIndexed { i, path -> backup(i + 1, path, taken("2026:12:31 23:30:00", size = i)) }
        f.before = { op, path, _ -> if (op == "openRead" && path == paths[0]) throw RemoteFsException("permission denied") }
        var lost = 0
        onRead = { path, fs ->
            // Once at the second, each time at the third.
            if (path == paths[1] && lost == 0 || path == paths[2]) {
                lost++
                fs.close()
                throw RemoteFsException("reset")
            }
        }
        val proposal = prepare(*paths.toTypedArray())
        assertEquals(mapOf(paths[0] to ShareObstacle.UNREADABLE, paths[2] to ShareObstacle.UNREADABLE), proposal.leftOut())
        assertEquals(listOf(paths[1], paths[3]), proposal.photos.map { it.key })
        assertTrue("not the date of the name", proposal.photos.all { it.found!!.origin == ShareDateOrigin.FILE })
    }

    @Test
    fun `regression - a file after one that is given up has its own two chances`() = runBlocking<Unit> {
        val paths = (1..3).map { "/photo/$it.jpg" }
        paths.forEachIndexed { i, path -> backup(i + 1, path, taken("2026:12:31 23:30:00", size = i)) }
        val losses = mutableMapOf(paths[0] to 2, paths[1] to 1)
        onRead = { path, fs ->
            val left = losses[path] ?: 0
            if (left > 0) {
                losses[path] = left - 1
                fs.close()
                throw RemoteFsException("reset")
            }
        }
        val proposal = prepare(*paths.toTypedArray())
        assertEquals(mapOf(paths[0] to ShareObstacle.UNREADABLE), proposal.leftOut())
        assertEquals(paths.drop(1), proposal.photos.map { it.key })
    }

    @Test
    fun `a connection lost while a video is read is no video without a date, although Android does not tell`() = runBlocking<Unit> {
        val path = "/photo/2026/06/VID-20260412-WA0007.mp4"
        backup(1, path, "20261231T120000.000Z".toByteArray() + ByteArray(100))
        var lost = false
        onRead = { _, fs ->
            if (!lost) {
                lost = true
                fs.close()
                throw RemoteFsException("reset")
            }
        }
        assertEquals(ShareDateOrigin.FILE, prepare(path).photos.single().date?.origin)
        // Also when the connection stays and only this file is refused.
        onRead = { _, _ -> throw RemoteFsException("permission denied") }
        assertEquals(mapOf(path to ShareObstacle.UNREADABLE), prepare(path).leftOut())
    }

    @Test
    fun `regression - the date of a video is read on an Android version without the newer methods of InputStream`() = runBlocking<Unit> {
        backup(1, "/photo/v.mp4", "20261231T120000.000Z".toByteArray() + ByteArray(100))
        val connect = f.connect
        f.connect = { configs ->
            val base = connect(configs)
            object : RemoteFs by base {
                override fun openRead(path: String, offset: Long): InputStream = OldAndroidInputStream(base.openRead(path, offset))
            }
        }
        assertEquals(LocalDate.of(2026, 12, 31), prepare("/photo/v.mp4").groups.single().date)
    }

    @Test
    fun `a link in the backup folder is not followed`() = runBlocking<Unit> {
        val path = "/photo/link.jpg"
        val content = taken("2026:12:31 23:30:00")
        backup(1, path, content)
        var type = RemoteNodeType.SYMLINK
        val connect = f.connect
        f.connect = { configs ->
            val base = connect(configs)
            object : RemoteFs by base {
                override fun lstat(path: String) = RemoteNode(type, content.size.toLong(), null)
            }
        }
        onRead = { _, _ -> error("the link is read") }
        for (other in RemoteNodeType.entries - RemoteNodeType.FILE) {
            type = other
            assertEquals("$other", mapOf(path to ShareObstacle.UNREADABLE), prepare(path).leftOut())
        }
        assertEquals(0L, bytesRead)
    }

    @Test
    fun `regression - without its backup folder a file is not called gone`() = runBlocking<Unit> {
        backup(1, "/photo/2026/12/a.jpg")
        f.nas.files.remove("/photo/2026/12/a.jpg")
        assertEquals(setOf(ShareObstacle.NAS_GONE), prepare("/photo/2026/12/a.jpg").leftOut().values.toSet())
        // The disk is not mounted.
        f.nas.dirs.removeAll { it == "/photo" || it.startsWith("/photo/") }
        assertEquals(setOf(ShareObstacle.UNREADABLE), prepare("/photo/2026/12/a.jpg").leftOut().values.toSet())
    }

    @Test
    fun `a NAS that cannot be reached is told for each photo, and a refused login is not tried again`() = runBlocking<Unit> {
        backup(1, "/photo/a.jpg")
        backup(2, "/photo/b.jpg")
        f.connect = { throw RemoteFsException("unreachable") }
        assertEquals(setOf(ShareObstacle.NAS_UNREACHABLE), prepare("/photo/a.jpg", "/photo/b.jpg").leftOut().values.toSet())
        var logins = 0
        f.connect = { logins++; throw AuthenticationFailedException("no") }
        assertEquals(mapOf("/photo/a.jpg" to ShareObstacle.NAS_LOGIN, "/photo/b.jpg" to ShareObstacle.NAS_LOGIN), prepare("/photo/a.jpg", "/photo/b.jpg").leftOut())
        assertEquals(1, logins)
        assertNull(proposer.prepareFromNas(listOf("/photo/a.jpg"), f.settings.copy(sharedDir = ""), ShareLayout.PER_DAY))
    }

    @Test
    fun `cancelling stops while a file is read, and a backup that runs does not hold it up`() = runBlocking<Unit> {
        for (n in 1..3) backup(n, "/photo/$n.jpg", taken("2026:12:31 23:30:00", size = n))
        f.nasLock.lock()
        val reading = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val read = mutableSetOf<String>()
        onRead = { path, _ -> read += path; reading.countDown(); goOn.await() }
        val job = launch(Dispatchers.Default) { prepare("/photo/1.jpg", "/photo/2.jpg", "/photo/3.jpg") }
        reading.await()
        job.cancel()
        goOn.countDown()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(setOf("/photo/1.jpg"), read)
        assertEquals(1, f.nas.connects)
    }

    @Test
    fun `an approved NAS photo is queued without a phone file and copied, and one that changed is refused`() = runBlocking<Unit> {
        val content = taken("2026:12:31 23:30:00", size = 1000)
        backup(1, "/photo/2026/12/a.jpg", content)
        backup(2, "/photo/2026/12/b.jpg", taken("2026:12:31 23:31:00", size = 1001))
        val proposal = prepare("/photo/2026/12/a.jpg", "/photo/2026/12/b.jpg")
        f.db.files().upsert(listOf(row(2, "/photo/2026/12/b.jpg", data(5))))

        val result = (proposer.submit(proposal) as ShareSubmission.Done).result

        assertEquals(ShareSubmitResult(1, 0, 0, listOf(ShareLeftOut("/photo/2026/12/b.jpg", "b.jpg", ShareObstacle.CHANGED))), result)
        val row = f.copies.nextPending()!!
        assertNull(row.sourceKey)
        assertEquals(Instant.parse("2026-12-31T22:30:00Z").toEpochMilli(), row.capturedAt)
        assertEquals("waits", listOf("/photo/2026/12/a.jpg"), prepare("/photo/2026/12/a.jpg").alreadyWaiting.map { it.key })

        assertEquals(ShareRun(1, 0, 0), f.runner().run())
        assertArrayEquals(content, f.nas.files["/photos/2026/20261231/a.jpg"])
        assertEquals(listOf("/photo/2026/12/a.jpg"), prepare("/photo/2026/12/a.jpg").alreadyShared.map { it.key })
    }
}
