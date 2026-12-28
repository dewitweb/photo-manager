// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.delete.CancelResult
import io.github.dewitweb.nasbackup.app.delete.EnqueueResult
import io.github.dewitweb.nasbackup.app.delete.NasOnlyItem
import io.github.dewitweb.nasbackup.app.delete.NasPin
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class DifferencesViewModelTest {
    private val pin = NasPin(10, 20)
    private val snapshots = MutableStateFlow<DiffSnapshot?>(null)
    private val enqueued = mutableListOf<List<NasOnlyItem>>()
    private val cancels = mutableListOf<String>()
    private val phoneDeletes = mutableListOf<String>()
    private val watchers = mutableListOf<Job>()
    private var cancelResult: CancelResult = CancelResult.Cancelled
    private var enqueueResult: (NasOnlyItem) -> EnqueueResult = { EnqueueResult.Queued(listOf("r")) }
    private var restoreGate: CompletableDeferred<Unit>? = null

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

    private fun vm() = DifferencesViewModel(
        snapshots = snapshots,
        refreshes = MutableStateFlow(DiffRefresh()),
        startRefresh = {},
        intents = MutableStateFlow(emptyList()),
        waits = MutableStateFlow(null),
        enqueueNas = { items ->
            enqueued += items
            enqueueResult(items.single())
        },
        cancelIntent = { id ->
            cancels += id
            cancelResult
        },
        closeReview = { _, _ -> true },
        confirmArm = { true },
        check = { null },
        restore = {
            restoreGate?.await()
            MissingRestore(workId = UUID.randomUUID())
        },
        backUpAgain = { null },
        previewNas = { NasPreview(pin) },
        deletePhone = { r -> phoneDeletes += r.key },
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

        assertEquals(listOf(listOf(expected)), enqueued)
        assertEquals(DiffMark(DiffAction.QUEUE_NAS_DELETE), vm.group.value!!.marks["a"])
        assertNull(vm.group.value!!.confirm)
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
}
