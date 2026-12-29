// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.IntentOrigin
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.gallery.PhonePresence
import io.github.dewitweb.nasbackup.app.indexing.IndexedPhoneCheck
import io.github.dewitweb.nasbackup.app.delete.CancelResult
import io.github.dewitweb.nasbackup.app.delete.CloseResult
import io.github.dewitweb.nasbackup.app.delete.EnqueueResult
import io.github.dewitweb.nasbackup.app.delete.NasOnlyItem
import io.github.dewitweb.nasbackup.app.delete.NasPin
import io.github.dewitweb.nasbackup.app.delete.PendingNasDelete
import io.github.dewitweb.nasbackup.app.gallery.NasImage
import io.github.dewitweb.nasbackup.app.gallery.viewerRequest
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class DifferencesViewModelTest {
    private val pin = NasPin(10, 20)
    private val snapshots = MutableStateFlow<DiffSnapshot?>(null)
    private val intents = MutableStateFlow<List<PendingNasDelete>>(emptyList())
    private val enqueued = mutableListOf<List<NasOnlyItem>>()
    private val cancels = mutableListOf<String>()
    private val phoneDeletes = mutableListOf<String>()
    private val previews = mutableListOf<Pair<String?, String>>()
    private val restored = mutableListOf<String>()
    private val backups = mutableListOf<String>()
    private var allowed = true
    private val watchers = mutableListOf<Job>()
    private var cancelResult: CancelResult = CancelResult.Cancelled
    private var closeResult = CloseResult.CLOSED
    private var enqueueResult: (NasOnlyItem) -> EnqueueResult = { EnqueueResult.Queued(listOf("r")) }
    private var restoreGate: CompletableDeferred<Unit>? = null
    private var checkGate: CompletableDeferred<Unit>? = null
    private var indexedResult = IndexedPhoneCheck(PhonePresence.UNKNOWN)
    private val phoneChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() {
        watchers.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    private fun row(key: String) = BackupFileEntity(
        key = key, source = MediaStoreScanner.SOURCE, uri = "content://media/$key", name = "$key.jpg", relativePath = "DCIM/$key.jpg",
        size = 1, modifiedAt = 1, capturedAt = 5, status = BackupStatus.PHONE_GONE, remotePath = "/nas/$key.jpg", sha256 = "h-$key",
    )

    private fun entry(id: String, side: DiffSide, row: BackupFileEntity? = row(id), intentId: String? = null) = DiffEntry(
        id = id, side = side, reason = DiffReason.PHONE_MISSING, row = row, nasPath = "/nas/$id.jpg", deletedInApp = false, intentId = intentId,
    )

    private fun snapshot(vararg entries: DiffEntry, scope: String? = "nas-1") =
        DiffSnapshot(checkedAt = 1, scannedAt = 1, entries = entries.toList(), scope = scope)

    private fun vm(
        guardedEnqueue: (suspend (DifferenceProof, List<NasOnlyItem>) -> EnqueueResult?)? = null,
        guardedRestore: (suspend (DifferenceProof) -> MissingRestore)? = null,
        guardedBackup: (suspend (DifferenceProof) -> MissingBlock?)? = null,
    ) = DifferencesViewModel(
        snapshots = snapshots,
        refreshes = MutableStateFlow(DiffRefresh()),
        startRefresh = {},
        intents = intents,
        waits = MutableStateFlow(null),
        enqueueNas = { items ->
            enqueued += items
            enqueueResult(items.single())
        },
        cancelIntent = { id ->
            cancels += id
            cancelResult
        },
        closeReview = { _, _ -> closeResult },
        confirmArm = { true },
        authoritative = { _, _, _, _, _ -> allowed },
        check = { checkGate?.await(); null },
        restore = {
            restoreGate?.await()
            restored += it.key
            MissingRestore(workId = UUID.randomUUID())
        },
        backUpAgain = { backups += it.key; null },
        previewNas = { scope, row -> previews += scope to row.key; NasPreview(pin) },
        deletePhone = { r -> phoneDeletes += r.key },
        guardedEnqueue = guardedEnqueue ?: { _, items -> enqueued += items; enqueueResult(items.single()) },
        guardedRestore = guardedRestore ?: { proof ->
            restoreGate?.await()
            restored += proof.row.key
            MissingRestore(workId = UUID.randomUUID())
        },
        guardedBackup = guardedBackup ?: { proof -> backups += proof.row.key; null },
        checkIndexed = { indexedResult },
        phoneChanges = phoneChanges,
    ).also { vm -> watchers += CoroutineScope(Dispatchers.Main).launch { vm.watch() } }

    @Test
    fun `an opened side is a fixed snapshot of rows only`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY), entry("b", DiffSide.NAS_ONLY, row = null), entry("c", DiffSide.BOTH))
        val vm = vm()

        vm.open(DiffSide.NAS_ONLY)
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY), entry("d", DiffSide.NAS_ONLY))

        assertEquals(listOf("a"), vm.group.value!!.group.items.map { it.id })
    }

    @Test
    fun `a NAS delete is queued only after its confirmation, as shown and for the snapshot's NAS, once`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY))
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)

        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        assertTrue(enqueued.isEmpty())
        val expected = NasOnlyItem("/nas/a.jpg", "h-a", 1, "a.jpg", 5, setOf("a"), pin, "nas-1")
        assertEquals(QueueConfirm("a", expected), vm.group.value!!.confirm)

        vm.confirmQueue()
        vm.confirmQueue()
        vm.act("a", DiffAction.QUEUE_NAS_DELETE)

        assertEquals(listOf(listOf(expected.copy(originalApproved = true))), enqueued)
        assertEquals(DiffMark(DiffAction.QUEUE_NAS_DELETE), vm.group.value!!.marks["a"])
        assertNull(vm.group.value!!.confirm)
    }

    @Test
    fun `indexed phone checks remain view only and do not duplicate the matching phone row`() {
        val tracked = row("a").copy(status = BackupStatus.DONE)
        val physical = entry("physical", DiffSide.UNKNOWN, row = null).copy(nasPath = "/nas/physical.jpg")
        snapshots.value = snapshot(entry("a", DiffSide.UNKNOWN, row = tracked), physical)
        indexedResult = IndexedPhoneCheck(PhonePresence.PRESENT, listOf(ScannedFile(
            tracked.key, tracked.source, tracked.uri, tracked.name, tracked.relativePath,
            tracked.size, tracked.modifiedAt, tracked.capturedAt,
        )))
        val vm = vm()
        vm.checkIndexed("/nas/physical.jpg")
        val result = vm.state.value.snapshot!!
        assertEquals(1, result.entries.size)
        assertEquals(DiffSide.BOTH, result.entries.single().side)
        assertTrue(result.entries.single().viewOnly)
        vm.open(DiffSide.BOTH)
        assertNull(vm.group.value)

        snapshots.value = snapshots.value!!.copy(inventoryScope = "changed")
        assertEquals(2, vm.state.value.snapshot!!.entries.size)
        assertEquals(DiffSide.UNKNOWN, vm.state.value.snapshot!!.entries.last().side)
    }

    @Test
    fun `only a complete phone absence check classifies an indexed file as NAS only`() {
        snapshots.value = snapshot(entry("physical", DiffSide.UNKNOWN, row = null))
        val vm = vm()
        vm.checkIndexed("/nas/physical.jpg")
        assertEquals(DiffSide.UNKNOWN, vm.state.value.snapshot!!.entries.single().side)
        indexedResult = IndexedPhoneCheck(PhonePresence.ABSENT)
        vm.checkIndexed("/nas/physical.jpg")
        assertEquals(DiffSide.NAS_ONLY, vm.state.value.snapshot!!.entries.single().side)
        vm.open(DiffSide.NAS_ONLY)
        assertNull(vm.group.value)
        assertTrue(phoneChanges.tryEmit(Unit))
        assertEquals(DiffSide.UNKNOWN, vm.state.value.snapshot!!.entries.single().side)
    }

    @Test
    fun `moving to another item drops the confirmation and queues nothing`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY), entry("b", DiffSide.NAS_ONLY))
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)

        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        vm.select("b")
        vm.confirmQueue()

        assertTrue(enqueued.isEmpty())
        assertNull(vm.group.value!!.confirm)
    }

    @Test
    fun `a refused request tells why and changes nothing`() {
        enqueueResult = { item -> EnqueueResult.Refused(item.keys.associateWith { IntentNote.SHARED }) }
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY))
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)

        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        vm.confirmQueue()

        assertEquals(DiffMark(DiffAction.QUEUE_NAS_DELETE, failed = true, note = IntentNote.SHARED), vm.group.value!!.marks["a"])
    }

    @Test
    fun `without the NAS of the snapshot nothing can be queued`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY), scope = null)
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)
        val state = vm.group.value!!

        assertFalse(state.enabled(state.group.current, DiffAction.QUEUE_NAS_DELETE))
        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        assertNull(vm.group.value!!.confirm)
    }

    @Test
    fun `unknown files only offer keep, both only the usual phone delete, and a queued file is not queued again`() {
        snapshots.value = snapshot(entry("u", DiffSide.UNKNOWN), entry("b", DiffSide.BOTH), entry("q", DiffSide.NAS_ONLY, intentId = "r0"))
        intents.value = listOf(PendingNasDelete("r0", listOf("q"), "/nas/q.jpg", "q.jpg", 5, IntentOrigin.NAS_ONLY,
            IntentState.WAITING, null, null, false, 1, 1))
        val vm = vm()

        vm.open(DiffSide.UNKNOWN)
        val unknown = vm.group.value!!
        assertEquals(listOf(DiffAction.KEEP), unknown.actions(unknown.group.current))
        vm.act("u", DiffAction.QUEUE_NAS_DELETE)
        vm.act("u", DiffAction.DELETE_PHONE)
        assertNull(vm.group.value!!.confirm)

        vm.open(DiffSide.BOTH)
        val both = vm.group.value!!
        assertEquals(listOf(DiffAction.KEEP, DiffAction.DELETE_PHONE), both.actions(both.group.current))
        vm.act("b", DiffAction.DELETE_PHONE)
        vm.act("b", DiffAction.DELETE_PHONE)
        assertEquals(listOf("b"), phoneDeletes)

        vm.open(DiffSide.NAS_ONLY)
        val queued = vm.group.value!!
        assertEquals(listOf(DiffAction.KEEP, DiffAction.RESTORE), queued.actions(queued.group.current))
        assertTrue(enqueued.isEmpty())
    }

    @Test
    fun `files not backed up only offer keep and show only the phone file`() {
        val pending = row("n").copy(status = BackupStatus.PENDING, remotePath = null, sha256 = null)
        // A NAS path cannot occur here; even then nothing more is offered.
        val odd = row("o").copy(status = BackupStatus.PENDING)
        snapshots.value = snapshot(
            entry("n", DiffSide.NOT_BACKED_UP, row = pending).copy(nasPath = null, reason = null), entry("o", DiffSide.NOT_BACKED_UP, row = odd),
        )
        val vm = vm()
        listOf("n", "o").forEach { id ->
            vm.open(DiffSide.NOT_BACKED_UP, id)
            val state = vm.group.value!!
            val item = state.group.current
            assertEquals(id, item.id)
            assertFalse(state.currentProof(item))
            assertEquals(listOf(DiffAction.KEEP), state.actions(item))
            assertFalse(state.canSwitch(item))
            assertEquals(ViewSource.PHONE, state.source(item))
            vm.showSource(id, ViewSource.NAS)
            assertEquals(ViewSource.PHONE, vm.group.value!!.source(item))
            (DiffAction.entries - DiffAction.KEEP).forEach { vm.act(id, it) }
            assertNull(vm.group.value!!.confirm)
            vm.act(id, DiffAction.KEEP)
            assertEquals(DiffMark(DiffAction.KEEP), vm.group.value!!.marks[id])
        }
        assertTrue(previews.isEmpty() && phoneDeletes.isEmpty() && backups.isEmpty() && restored.isEmpty() && enqueued.isEmpty())
    }

    @Test
    fun `saved group stays view only even after refresh and live queue badges change`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY)).copy(cached = true)
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)
        val saved = vm.group.value!!
        assertEquals(listOf(DiffAction.KEEP), saved.actions(saved.group.current))
        assertEquals(listOf("nas-1" to "a"), previews)
        assertEquals(pin, saved.previews["a"]?.pin)
        assertTrue(saved.group.viewerRequest(setOf("a"), mapOf("a" to pin)).items.single().image is NasImage)
        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        vm.act("a", DiffAction.RESTORE)
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY))
        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        assertTrue(enqueued.isEmpty())
        assertTrue(vm.group.value!!.cached)
        assertNull(vm.group.value!!.confirm)
        vm.open(DiffSide.NAS_ONLY)
        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        assertEquals("a", vm.group.value!!.confirm?.id)
    }

    @Test
    fun `live group rejects actions and confirmation after current proof is lost`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY))
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)
        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        assertNotNull(vm.group.value!!.confirm)
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY)).copy(cached = true)
        vm.confirmQueue()
        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        assertTrue(enqueued.isEmpty())
        assertEquals(listOf(DiffAction.KEEP), vm.group.value!!.actions(vm.group.value!!.group.current))

        snapshots.value = snapshot(entry("a", DiffSide.UNKNOWN))
        vm.act("a", DiffAction.DELETE_PHONE)
        assertTrue(phoneDeletes.isEmpty())
    }

    @Test
    fun `authoritative proof loss rejects actions even while the collector still shows the old live snapshot`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY))
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)
        allowed = false
        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        assertNull(vm.group.value!!.confirm)
        assertEquals(MissingBlock.CHANGED, vm.group.value!!.block?.second)
        vm.act("a", DiffAction.RESTORE)
        assertTrue(restored.isEmpty())
        assertTrue(enqueued.isEmpty())

        snapshots.value = snapshot(entry("b", DiffSide.PHONE_ONLY))
        vm.open(DiffSide.PHONE_ONLY)
        vm.act("b", DiffAction.BACK_UP)
        vm.act("b", DiffAction.DELETE_PHONE)
        assertTrue(backups.isEmpty())
        assertTrue(phoneDeletes.isEmpty())
    }

    @Test
    fun `confirmation rechecks authoritative proof before enqueue`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY))
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)
        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        assertNotNull(vm.group.value!!.confirm)
        allowed = false
        vm.confirmQueue()
        assertTrue(enqueued.isEmpty())
        assertEquals(MissingBlock.CHANGED, vm.group.value!!.block?.second)
    }

    @Test
    fun `final handoffs reject proof loss after the earlier authorization`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY))
        val vm = vm(
            guardedEnqueue = { _, _ -> null },
            guardedRestore = { MissingRestore(block = MissingBlock.CHANGED) },
            guardedBackup = { MissingBlock.CHANGED },
        )
        vm.open(DiffSide.NAS_ONLY)
        vm.act("a", DiffAction.QUEUE_NAS_DELETE)
        assertNotNull(vm.group.value!!.confirm)
        vm.confirmQueue()
        assertEquals(MissingBlock.CHANGED, vm.group.value!!.block?.second)
        assertTrue(enqueued.isEmpty())
        vm.act("a", DiffAction.RESTORE)
        assertTrue(restored.isEmpty())

        snapshots.value = snapshot(entry("b", DiffSide.PHONE_ONLY))
        vm.open(DiffSide.PHONE_ONLY)
        vm.act("b", DiffAction.BACK_UP)
        assertEquals(MissingBlock.CHANGED, vm.group.value!!.block?.second)
        assertTrue(backups.isEmpty())
    }

    @Test
    fun `restore rechecks proof after its fresh check suspends`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY))
        val gate = CompletableDeferred<Unit>().also { checkGate = it }
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)
        vm.act("a", DiffAction.RESTORE)
        allowed = false
        gate.complete(Unit)
        assertTrue(restored.isEmpty())
        assertEquals(MissingBlock.CHANGED, vm.group.value!!.block?.second)
    }

    @Test
    fun `saved preview is removed when its NAS or row changes`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY)).copy(cached = true)
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)
        assertEquals(pin, vm.group.value!!.previews["a"]?.pin)
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY), scope = "other").copy(cached = true)
        assertTrue(vm.group.value!!.previews.isEmpty())
        assertEquals(listOf("nas-1" to "a"), previews)
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY, row = row("a").copy(uri = "content://changed"))).copy(cached = true)
        assertTrue(vm.group.value!!.previews.isEmpty())
        assertEquals(listOf("nas-1" to "a"), previews)
    }

    @Test
    fun `open group follows the current queue instead of its original badge`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY))
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)
        intents.value = listOf(PendingNasDelete("i", listOf("a"), "/nas/a.jpg", "a.jpg", 5, IntentOrigin.NAS_ONLY,
            IntentState.WAITING, null, null, false, 1, 1))
        assertFalse(DiffAction.QUEUE_NAS_DELETE in vm.group.value!!.actions(vm.group.value!!.group.current))
        intents.value = emptyList()
        assertTrue(DiffAction.QUEUE_NAS_DELETE in vm.group.value!!.actions(vm.group.value!!.group.current))
    }

    @Test
    fun `regression - work of a closed group never writes into the group opened next`() {
        snapshots.value = snapshot(entry("a", DiffSide.NAS_ONLY))
        val gate = CompletableDeferred<Unit>().also { restoreGate = it }
        val vm = vm()
        vm.open(DiffSide.NAS_ONLY)
        vm.act("a", DiffAction.RESTORE)

        vm.close()
        vm.open(DiffSide.NAS_ONLY)
        gate.complete(Unit)

        assertTrue(vm.group.value!!.marks.isEmpty())
        assertNull(vm.group.value!!.working)
    }

    @Test
    fun `a cancel that comes too late is told and not repeated`() {
        cancelResult = CancelResult.TooLate
        val vm = vm()

        vm.cancel("r1")

        assertEquals(listOf("r1"), cancels)
        assertEquals(QueueNote.TOO_LATE, vm.state.value.note)
    }

    @Test
    fun `a close that comes too early is told, and a close that worked clears the note`() {
        val vm = vm()
        closeResult = CloseResult.TOO_EARLY
        vm.acknowledge("r1")
        assertEquals(QueueNote.TOO_EARLY, vm.state.value.note)
        closeResult = CloseResult.CLOSED
        vm.acknowledge("r1")
        assertNull(vm.state.value.note)
        closeResult = CloseResult.NOT_CLOSED
        vm.acknowledge("r1")
        assertEquals(QueueNote.FAILED, vm.state.value.note)
    }
}
