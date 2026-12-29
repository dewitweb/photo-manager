// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.FULL_SYNCHRONOUS_SQL
import io.github.dewitweb.nasbackup.app.data.GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.setFullSynchronous
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
class NasDeleteQueueTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val name = "queue-${System.nanoTime()}.db"
    private lateinit var db: BackupDatabase
    private lateinit var installDir: File
    private lateinit var identity: InstallIdentity
    private var now = 1_000L
    private var kicks = 0
    private var nasScope = SCOPE
    private var phone = mapOf<String, PhoneItemState>()
    private val recorded = ArrayList<String>()
    private val synced = ArrayList<File>()
    private val before = PhoneItemState(trashed = false, size = 3, modifiedAt = 10)
    private val trashed = before.copy(trashed = true)

    // A file database in WAL mode, like the app's, so the durability checks run on the real journal.
    private fun open(file: String, mode: RoomDatabase.JournalMode = RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING) =
        Room.databaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java, file)
            .setJournalMode(mode)
            .allowMainThreadQueries()
            .build()

    @Before
    fun setUp() {
        db = open(name)
        installDir = tmp.newFolder("install")
        identity = identity(installDir)
    }

    @After
    fun tearDown() = db.close()

    /** The folder sync is noted here; the JVM cannot run Android's fsync of a folder. */
    private fun identity(dir: File) = InstallIdentity(dir, syncDir = { synced += it })

    private fun queue(
        on: BackupDatabase = db,
        identity: InstallIdentity = this.identity,
        prepare: ((BackupDatabase) -> Unit)? = null,
    ) = NasDeleteQueue(
        on, identity, scope = { nasScope }, phoneStates = { uris -> phone.filterKeys { it in uris } }, recordTrashed = { recorded += it },
        kickWorker = { kicks++ }, clock = { now }, prepareDurable = prepare ?: { it.requireFullSynchronous() },
    )

    private fun uri(key: String) = "content://media/external/images/media/$key"

    private fun item(path: String, vararg members: Pair<String, String>) = ArmItem(
        nasPath = path, sha256 = SHA, size = 3, name = path.substringAfterLast('/'), capturedAt = 1, afterNas = AfterNasDelete.BACK_UP_AGAIN,
        members = members.map { (key, request) -> ArmMember(key, uri(key), request, before) },
    )

    private fun row(key: String, path: String, lastError: String? = null) = BackupFileEntity(
        key = key, source = "media", uri = uri(key), name = path.substringAfterLast('/'), relativePath = "DCIM", size = 3,
        modifiedAt = 10, capturedAt = 1, status = BackupStatus.PHONE_GONE, sha256 = SHA, remotePath = path, lastError = lastError,
    )

    private suspend fun state(q: NasDeleteQueue, id: String) = q.intents.first().single { it.id == id }

    /** A BOTH delete whose phone item Android trashed: its record is the app's own deletion, the request waits. */
    private suspend fun waiting(q: NasDeleteQueue, path: String, key: String, on: BackupDatabase = db): String {
        on.files().upsert(listOf(row(key, path, DELETED_IN_APP)))
        val request = "r-$key"
        val id = q.arm("approval-$key", SCOPE, listOf(item(path, key to request))).armed.getValue(path)
        q.onTrashResult(request, ok = true, states = mapOf(uri(key) to trashed))
        return id
    }

    @Test
    fun `an older BOTH approval cannot delete a path indexed after it was queued`() = runTest {
        val q = queue()
        val original = waiting(q, "/p/a.jpg", "media:1")
        val normal = waiting(q, "/p/b.jpg", "media:2")
        db.nasOriginals().protect("host", "/p", listOf("/p/a.jpg"))
        val owner = identity.owner("run")
        assertTrue(q.claim(original, owner))
        assertEquals(SendPermit.Refused(IntentState.NEEDS_REVIEW, IntentNote.NEEDS_USER), q.markSent(original, owner))
        assertTrue(q.claim(normal, owner))
        assertEquals(SendPermit.Sent, q.markSent(normal, owner))
    }

    @Test
    fun `a protected original needs its own explicit approval`() = runTest {
        val q = queue()
        db.nasOriginals().protect("host", "/p", listOf("/p/a.jpg"))
        val item = item("/p/a.jpg", "media:1" to "r1")
        assertEquals(IntentNote.NEEDS_USER, q.arm("approval", SCOPE, listOf(item)).skipped["/p/a.jpg"])
        assertTrue(q.arm("approved", SCOPE, listOf(item.copy(originalApproved = true))).armed.containsKey("/p/a.jpg"))
    }

    @Test
    fun `only Android's OK with every phone item in the trash lets a NAS delete wait, and only once`() = runTest {
        val q = queue()
        val ids = q.arm(
            "approval",
            SCOPE,
            listOf(item("/p/a.jpg", "media:1" to "r1", "media:2" to "r1"), item("/p/b.jpg", "media:3" to "r1"), item("/p/c.jpg", "media:4" to "r2")),
        ).armed
        // A result that may still come after a restart is never guessed: recovery leaves armed requests alone.
        q.recover()
        assertEquals(IntentState.ARMED, state(q, ids.getValue("/p/a.jpg")).state)

        val states = mapOf(uri("media:1") to trashed, uri("media:2") to trashed, uri("media:3") to before)
        val first = q.onTrashResult("r1", ok = true, states = states)
        assertEquals(listOf(ids.getValue("/p/a.jpg")), first.waiting)
        assertEquals(listOf(ids.getValue("/p/b.jpg")), first.cancelled)
        assertEquals(IntentNote.PHONE_NOT_TRASHED, state(q, ids.getValue("/p/b.jpg")).note)
        assertEquals(listOf("media:1", "media:2"), recorded)
        assertEquals(TrashOutcome(emptyList(), emptyList(), emptyList()), q.onTrashResult("r1", ok = true, states = states))

        q.onTrashResult("r2", ok = false, states = mapOf(uri("media:4") to trashed))
        assertEquals(IntentState.CANCELLED, state(q, ids.getValue("/p/c.jpg")).state)
        assertEquals(IntentNote.DECLINED, state(q, ids.getValue("/p/c.jpg")).note)
        assertEquals(1, kicks)
    }

    @Test
    fun `a NAS file waits for the trash of all its phone items across Android requests`() = runTest {
        val q = queue()
        val id = q.arm("approval", SCOPE, listOf(item("/p/a.jpg", "media:1" to "r1", "media:2" to "r2"))).armed.getValue("/p/a.jpg")
        assertEquals(listOf(id), q.onTrashResult("r1", true, mapOf(uri("media:1") to trashed)).armed)
        assertEquals(listOf(id), q.onTrashResult("r2", true, mapOf(uri("media:2") to trashed)).waiting)
    }

    @Test
    fun `SENT commits with synchronous FULL on every connection, a cancel before it wins, and it survives a reopen`() = runTest {
        val q = queue()
        val a = waiting(q, "/p/a.jpg", "media:1")
        val b = waiting(q, "/p/b.jpg", "media:2")
        val owner = identity.owner("run")

        assertTrue(q.claim(a, owner))
        assertEquals(CancelResult.Cancelled, q.cancel(a))
        assertEquals(SendPermit.Lost, q.markSent(a, owner))
        assertEquals(IntentState.CANCELLED, state(q, a).state)

        assertTrue(q.claim(b, owner))
        assertEquals(SendPermit.Sent, q.markSent(b, owner))
        assertEquals(CancelResult.TooLate, q.cancel(b))
        val other = Executors.newSingleThreadExecutor()
        try {
            val sync = other.submit(Callable { db.query("PRAGMA synchronous", null).use { it.moveToFirst(); it.getInt(0) } }).get()
            assertEquals(2, sync)
        } finally {
            other.shutdown()
        }

        db.close()
        db = open(name)
        val restarted = queue(identity = identity(installDir))
        assertFalse(restarted.recover())
        assertEquals(IntentState.NEEDS_REVIEW, state(restarted, b).state)
        assertEquals(IntentNote.SENT_UNKNOWN, state(restarted, b).note)
        assertTrue(state(restarted, b).sent)
    }

    @Test
    fun `without FULL, inside another transaction or without WAL nothing is sent`() = runTest {
        val normal = queue(prepare = { it.openHelper.writableDatabase.execPerConnectionSQL("PRAGMA synchronous = NORMAL", null) })
        val a = waiting(normal, "/p/a.jpg", "media:1")
        val owner = identity.owner("run")
        assertTrue(normal.claim(a, owner))
        assertTrue(normal.markSent(a, owner) is SendPermit.NotDurable)
        assertEquals(IntentState.CLAIMED, state(normal, a).state)

        val q = queue()
        assertTrue(db.runInTransaction(Callable { q.markSent(a, owner) }) is SendPermit.NotDurable)
        assertFalse(state(q, a).sent)
        assertTrue(q.release(a, owner, IntentState.WAITING, null))

        // The SENT write happens and the check after it fails: the whole transaction is rolled back.
        val plain = open("plain-$name", RoomDatabase.JournalMode.TRUNCATE)
        try {
            val p = queue(on = plain)
            val b = waiting(p, "/p/b.jpg", "media:2", on = plain)
            assertTrue(p.claim(b, owner))
            assertTrue(p.markSent(b, owner) is SendPermit.NotDurable)
            assertEquals(IntentState.CLAIMED, state(p, b).state)
            assertFalse(state(p, b).sent)
        } finally {
            plain.close()
        }
    }

    @Test
    fun `the SENT step refuses when the NAS file's references changed after the claim`() = runTest {
        val q = queue()
        val a = waiting(q, "/p/a.jpg", "media:1")
        val b = waiting(q, "/p/b.jpg", "media:2")
        val owner = identity.owner("run")
        assertTrue(q.claim(a, owner))
        assertTrue(q.claim(b, owner))

        db.files().upsert(listOf(row("media:9", "/p/a.jpg")))
        assertEquals(SendPermit.Refused(IntentState.NEEDS_REVIEW, IntentNote.SHARED), q.markSent(a, owner))
        db.locks().lock(LockEntity(LockScope.NAS, "/p/b.jpg"))
        assertEquals(SendPermit.Refused(IntentState.BLOCKED, IntentNote.LOCKED), q.markSent(b, owner))
        assertFalse(state(q, a).sent)
        assertFalse(state(q, b).sent)
    }

    @Test
    fun `claims belong to their owner, and a SENT is never replayed or released`() = runTest {
        val q = queue()
        val a = waiting(q, "/p/a.jpg", "media:1")
        val owner = identity.owner("run")
        val other = identity.owner("other")
        assertTrue(q.claim(a, owner))
        assertFalse(q.claim(a, other))
        assertFalse(q.release(a, other, IntentState.WAITING, null))
        assertEquals(SendPermit.Lost, q.markSent(a, other))
        assertEquals(SendPermit.Sent, q.markSent(a, owner))
        assertFalse(q.release(a, owner, IntentState.WAITING, null))
        assertTrue(q.sentFailed(a, owner))
        assertEquals(IntentNote.SENT_UNKNOWN, state(q, a).note)
        assertEquals(emptyList<Any>(), q.runnable())
        assertFalse(q.claim(a, owner))
        assertEquals(CloseResult.NOT_CLOSED, q.closeReview(a, ReviewDecision.KEEP_NAS))
        now += NasDeleteQueue.CLOSE_AFTER_MS
        assertEquals(CloseResult.CLOSED, q.closeReview(a, ReviewDecision.ACKNOWLEDGE))
        assertEquals(IntentState.CLOSED, state(q, a).state)
    }

    @Test
    fun `closing a sent request takes the proof of a backup from the rows of its NAS file only`() = runTest {
        val q = queue()
        val lost = waiting(q, "/p/a.jpg", "media:1")
        val unrecorded = waiting(q, "/p/b.jpg", "media:2")
        waiting(q, "/p/c.jpg", "media:3")
        val owner = identity.owner("run")
        listOf(lost, unrecorded).forEach {
            assertTrue(q.claim(it, owner))
            assertEquals(SendPermit.Sent, q.markSent(it, owner))
        }
        // Not ended yet: nothing to close, nothing changes.
        assertEquals(CloseResult.NOT_CLOSED, q.closeReview(lost, ReviewDecision.ACKNOWLEDGE))
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:1")!!.status)
        assertTrue(q.sentFailed(lost, owner))
        assertTrue(q.completeAcked(unrecorded, owner) { false } is AckOutcome.Unrecorded)
        // Taken back from the trash and seen by a scan.
        db.files().upsert(listOf(row("media:2", "/p/b.jpg").copy(status = BackupStatus.DONE)))

        // The NAS may still finish the remove: both stay open, also right before the hour is over.
        now += NasDeleteQueue.CLOSE_AFTER_MS - 1
        assertEquals(CloseResult.TOO_EARLY, q.closeReview(lost, ReviewDecision.ACKNOWLEDGE))
        assertEquals(CloseResult.TOO_EARLY, q.closeReview(unrecorded, ReviewDecision.ACKNOWLEDGE))
        assertEquals(IntentState.NEEDS_REVIEW, state(q, lost).state)
        assertTrue(q.openOn("/p/b.jpg"))
        assertEquals(BackupStatus.DONE, db.files().get("media:2")!!.status)
        now += 1
        assertEquals(CloseResult.CLOSED, q.closeReview(lost, ReviewDecision.ACKNOWLEDGE))
        assertEquals(CloseResult.CLOSED, q.closeReview(unrecorded, ReviewDecision.ACKNOWLEDGE))

        suspend fun state(key: String) = db.files().get(key)!!.let { it.status to it.lastError }
        assertEquals(BackupStatus.BOTH_GONE to DELETED_IN_APP, state("media:1"))
        assertEquals(BackupStatus.NAS_GONE to GONE_ACKNOWLEDGED, state("media:2"))
        assertEquals(BackupStatus.PHONE_GONE to DELETED_IN_APP, state("media:3"))
        // Closed once: a later backup of the file keeps its proof.
        db.files().upsert(listOf(row("media:2", "/p/b.jpg").copy(status = BackupStatus.DONE)))
        assertEquals(CloseResult.NOT_CLOSED, q.closeReview(unrecorded, ReviewDecision.ACKNOWLEDGE))
        assertEquals(BackupStatus.DONE, db.files().get("media:2")!!.status)
    }

    @Test
    fun `with the clock set back a sent request only waits longer before it can be closed`() = runTest {
        now = 10 * NasDeleteQueue.CLOSE_AFTER_MS
        val q = queue()
        val sent = waiting(q, "/p/a.jpg", "media:1")
        val owner = identity.owner("run")
        assertTrue(q.claim(sent, owner))
        assertEquals(SendPermit.Sent, q.markSent(sent, owner))
        assertTrue(q.sentFailed(sent, owner))
        val sentAt = now

        now = NasDeleteQueue.CLOSE_AFTER_MS
        assertEquals(CloseResult.TOO_EARLY, q.closeReview(sent, ReviewDecision.ACKNOWLEDGE))
        assertTrue(q.openOn("/p/a.jpg"))
        // Other requests go on as usual.
        val other = waiting(q, "/p/b.jpg", "media:2")
        assertEquals(listOf(other), q.runnable().map { it.id })
        assertTrue(q.claim(other, owner))
        assertEquals(SendPermit.Sent, q.markSent(other, owner))
        assertEquals(AckOutcome.Done, q.completeAcked(other, owner) { true })

        now = sentAt + NasDeleteQueue.CLOSE_AFTER_MS
        assertEquals(CloseResult.CLOSED, q.closeReview(sent, ReviewDecision.ACKNOWLEDGE))
    }

    @Test
    fun `after a restart a dead claim waits again and a SENT needs review`() = runTest {
        val q = queue()
        val a = waiting(q, "/p/a.jpg", "media:1")
        val b = waiting(q, "/p/b.jpg", "media:2")
        val old = identity.owner("run")
        assertTrue(q.claim(a, old))
        assertTrue(q.claim(b, old))
        assertEquals(SendPermit.Sent, q.markSent(b, old))
        q.recover()
        assertEquals(IntentState.CLAIMED, state(q, a).state)

        val restarted = queue(identity = identity(installDir))
        assertTrue(restarted.recover())
        assertEquals(IntentState.WAITING, state(restarted, a).state)
        assertEquals(IntentState.NEEDS_REVIEW, state(restarted, b).state)
        assertEquals(listOf(a), restarted.runnable().map { it.id })
        assertEquals(CancelResult.TooLate, restarted.cancel(b))
        assertFalse(q.release(a, old, IntentState.BLOCKED, null))
    }

    @Test
    fun `an acknowledged remove is recorded only together with the forget`() = runTest {
        val q = queue()
        val a = waiting(q, "/p/a.jpg", "media:1")
        val b = waiting(q, "/p/b.jpg", "media:2")
        val owner = identity.owner("run")
        listOf(a, b).forEach {
            assertTrue(q.claim(it, owner))
            assertEquals(SendPermit.Sent, q.markSent(it, owner))
        }

        assertTrue(q.completeAcked(a, owner) { db.files().delete(listOf("media:1")); false } is AckOutcome.Unrecorded)
        assertNotNull(db.files().get("media:1"))
        assertEquals(IntentNote.ACK_UNRECORDED, state(q, a).note)

        assertEquals(AckOutcome.Done, q.completeAcked(b, owner) { db.files().delete(listOf("media:2")); true })
        assertNull(db.files().get("media:2"))
        assertEquals(IntentState.DONE, state(q, b).state)
    }

    @Test
    fun `NAS-only deletes protect every unselected reference, intentional deletions included`() = runTest {
        db.files().upsert(listOf(row("media:1", "/p/a.jpg", lastError = DELETED_IN_APP), row("media:2", "/p/a.jpg"), row("media:3", "/p/b.jpg")))
        db.locks().lock(LockEntity(LockScope.NAS, "/p/b.jpg"))
        val q = queue()
        fun only(path: String, vararg keys: String) = NasOnlyItem(path, SHA, 3, "x.jpg", 1, keys.toSet(), NasPin(3, 20), SCOPE)

        assertEquals(EnqueueResult.Refused(mapOf("media:2" to IntentNote.SHARED)), q.enqueueNasOnly(listOf(only("/p/a.jpg", "media:2"))))
        assertEquals(EnqueueResult.Refused(mapOf("media:3" to IntentNote.LOCKED)), q.enqueueNasOnly(listOf(only("/p/b.jpg", "media:3"))))
        val queued = q.enqueueNasOnly(listOf(only("/p/a.jpg", "media:1", "media:2"))) as EnqueueResult.Queued
        val pending = state(q, queued.ids.single())
        assertEquals(IntentState.WAITING, pending.state)
        assertEquals(listOf("media:1", "media:2"), pending.keys)
        assertEquals(
            EnqueueResult.Refused(mapOf("media:1" to IntentNote.ALREADY_QUEUED, "media:2" to IntentNote.ALREADY_QUEUED)),
            q.enqueueNasOnly(listOf(only("/p/a.jpg", "media:1", "media:2"))),
        )
        assertEquals(1, kicks)
    }

    @Test
    fun `requests of another installation are never seen or changed`() = runTest {
        val q = queue()
        val a = waiting(q, "/p/a.jpg", "media:1")
        val other = queue(identity = identity(tmp.newFolder("other")))
        assertEquals(emptyList<PendingNasDelete>(), other.intents.first())
        assertEquals(CancelResult.NotFound, other.cancel(a))
        assertFalse(other.recover())
        assertEquals(IntentState.WAITING, state(q, a).state)
    }

    @Test
    fun `a stale armed request waits only after the user confirms it with the phone item in the trash`() = runTest {
        val q = queue()
        val ids = q.arm("approval", SCOPE, listOf(item("/p/a.jpg", "media:1" to "r1"), item("/p/b.jpg", "media:2" to "r2"))).armed
        now += NasDeleteQueue.ARM_STALE_MS
        assertEquals(IntentNote.ARM_STALE, state(q, ids.getValue("/p/a.jpg")).note)
        phone = mapOf(uri("media:1") to trashed, uri("media:2") to before)
        assertTrue(q.confirmStaleArm(ids.getValue("/p/a.jpg")))
        assertEquals(IntentState.WAITING, state(q, ids.getValue("/p/a.jpg")).state)
        assertEquals(listOf("media:1"), recorded)
        assertFalse(q.confirmStaleArm(ids.getValue("/p/b.jpg")))
        assertEquals(IntentState.CANCELLED, state(q, ids.getValue("/p/b.jpg")).state)
    }

    @Test
    fun `NAS paths that cannot be armed are reported, and an empty NAS-only request is refused`() = runTest {
        val q = queue()
        assertEquals(setOf("/p/a.jpg"), q.arm("approval", SCOPE, listOf(item("/p/a.jpg", "media:1" to "r1"))).armed.keys)
        val second = q.arm(
            "approval-2",
            SCOPE,
            listOf(item("/p/a.jpg", "media:2" to "r2"), item("/p/b.jpg"), item("/p/c.jpg", "media:3" to "r2"), item("/p/c.jpg", "media:4" to "r2")),
        )
        assertEquals(emptyMap<String, String>(), second.armed)
        assertEquals(
            mapOf("/p/a.jpg" to IntentNote.ALREADY_QUEUED, "/p/b.jpg" to IntentNote.REF_CHANGED, "/p/c.jpg" to IntentNote.ALREADY_QUEUED),
            second.skipped,
        )
        assertEquals(EnqueueResult.Refused(emptyMap()), q.enqueueNasOnly(emptyList()))
        assertEquals(
            EnqueueResult.Refused(mapOf("nas:/p/d.jpg" to IntentNote.REF_CHANGED)),
            q.enqueueNasOnly(listOf(NasOnlyItem("/p/d.jpg", SHA, 3, "d.jpg", 1, emptySet(), NasPin(3, 20), SCOPE))),
        )
        assertEquals(0, kicks)
    }

    @Test
    fun `a delete approved for one NAS is never armed or queued after the NAS settings changed`() = runTest {
        db.files().upsert(listOf(row("media:2", "/p/b.jpg")))
        val q = queue()
        nasScope = "other-nas"
        val armed = q.arm("approval", SCOPE, listOf(item("/p/a.jpg", "media:1" to "r1")))
        assertEquals(emptyMap<String, String>(), armed.armed)
        assertEquals(mapOf("/p/a.jpg" to IntentNote.SCOPE_CHANGED), armed.skipped)
        assertEquals(
            EnqueueResult.Refused(mapOf("media:2" to IntentNote.SCOPE_CHANGED)),
            q.enqueueNasOnly(listOf(NasOnlyItem("/p/b.jpg", SHA, 3, "b.jpg", 1, setOf("media:2"), NasPin(3, 20), SCOPE))),
        )
        assertEquals(emptyList<PendingNasDelete>(), q.intents.first())
        assertEquals(0, kicks)
    }

    @Test
    fun `a damaged installation id is never replaced, and a new id is kept only after its folder is synced`() {
        val damaged = tmp.newFolder("damaged")
        val bad = File(damaged, "install-id")
        bad.writeText("0".repeat(36))
        assertThrows(IOException::class.java) { identity(damaged).installId }
        assertEquals("0".repeat(36), bad.readText())

        val fresh = tmp.newFolder("fresh")
        assertThrows(IOException::class.java) { InstallIdentity(fresh, syncDir = { throw IOException("sync") }).installId }
        assertFalse(File(fresh, "install-id").exists())
        synced.clear()
        val id = identity(fresh).installId
        assertEquals(listOf(fresh), synced)
        assertEquals(id, identity(fresh).installId)
        // A sync failure on read reports the error and keeps the id.
        assertThrows(IOException::class.java) { InstallIdentity(fresh, syncDir = { throw IOException("sync") }).installId }
        assertEquals(id, File(fresh, "install-id").readText())
    }

    /** A database that only notes the synchronous setup; [supported]: per-connection SQL is offered. */
    private fun sqlite(supported: Boolean, calls: MutableList<String>): SupportSQLiteDatabase =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { proxy, method, args ->
            when (method.name) {
                "isExecPerConnectionSQLSupported" -> supported
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args!![0]
                else -> {
                    if (method.name == "execSQL" || method.name == "execPerConnectionSQL") calls += "${method.name}:${args!![0]}"
                    null
                }
            }
        } as SupportSQLiteDatabase

    @Test
    fun `FULL is asked before every durable transaction without per-connection SQL, and once per opened database with it`() {
        val calls = ArrayList<String>()
        val old = sqlite(supported = false, calls)
        assertNull(setFullSynchronous(old, null))
        assertNull(setFullSynchronous(old, null))
        assertEquals(listOf("execSQL:$FULL_SYNCHRONOUS_SQL", "execSQL:$FULL_SYNCHRONOUS_SQL"), calls)

        calls.clear()
        val first = sqlite(supported = true, calls)
        val reopened = sqlite(supported = true, calls)
        val setOn = setFullSynchronous(first, null)
        assertSame(first, setFullSynchronous(first, setOn))
        assertSame(reopened, setFullSynchronous(reopened, first))
        assertEquals(listOf("execPerConnectionSQL:$FULL_SYNCHRONOUS_SQL", "execPerConnectionSQL:$FULL_SYNCHRONOUS_SQL"), calls)
    }

    /** Sets [mode] the way this API level can: on every connection when offered, else as a plain statement. */
    private fun force(on: BackupDatabase, mode: String) {
        val sqlite = on.openHelper.writableDatabase
        val sql = "PRAGMA synchronous = $mode"
        if (sqlite.isExecPerConnectionSQLSupported) sqlite.execPerConnectionSQL(sql, null) else sqlite.execSQL(sql)
    }

    @Test
    @Config(sdk = [30, 32, 33])
    fun `on API 30 to 33 NORMAL sends nothing and the real FULL setup lets the remove go`() = runTest {
        // androidx offers per-connection SQL from API 30 (SQLiteDatabase.execPerConnectionSQL), the app's minimum.
        assertTrue(db.openHelper.writableDatabase.isExecPerConnectionSQLSupported)
        val forced = queue(prepare = { force(it, "NORMAL") })
        val a = waiting(forced, "/p/a.jpg", "media:1")
        val owner = identity.owner("run")
        assertTrue(forced.claim(a, owner))
        assertTrue(forced.markSent(a, owner) is SendPermit.NotDurable)
        assertEquals(IntentState.CLAIMED, state(forced, a).state)
        assertFalse(state(forced, a).sent)

        val q = queue()
        assertEquals(SendPermit.Sent, q.markSent(a, owner))
        assertTrue(state(q, a).sent)
    }

    @Test
    fun `a late answer finds the phone items its request asked for until they are proven`() = runTest {
        val q = queue()
        q.arm("approval", SCOPE, listOf(item("/p/a.jpg", "media:1" to "r1", "media:2" to "r1"), item("/p/b.jpg", "media:3" to "r2")))
        assertEquals(listOf(uri("media:1"), uri("media:2")), q.armedUris("r1").sorted())
        assertTrue(q.armedUris("unknown").isEmpty())

        q.onTrashResult("r1", ok = true, states = mapOf(uri("media:1") to trashed, uri("media:2") to trashed))
        assertTrue(q.armedUris("r1").isEmpty())
        assertEquals(listOf(uri("media:3")), q.armedUris("r2"))
    }

    @Test
    fun `a restore pauses open requests, also a claimed one, and only a confirmed restore cancels them`() = runTest {
        val q = queue()
        val a = waiting(q, "/p/a.jpg", "media:1")
        val b = waiting(q, "/p/b.jpg", "media:2")
        val owner = identity.owner("run")
        assertTrue(q.claim(a, owner))

        assertEquals(mapOf(a to "/p/a.jpg", b to "/p/b.jpg"), q.pauseForRestore(listOf("/p/a.jpg", "/p/b.jpg")))
        // The worker lost its claim before SENT: it sends nothing.
        assertFalse(q.stillClaimed(a, owner))
        assertEquals(SendPermit.Lost, q.markSent(a, owner))
        assertEquals(IntentState.BLOCKED, state(q, a).state)
        assertEquals(IntentNote.RESTORE_QUEUED, state(q, a).note)
        assertTrue(q.runnable().isEmpty())
        assertFalse(q.claim(b, owner))
        assertFalse(q.recover())

        // A confirmed restore cancels; a failed one leaves the request paused for the user, never PHONE_RESTORED.
        assertEquals(listOf(a), q.onRestored("/p/a.jpg"))
        assertEquals(IntentState.CANCELLED, state(q, a).state)
        assertEquals(IntentNote.PHONE_RESTORED, state(q, a).note)
        assertEquals(IntentState.BLOCKED, state(q, b).state)
        assertEquals(IntentNote.RESTORE_QUEUED, state(q, b).note)

        // A restore that ended without the file lets the request wait for the NAS again.
        val before = kicks
        q.unpause(listOf(a, b))
        assertEquals(IntentState.CANCELLED, state(q, a).state)
        assertEquals(IntentState.WAITING, state(q, b).state)
        assertEquals(before + 1, kicks)
    }

    private companion object {
        const val SCOPE = "nas"
        val SHA = "a".repeat(64)
    }
}
