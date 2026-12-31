// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareFixture.Companion.data
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class ShareProposerTest {
    private val f = ShareFixture()
    private val scope = CoroutineScope(SupervisorJob())
    private val target = ShareTarget(ShareFixture.HOST, "/photos")
    private val eve = LocalDate.of(2026, 12, 31)

    /** The phone as MediaStore shows it. */
    private val phone = mutableMapOf<String, ScannedFile>()
    private val embedded = mutableMapOf<String, Instant>()
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val closed = AtomicInteger()
    private val read: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var onRead: (ScannedFile) -> Unit = {}
    private val queue = ShareQueue(f.copies, f.db.files(), flow { emit(f.settings) }, kick = {}, clock = { 5 })
    private val proposer = ShareProposer(
        f.db.files(), f.copies, queue,
        phone = { key, _ -> phone[key]?.let(PhoneLookup::Found) ?: PhoneLookup.Missing(ShareObstacle.GONE) },
        dates = { file, _ ->
            read += file.key
            onRead(file)
            embedded[file.key]?.let { EmbeddedDate(it.atZone(zone).toLocalDate(), it) }
        },
        folders = ShareFolderLister(
            NasSessionProvider({ f.settings }, scope, { configs -> { f.connect(configs) } }), { f.settings }, f.nasLock, lockWaitMillis = 50,
        ),
        nas = { _, _, _ -> error("not asked for phone photos") },
        zone = { zone },
        clock = { Instant.parse("2027-01-02T12:00:00Z").toEpochMilli() },
    )

    @After
    fun tearDown() {
        scope.cancel()
        f.db.close()
    }

    private suspend fun ShareProposer.submitted(proposal: ShareProposal) = (submit(proposal) as ShareSubmission.Done).result

    /** Photo [n] is on the phone and backed up; [phoneDate] is what MediaStore says. */
    private suspend fun photo(n: Int, at: String? = null, name: String = "$n.jpg", phoneDate: String = "2026-06-15T10:00:00Z") {
        val row = f.file(n, data(n)).copy(name = name)
        f.db.files().upsert(listOf(row))
        phone[row.key] = ScannedFile(row.key, row.source, row.uri, name, name, row.size, row.modifiedAt, Instant.parse(phoneDate).toEpochMilli())
        at?.let { embedded[row.key] = Instant.parse(it) }
    }

    private suspend fun prepare(vararg n: Int, layout: ShareLayout = ShareLayout.PER_DAY, settings: NasSettings = f.settings) =
        proposer.prepare(n.map { "media:$it" }, settings, layout)!!

    private fun ShareProposal.problem() = (groups.first().folder as? ShareFolder.Unknown)?.problem

    @Test
    fun `photos are grouped by their day in the zone, also over midnight and a new year`() = runBlocking<Unit> {
        photo(1, "2026-12-31T22:59:00Z")
        photo(2, "2026-12-31T23:01:00Z")
        photo(3, "2026-12-30T23:01:00Z")
        f.nas.put("/photos/2026/20261231 new year's eve/x.jpg", byteArrayOf(1))
        f.nas.put("/photos/2026/20261231 file.txt", byteArrayOf(1))
        val connect = f.connect
        f.connect = { configs ->
            val base = connect(configs)
            object : RemoteFs by base {
                override fun close() {
                    base.close()
                    closed.incrementAndGet()
                }
            }
        }

        val proposal = prepare(1, 2, 3)

        assertEquals(
            listOf(
                Triple("2026", ShareFolder.Existing("20261231 new year's eve"), listOf("media:1", "media:3")),
                // No folder for 2027 on the NAS: that is not a problem.
                Triple("2027", ShareFolder.New("20270101", ""), listOf("media:2")),
            ),
            proposal.groups.map { g -> Triple(g.yearFolder, g.folder, g.photos.map { it.key }) },
        )
        assertTrue(proposal.isComplete)
        assertEquals(1, f.nas.connects)
        assertTrue("read only", f.shared().keys.all { it.startsWith("/photos/2026/20261231") } && "/photos/2027" !in f.nas.dirs)
        assertFalse(f.nasLock.isLocked)
        // The connection is closed in the background.
        withTimeout(10_000) { while (closed.get() == 0) delay(5) }
        assertEquals(1, closed.get())
    }

    @Test
    fun `a WhatsApp name counts and the date of the phone is only a suggestion`() = runBlocking<Unit> {
        photo(1, name = "IMG-20260412-WA0007.jpg", phoneDate = "2026-06-15T10:00:00Z")
        photo(2, name = "picture.jpg", phoneDate = "2026-06-15T10:00:00Z")
        photo(3, name = "old.jpg", phoneDate = "1970-01-01T00:00:01Z")

        val proposal = prepare(1, 2, 3)

        assertEquals("20260412", proposal.groups.single().folder.name)
        assertEquals(ShareDateOrigin.FILE_NAME, proposal.groups.single().photos.single().date!!.origin)
        assertEquals(listOf(Instant.parse("2026-06-15T10:00:00Z"), null), proposal.undated.map { it.suggestion })
        assertFalse(proposal.isComplete)
        assertEquals(ShareSubmission.Incomplete, proposer.submit(proposal))
        assertTrue(f.copies.pendingIds().isEmpty())
    }

    @Test
    fun `two matching folders are for the user to choose`() = runBlocking<Unit> {
        photo(1, "2026-12-31T12:00:00Z")
        f.nas.put("/photos/2026/20261231 a/x.jpg", byteArrayOf(1))
        f.nas.put("/photos/2026/20261231-b/x.jpg", byteArrayOf(1))
        val group = prepare(1).groups.single()
        assertEquals(ShareFolder.Choose to listOf("20261231 a", "20261231-b"), group.folder to group.existing)
    }

    @Test
    fun `a NAS that gives no folders is told and never read as no folders`() = runBlocking<Unit> {
        photo(1, "2026-12-31T12:00:00Z")
        val connect = f.connect
        f.connect = { throw RemoteFsException("unreachable") }
        val offline = prepare(1)
        assertEquals(ShareListProblem.UNREACHABLE, offline.problem())
        assertFalse(offline.isComplete)

        f.connect = { throw AuthenticationFailedException("no") }
        assertEquals(ShareListProblem.NEEDS_USER, prepare(1).problem())

        f.connect = connect
        f.nas.put("/photos/2026/20261231/x.jpg", byteArrayOf(1))
        f.nas.unreadable += "/photos/2026"
        assertEquals(ShareListProblem.LIST_FAILED, prepare(1).problem())
        f.nas.unreadable.clear()
        f.before = { op, path, fs ->
            if (op == "stat" && path == "/photos/2026") {
                fs.close()
                throw RemoteFsException("connection lost")
            }
        }
        assertEquals(ShareListProblem.UNREACHABLE, prepare(1).problem())
        f.before = { _, _, _ -> }

        val edited = offline.withNewFolder(eve, "party")
        assertEquals("20261231 party", proposer.listFolders(edited).groups.single().folder.name)

        f.settings = f.settings.copy(sharedDir = "/gone")
        assertEquals(ShareListProblem.SHARED_FOLDER_MISSING, prepare(1).problem())
        assertEquals(ShareListProblem.TARGET_CHANGED, proposer.listFolders(offline).problem())
    }

    @Test
    fun `a busy NAS is told in time and without a login, and the month layout does not need it`() = runBlocking<Unit> {
        photo(1, "2026-12-31T12:00:00Z")
        f.nasLock.lock()
        assertEquals(ShareListProblem.BUSY, prepare(1).problem())
        assertEquals("12", prepare(1, layout = ShareLayout.PER_MONTH).groups.single().folder.name)
        assertEquals(0, f.nas.connects)
        f.nasLock.unlock()
        assertEquals("20261231", prepare(1).groups.single().folder.name)
    }

    @Test
    fun `the NAS is not held while connecting and only for one year at a time`() = runBlocking<Unit> {
        photo(1, "2026-12-31T12:00:00Z")
        photo(2, "2025-12-31T12:00:00Z")
        val held = Collections.synchronizedList(mutableListOf<Boolean>())
        val connect = f.connect
        f.connect = { held += f.nasLock.isLocked; connect(it) }
        val listed = Collections.synchronizedList(mutableListOf<String>())
        f.before = { _, path, _ -> if (f.nasLock.isLocked) listed += path }
        // Another task takes the lock between two years: the rest is busy, what was found stays.
        f.after = { _, path -> if (path == "/photos/2025") scope.launch(Dispatchers.Unconfined) { f.nasLock.lock() } }

        val proposal = prepare(1, 2)

        assertEquals(listOf(false), held)
        assertEquals(listOf("/photos", "/photos/2025"), listed)
        assertEquals(listOf(ShareFolder.New("20251231", ""), ShareFolder.Unknown(ShareListProblem.BUSY)), proposal.groups.map { it.folder })
    }

    @Test
    fun `only a file as it was backed up in the folder set up now can be shared`() = runBlocking<Unit> {
        for (n in 1..8) photo(n, "2026-12-31T12:00:00Z")
        val files = f.db.files()
        files.upsert(listOf(files.get("media:2")!!.copy(status = BackupStatus.NAS_GONE)))
        files.upsert(listOf(files.get("media:3")!!.copy(remotePath = "/earlier/3.jpg")))
        files.upsert(listOf(files.get("media:4")!!.copy(status = BackupStatus.PENDING, sha256 = null, remotePath = null)))
        // Edited after its backup, and no scan saw that yet.
        phone["media:5"] = phone.getValue("media:5").copy(modifiedAt = 2)
        // Another file proves the content of the row, but the row is of an older version.
        files.upsert(listOf(files.get("media:6")!!.copy(status = BackupStatus.PENDING), f.file(9, data(6))))
        phone -= "media:7"
        files.delete(listOf("media:8"))

        val proposal = prepare(1, 2, 3, 4, 5, 6, 7, 8)

        assertEquals(listOf("media:1"), proposal.photos.map { it.key })
        assertEquals(
            listOf(2, 3, 4, 5, 6, 8).map { "media:$it" to ShareObstacle.NOT_BACKED_UP }.toSet() + ("media:7" to ShareObstacle.GONE),
            proposal.notShareable.map { it.key to it.obstacle }.toSet(),
        )
        assertEquals("not read", listOf("media:1"), read)
    }

    @Test
    fun `a file that cannot be read does not stop the others`() = runBlocking<Unit> {
        for (n in 1..3) photo(n, "2026-12-31T12:00:00Z")
        onRead = { if (it.key == "media:2") throw IOException("bad sector") }
        val proposal = prepare(1, 2, 3)
        assertEquals(listOf("media:1", "media:3"), proposal.photos.map { it.key })
        assertEquals(listOf(ShareLeftOut("media:2", "2.jpg", ShareObstacle.UNREADABLE)), proposal.notShareable)
    }

    @Test
    fun `cancelling stops before the next file`() = runBlocking<Unit> {
        for (n in 1..3) photo(n, "2026-12-31T12:00:00Z")
        val reading = CompletableDeferred<Unit>()
        val goOn = CountDownLatch(1)
        onRead = {
            reading.complete(Unit)
            goOn.await()
        }
        val job = launch(Dispatchers.Default) { prepare(1, 2, 3) }
        reading.await()
        job.cancel()
        goOn.countDown()
        job.cancelAndJoin()
        assertEquals(listOf("media:1"), read)
        assertEquals(0, f.nas.connects)
    }

    @Test
    fun `an approved proposal is queued with its folder and the capture date`() = runBlocking<Unit> {
        photo(1, "2026-12-31T22:59:00Z")
        photo(2, name = "IMG-20260412-WA0007.jpg")
        val proposal = prepare(1, 2).withNewFolder(eve, "party")

        assertEquals(ShareSubmitResult(2, 0, 0, emptyList()), proposer.submitted(proposal))

        val rows = f.copies.pendingIds().map { f.copies.get(it)!! }.sortedBy { it.sourceKey }
        assertEquals(listOf("2026/20261231 party/1.jpg", "2026/20260412/IMG-20260412-WA0007.jpg"), rows.map { "${it.yearFolder}/${it.folder}/${it.name}" })
        assertEquals(listOf("2026-12-31T22:59:00Z", "2026-04-12T10:00:00Z"), rows.map { Instant.ofEpochMilli(it.capturedAt!!).toString() })
        assertEquals(listOf("media:1" to Sha256.of(data(1)), "media:2" to Sha256.of(data(2))), rows.map { it.sourceKey to it.sha256 })
        assertEquals("a second tap", ShareSubmitResult(0, 2, 0, emptyList()), proposer.submitted(proposal))
    }

    @Test
    fun `what waits or was shared is apart, and can be shared again only when asked`() = runBlocking<Unit> {
        for (n in 1..3) photo(n, "2026-12-31T12:00:00Z")
        proposer.submit(prepare(1, 2, 3))
        val ids = f.copies.pendingIds().associateBy { f.copies.get(it)!!.sourceKey }
        f.copies.markDone(ids.getValue("media:2"), "/photos/2026/20261231/2.jpg", null, 6)
        f.copies.markFailed(ids.getValue("media:3"), "NAS_ERROR", 6)

        val proposal = prepare(1, 2, 3)

        assertEquals(
            listOf("media:3") to (listOf("media:1") to listOf("media:2")),
            proposal.photos.map { it.key } to (proposal.alreadyWaiting.map { it.key } to proposal.alreadyShared.map { it.key }),
        )
        val again = proposal.shareAgain(setOf("media:2"))
        assertTrue(again.alreadyShared.isEmpty())
        assertEquals(ShareSubmitResult(2, 0, 0, emptyList()), proposer.submitted(again))
    }

    @Test
    fun `what changed between the proposal and the approval is refused with its reason`() = runBlocking<Unit> {
        for (n in 1..6) photo(n, "2026-12-31T12:00:00Z")
        val proposal = prepare(1, 2, 3, 4, 5, 6)
        phone["media:2"] = phone.getValue("media:2").copy(size = 5, modifiedAt = 7)
        phone -= "media:3"
        f.db.files().upsert(listOf(f.file(4, data(4)).copy(status = BackupStatus.NAS_GONE)))
        val copy = f.copy(5, data(5))
        f.copies.enqueue(listOf(copy))
        f.copies.markDone(copy.id, "/photos/2026/20261231/5.jpg", null, 6)
        f.copies.enqueue(listOf(f.copy(6, data(6)).copy(folder = "20261230 other")))

        val result = proposer.submitted(proposal)

        assertEquals(Triple(1, 1, 1), Triple(result.queued, result.alreadyWaiting, result.alreadyShared))
        assertEquals(
            mapOf("media:2" to ShareObstacle.CHANGED, "media:3" to ShareObstacle.GONE, "media:4" to ShareObstacle.NOT_BACKED_UP),
            result.refused.associate { it.key to it.obstacle },
        )
        f.settings = f.settings.copy(sharedDir = "/other")
        val rest = proposal.without(setOf("media:1", "media:2", "media:3", "media:5", "media:6"))
        assertEquals(ShareSubmission.NotListed(ShareListProblem.TARGET_CHANGED), proposer.submit(rest))
        assertEquals(listOf(ShareObstacle.TARGET_CHANGED), proposer.submitted(rest.copy(layout = ShareLayout.PER_MONTH)).refused.map { it.obstacle })
    }

    @Test
    fun `without a shared folder there is no proposal`() = runBlocking<Unit> {
        photo(1)
        assertNull(proposer.prepare(listOf("media:1"), f.settings.copy(sharedDir = ""), ShareLayout.PER_DAY))
        assertEquals(target, prepare(1).target)
    }

    @Test
    fun `regression - a photo joins the folder that an earlier approval waits for`() = runBlocking<Unit> {
        photo(1, "2026-12-31T12:00:00Z")
        photo(2, "2026-12-31T13:00:00Z")
        proposer.submitted(prepare(1).withNewFolder(eve, "party"))

        val second = prepare(2)

        assertEquals(ShareFolder.Existing("20261231 party", waiting = true), second.groups.single().folder)
        assertEquals(1, proposer.submitted(second).queued)
        assertEquals(setOf("20261231 party"), f.copies.pendingIds().map { f.copies.get(it)!!.folder }.toSet())
    }

    @Test
    fun `regression - a photo joins the folder of a failed copy, which is not said to be on the NAS`() = runBlocking<Unit> {
        photo(1, "2026-12-31T12:00:00Z")
        photo(2, "2026-12-31T13:00:00Z")
        proposer.submitted(prepare(1).withNewFolder(eve, "party"))
        f.copies.markFailed(f.copies.nextPending()!!.id, "NAS_ERROR", 6)

        val again = prepare(1, 2)

        assertEquals(ShareFolder.Existing("20261231 party", failed = true), again.groups.single().folder)
        assertEquals(emptyList<String>() to listOf("20261231 party"), again.groups.single().existing to again.groups.single().failed)
        assertEquals(2, proposer.submitted(again).queued)
        assertEquals(setOf("20261231 party"), f.copies.pendingIds().map { f.copies.get(it)!!.folder }.toSet())
    }

    @Test
    fun `folders that changed since the proposal queue nothing and are shown first`() = runBlocking<Unit> {
        photo(1, "2026-12-31T12:00:00Z")
        val new = prepare(1).withNewFolder(eve, "party")
        f.nas.put("/photos/2026/20261231 fireworks/x.jpg", byteArrayOf(1))

        val changed = (proposer.submit(new) as ShareSubmission.FoldersChanged).proposal

        assertTrue(f.copies.pendingIds().isEmpty())
        assertEquals(listOf("20261231 fireworks"), changed.groups.single().existing)
        val existing = changed.withExistingFolder(eve, "20261231 fireworks")
        f.nas.files.clear()
        f.nas.dirs -= "/photos/2026/20261231 fireworks"
        val gone = (proposer.submit(existing) as ShareSubmission.FoldersChanged).proposal
        assertEquals(ShareFolder.New("20261231", ""), gone.groups.single().folder)
        assertTrue(f.copies.pendingIds().isEmpty())

        // Another folder next to the chosen one changes nothing, and what the user saw is approved.
        f.nas.put("/photos/2026/20261231 fireworks/x.jpg", byteArrayOf(1))
        f.nas.put("/photos/2026/20261231 b/x.jpg", byteArrayOf(1))
        assertEquals(1, proposer.submitted(existing).queued)
        assertEquals("20261231 fireworks", f.copies.nextPending()!!.folder)
    }

    @Test
    fun `an approval while the folders cannot be listed queues nothing`() = runBlocking<Unit> {
        photo(1, "2026-12-31T12:00:00Z")
        val proposal = prepare(1)
        f.nasLock.lock()
        assertEquals(ShareSubmission.NotListed(ShareListProblem.BUSY), proposer.submit(proposal))
        f.nasLock.unlock()
        f.nas.failConnects = 1
        assertEquals(ShareSubmission.NotListed(ShareListProblem.UNREACHABLE), proposer.submit(proposal))
        assertTrue(f.copies.pendingIds().isEmpty())
        assertEquals(1, proposer.submitted(proposal).queued)
    }

    @Test
    fun `an approval cancelled just before it is stored queues nothing`() = runBlocking<Unit> {
        photo(1, "2026-12-31T12:00:00Z")
        for (layout in ShareLayout.entries) {
            var asked = 0
            val job = launch {
                proposer.submit(prepare(1, layout = layout)) {
                    asked++
                    throw kotlin.coroutines.cancellation.CancellationException("cancelled")
                }
            }
            job.join()
            assertEquals(1, asked)
        }
        assertTrue(f.copies.pendingIds().isEmpty())
        f.nasLock.lock()
        assertEquals(ShareSubmission.NotListed(ShareListProblem.BUSY), proposer.submit(prepare(1).withYears(mapOf("2026" to YearFolders.Known(emptyList())))) { error("nothing to store") })
        f.nasLock.unlock()
    }

    @Test
    fun `regression - a link for the day is told and is no reason for a new folder`() = runBlocking<Unit> {
        photo(1, "2026-12-31T12:00:00Z")
        val before = prepare(1)
        f.nas.put("/photos/2026/20261230/x.jpg", byteArrayOf(1))
        val connect = f.connect
        f.connect = { configs ->
            val base = connect(configs)
            object : RemoteFs by base {
                override fun list(path: String) = base.list(path) + RemoteEntry("$path/20261231 a", "20261231 a", 0, false, null, isLink = true)
            }
        }
        val group = prepare(1).groups.single()
        assertEquals(ShareFolder.Linked to listOf("20261231 a"), group.folder to group.links)
        assertTrue(proposer.submit(before) is ShareSubmission.FoldersChanged)
    }

    @Test
    fun `regression - the same content twice is queued once per folder`() = runBlocking<Unit> {
        for (n in 1..3) {
            photo(n, "2026-12-31T12:00:00Z")
            val same = f.file(n, data(1))
            f.db.files().upsert(listOf(same))
            phone[same.key] = phone.getValue(same.key).copy(size = same.size)
        }
        val proposal = prepare(1, 2, 3).withDay(setOf("media:3"), eve.minusDays(1))
        assertEquals(ShareSubmitResult(2, 1, 0, emptyList()), proposer.submitted(proposal))
        assertEquals(setOf("20261230/3.jpg", "20261231/1.jpg"), f.copies.pendingIds().map { id -> f.copies.get(id)!!.let { "${it.folder}/${it.name}" } }.toSet())
    }

    @Test
    fun `a file that is not found is gone only when the app would see it`() {
        var visible = true
        val files = MediaStoreSharePhoneFiles(scanOne = { null }, covers = { { visible } }, seesAll = { visible })
        fun why(key: String, known: Boolean = true) = (files.find(key, f.file(1, data(1)).takeIf { known }) as PhoneLookup.Missing).obstacle
        assertEquals(listOf(ShareObstacle.GONE, ShareObstacle.GONE), listOf(why("media:1"), why("media:1", known = false)))
        visible = false
        assertEquals(listOf(ShareObstacle.NO_ACCESS, ShareObstacle.NO_ACCESS), listOf(why("media:1"), why("media:1", known = false)))
        for (key in listOf("folder:1", "1", "media:x")) assertEquals(key, ShareObstacle.NOT_IN_GALLERY, why(key))
    }
}
