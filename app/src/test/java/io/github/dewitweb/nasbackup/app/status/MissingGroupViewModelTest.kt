// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.delete.DeleteOutcome
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.DeleteResult
import io.github.dewitweb.nasbackup.app.delete.NasCopyUnrecorded
import io.github.dewitweb.nasbackup.app.delete.NasPin
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.delete.SurvivorBlock
import io.github.dewitweb.nasbackup.app.delete.SurvivorDecision
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class MissingGroupViewModelTest {
    private val db = MutableStateFlow<Map<String, BackupFileEntity>>(emptyMap())
    private val executed = MutableSharedFlow<DeleteResult>(extraBufferCapacity = 8)
    private val hidden = MutableStateFlow<Set<String>>(emptySet())
    private val ended = MutableStateFlow<Boolean?>(null)
    private var preview = NasPreview(NasPin(1, 5))
    private var block: MissingBlock? = null
    private var backupBlock: MissingBlock? = null
    /** Checks that wait here, as a slow NAS check that also returns after the group closed. */
    private val slow = HashMap<String, CompletableDeferred<Unit>>()
    private var decision: (BackupFileEntity) -> SurvivorDecision = { SurvivorDecision.Confirm(DeletePlan(nasPath = it.remotePath, soleRef = it.key)) }
    private var restoredCopy = false
    private var seenFails = false
    private val calls = mutableListOf<String>()
    private val scheduled = mutableListOf<DeletePlan>()

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun row(key: String, status: BackupStatus = BackupStatus.PHONE_GONE) = BackupFileEntity(
        key = key, source = MediaStoreScanner.SOURCE, uri = "content://media/$key", name = "$key.jpg", relativePath = "DCIM/$key.jpg",
        size = 1, modifiedAt = 1, capturedAt = 1, status = status, sha256 = "sha-$key", remotePath = "/nas/$key.jpg",
    )

    private fun vm() = MissingGroupViewModel(
        rows = { keys -> db.map { rows -> keys.mapNotNull { rows[it] } } },
        check = { row ->
            calls += "check:${row.key}"
            slow[row.key]?.let { gate -> withContext(NonCancellable) { gate.await() } }
            block
        },
        restore = { calls += "restore:${it.key}"; MissingRestore(workId = UUID.randomUUID()) },
        backUpBlock = { backupBlock },
        backUpAgain = { calls += "backUp:${it.key}"; null },
        decideDelete = { calls += "decide:${it.key}"; decision(it) },
        scheduleDelete = { scheduled += it; true },
        executed = executed,
        hidden = hidden,
        restoreEnded = { _, _ -> ended },
        restoredCopy = { restoredCopy },
        previewNas = { calls += "preview:${it.key}"; preview },
        recordSeen = { keys -> if (seenFails) throw IOException("disk"); calls += "seen:$keys" },
    )

    private fun opened(kind: MissingPhotoGroupKind, vararg rows: BackupFileEntity): MissingGroupViewModel {
        db.value = rows.associateBy { it.key }
        return vm().also { it.open(kind, rows.toList()) }
    }

    @Test
    fun `opening, paging and closing change nothing, read only shown NAS copies and rows added later never join`() {
        val vm = opened(MissingPhotoGroupKind.PHONE_GONE, row("a"), row("b"))
        db.value = db.value + ("c" to row("c"))
        vm.select("b")

        val state = vm.state.value!!
        assertEquals(listOf("a", "b"), state.group.items.map { it.key })
        assertEquals(2, state.group.position)
        vm.close()
        assertNull(vm.state.value)
        assertEquals(listOf("preview:a", "preview:b"), calls)
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun `a failed fresh check starts nothing and tells why`() {
        val vm = opened(MissingPhotoGroupKind.PHONE_GONE, row("a"))
        block = MissingBlock.REAPPEARED

        vm.act("a", MissingAction.RESTORE)

        assertEquals(listOf("preview:a", "check:a"), calls)
        assertEquals("a" to MissingBlock.REAPPEARED, vm.state.value!!.block)
        assertTrue(vm.state.value!!.marks.isEmpty())
    }

    @Test
    fun `a restore resolves only when its own restore succeeded with the copy confirmed, otherwise it stays unconfirmed`() {
        val vm = opened(MissingPhotoGroupKind.PHONE_GONE, row("a"), row("b"))
        vm.act("b", MissingAction.RESTORE)
        assertEquals(listOf("preview:a", "check:b", "restore:b"), calls)
        assertEquals(MissingMark(MissingAction.RESTORE), vm.state.value!!.marks["b"])

        ended.value = false
        assertEquals(MissingMark(MissingAction.RESTORE, failed = true), vm.state.value!!.marks["b"])
        assertEquals(2, vm.state.value!!.group.total)

        // Succeeded, but the missing row is not resolved to the same NAS file: not confirmed.
        ended.value = true
        vm.act("b", MissingAction.RESTORE)
        assertEquals(MissingMark(MissingAction.RESTORE, failed = true), vm.state.value!!.marks["b"])

        // A restore that already ended before it was followed still counts.
        restoredCopy = true
        vm.act("b", MissingAction.RESTORE)

        val state = vm.state.value!!
        assertEquals(listOf("a"), state.group.items.map { it.key })
        assertTrue(state.marks.isEmpty())
    }

    @Test
    fun `regression - a backup that would not copy the file tells that reason, not the check's, and queues nothing`() {
        val vm = opened(MissingPhotoGroupKind.NAS_GONE, row("a", BackupStatus.NAS_GONE))
        block = MissingBlock.UNKNOWN
        backupBlock = MissingBlock.VIDEOS_OFF

        vm.act("a", MissingAction.BACK_UP)

        assertEquals("a" to MissingBlock.VIDEOS_OFF, vm.state.value!!.block)
        assertTrue(vm.state.value!!.marks.isEmpty())
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `regression - while the exclusions cannot be read the check's reason is told, and nothing is queued without one`() {
        val vm = opened(MissingPhotoGroupKind.NAS_GONE, row("a", BackupStatus.NAS_GONE))
        backupBlock = MissingBlock.FAILED
        block = MissingBlock.SURVIVOR_GONE
        vm.act("a", MissingAction.BACK_UP)
        assertEquals("a" to MissingBlock.SURVIVOR_GONE, vm.state.value!!.block)

        block = null
        vm.act("a", MissingAction.BACK_UP)
        assertEquals("a" to MissingBlock.FAILED, vm.state.value!!.block)
        assertTrue(vm.state.value!!.marks.isEmpty())
        assertEquals(listOf("check:a", "check:a"), calls)
    }

    @Test
    fun `a backup again resolves only on a confirmed NAS copy and a failure keeps the item`() {
        val vm = opened(MissingPhotoGroupKind.NAS_GONE, row("a", BackupStatus.NAS_GONE), row("b", BackupStatus.NAS_GONE))
        vm.act("a", MissingAction.BACK_UP)
        db.value = db.value + ("a" to row("a").copy(status = BackupStatus.PENDING, remotePath = null))
        assertEquals(2, vm.state.value!!.group.total)

        db.value = db.value + ("a" to row("a").copy(status = BackupStatus.FAILED, remotePath = null))
        assertEquals(MissingMark(MissingAction.BACK_UP, failed = true), vm.state.value!!.marks["a"])
        assertEquals(2, vm.state.value!!.group.total)

        db.value = db.value + ("a" to row("a").copy(status = BackupStatus.DONE))
        assertEquals(listOf("b"), vm.state.value!!.group.items.map { it.key })
        assertEquals("b", vm.state.value!!.group.current.key)
    }

    @Test
    fun `a delete asks first, checks again, and only a delete that ran resolves the item`() {
        val vm = opened(MissingPhotoGroupKind.PHONE_GONE, row("a"))
        vm.act("a", MissingAction.DELETE)
        val decided = DeletePlan(nasPath = "/nas/a.jpg", soleRef = "a")
        val plan = decided.copy(nasPin = NasPin(1, 5))
        assertEquals("a" to plan, vm.state.value!!.confirm)
        assertTrue(scheduled.isEmpty())

        vm.dismissConfirm()
        assertTrue(scheduled.isEmpty())
        vm.act("a", MissingAction.DELETE)
        decision = { SurvivorDecision.Blocked(SurvivorBlock.SHARED) }
        vm.confirmDelete()
        assertTrue(scheduled.isEmpty())
        assertEquals("a" to MissingBlock.SHARED, vm.state.value!!.block)

        decision = { SurvivorDecision.Confirm(decided) }
        vm.act("a", MissingAction.DELETE)
        vm.confirmDelete()
        assertEquals(listOf(plan), scheduled)
        executed.tryEmit(DeleteResult(plan, DeleteOutcome.Failed(phoneTrashed = false, cause = IllegalStateException())))
        assertEquals(MissingMark(MissingAction.DELETE, failed = true), vm.state.value!!.marks["a"])

        vm.act("a", MissingAction.DELETE)
        vm.confirmDelete()
        executed.tryEmit(DeleteResult(plan, DeleteOutcome.Failed(phoneTrashed = false, cause = NasCopyUnrecorded(IllegalStateException()))))
        assertEquals(MissingMark(MissingAction.DELETE, failed = true, unrecorded = true), vm.state.value!!.marks["a"])

        vm.act("a", MissingAction.DELETE)
        vm.confirmDelete()
        executed.tryEmit(DeleteResult(plan, DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true)))
        assertNull(vm.state.value)
    }

    @Test
    fun `a NAS copy that could not be read when shown is not offered for delete`() {
        preview = NasPreview(block = MissingBlock.UNKNOWN)
        val vm = opened(MissingPhotoGroupKind.PHONE_GONE, row("a"))

        vm.act("a", MissingAction.DELETE)

        assertNull(vm.state.value!!.confirm)
        assertEquals("a" to MissingBlock.UNKNOWN, vm.state.value!!.block)
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun `an undone phone delete can be acted on again`() {
        val gone = row("a", BackupStatus.NAS_GONE)
        decision = { SurvivorDecision.Confirm(DeletePlan(phone = listOf(PhoneTarget("a", it.uri)))) }
        val vm = opened(MissingPhotoGroupKind.NAS_GONE, gone)
        vm.act("a", MissingAction.DELETE)
        vm.confirmDelete()
        hidden.value = setOf("a")
        assertEquals(MissingMark(MissingAction.DELETE), vm.state.value!!.marks["a"])

        hidden.value = emptySet()

        assertTrue(vm.state.value!!.marks.isEmpty())
        assertEquals(1, vm.state.value!!.group.total)
    }

    @Test
    fun `regression - work of a closed group that still ends never acts or writes into the group opened next`() {
        val vm = opened(MissingPhotoGroupKind.PHONE_GONE, row("a"), row("b"))
        val oldAct = CompletableDeferred<Unit>().also { slow["a"] = it }
        vm.act("a", MissingAction.DELETE)
        vm.close()
        vm.open(MissingPhotoGroupKind.PHONE_GONE, listOf(row("a"), row("b")))
        val busy = CompletableDeferred<Unit>().also { slow["b"] = it }
        vm.select("b")
        vm.act("b", MissingAction.DELETE)

        oldAct.complete(Unit)
        assertEquals("b", vm.state.value!!.working)
        assertNull(vm.state.value!!.confirm)
        assertTrue("decide:a" !in calls)

        busy.complete(Unit)
        assertEquals("b", vm.state.value!!.confirm?.first)
        val oldConfirm = CompletableDeferred<Unit>().also { slow["b"] = it }
        vm.confirmDelete()
        vm.close()
        vm.open(MissingPhotoGroupKind.PHONE_GONE, listOf(row("a"), row("b")))
        slow["a"] = CompletableDeferred()
        vm.act("a", MissingAction.DELETE)

        oldConfirm.completeExceptionally(IOException("NAS gone"))
        val s = vm.state.value!!
        assertEquals("a", s.working)
        assertNull(s.block)
        assertTrue(s.marks.isEmpty())
        assertTrue(scheduled.isEmpty())
    }

    private fun excludedGroup() =
        opened(MissingPhotoGroupKind.EXCLUDED_NAS_GONE, *listOf("a", "b", "c").map { row(it, BackupStatus.NAS_GONE) }.toTypedArray())

    @Test
    fun `excluded files can only be acknowledged, one or all, without a check of the copies`() {
        val vm = excludedGroup()
        MissingAction.entries.forEach { vm.act("a", it) }
        assertTrue(calls.isEmpty())

        vm.acknowledge(setOf("a"))
        assertEquals(listOf("b", "c"), vm.state.value!!.group.items.map { it.key })
        assertNull(vm.state.value!!.working)

        vm.acknowledge(setOf("b", "c"))
        assertNull(vm.state.value)
        assertEquals(listOf("seen:[a]", "seen:[b, c]"), calls)
    }

    @Test
    fun `an acknowledgement that is not saved keeps the item and says so, and other groups have none`() {
        val vm = excludedGroup()
        seenFails = true
        vm.acknowledge(setOf("a"))
        assertEquals(3, vm.state.value!!.group.total)
        assertEquals("a" to MissingBlock.FAILED, vm.state.value!!.block)

        seenFails = false
        val normal = opened(MissingPhotoGroupKind.NAS_GONE, row("a", BackupStatus.NAS_GONE))
        normal.acknowledge(setOf("a"))
        assertEquals(1, normal.state.value!!.group.total)
        assertTrue(calls.isEmpty())
    }
}
