// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.update.UpdatePendingException

@OptIn(ExperimentalCoroutinesApi::class)
class DeletionControllerTest {
    private val ran = mutableListOf<DeletePlan>()
    private var outcome: DeleteOutcome = DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false)
    private val plan = DeletePlan(phone = listOf(PhoneTarget("media:1", "content://media/1")), nasPath = "/photo/a.jpg")

    private fun TestScope.controller() = DeletionController(backgroundScope, { ran += it; outcome }, undoMillis = 5_000)

    @Test
    fun `hides the items at once and runs the deletion after the undo window`() = runTest {
        val controller = controller()
        controller.schedule(plan)
        assertEquals(setOf("media:1", "/photo/a.jpg"), controller.hidden.value)

        advanceTimeBy(4_999)
        assertTrue(ran.isEmpty())
        advanceTimeBy(2)
        assertEquals(listOf(plan), ran)
        assertEquals(emptySet<String>(), controller.hidden.value)
    }

    @Test
    fun `undo shows the items again and nothing is deleted`() = runTest {
        val controller = controller()
        val ticket = controller.schedule(plan)
        advanceTimeBy(3_000)
        assertTrue(controller.undo(ticket))
        assertEquals(emptySet<String>(), controller.hidden.value)
        advanceTimeBy(10_000)
        assertTrue(ran.isEmpty())
    }

    @Test
    fun `undo after the deletion ran has no effect`() = runTest {
        val controller = controller()
        val ticket = controller.schedule(plan)
        advanceTimeBy(5_001)
        assertFalse(controller.undo(ticket))
        assertEquals(listOf(plan), ran)
    }

    @Test
    fun `undoing one deletion keeps the others hidden`() = runTest {
        val controller = controller()
        val other = DeletePlan(nasPath = "/photo/b.jpg")
        val first = controller.schedule(plan)
        controller.schedule(other)
        controller.undo(first)
        assertEquals(setOf("/photo/b.jpg"), controller.hidden.value)
        advanceTimeBy(5_001)
        assertEquals(listOf(other), ran)
    }

    @Test
    fun `announces each deletion and reports failures and executed results`() = runTest {
        val controller = controller()
        val notices = mutableListOf<DeletionNotice>()
        val executed = mutableListOf<DeleteResult>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.notices.toList(notices) }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.executed.toList(executed) }

        val ticket = controller.schedule(plan)
        outcome = DeleteOutcome.Failed(phoneTrashed = true)
        advanceTimeBy(5_001)
        runCurrent()

        assertEquals(listOf(DeletionNotice.Scheduled(ticket, plan), DeletionNotice.Finished(DeleteResult(plan, outcome))), notices)
        assertEquals(listOf(DeleteResult(plan, outcome)), executed)
        assertEquals(emptySet<String>(), controller.hidden.value)
    }

    @Test
    fun `a crash while deleting is reported as a failure and shows the item again`() = runTest {
        val controller = DeletionController(backgroundScope, { error("boom") }, undoMillis = 5_000)
        val executed = mutableListOf<DeleteResult>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.executed.toList(executed) }
        controller.schedule(plan)
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue(executed.single().outcome is DeleteOutcome.Failed)
        assertEquals(emptySet<String>(), controller.hidden.value)
    }

    @Test
    fun `a failed deletion reports its cause`() = runTest {
        val cause = IllegalArgumentException("All requested items must be Media items")
        val reported = mutableListOf<Throwable?>()
        val controller = DeletionController(backgroundScope, { throw cause }, undoMillis = 5_000, onFailed = { reported += it })
        controller.schedule(plan)
        advanceTimeBy(5_001)
        assertEquals(listOf<Throwable?>(cause), reported)
    }

    @Test
    fun `a deletion refused during an app update says so and that nothing changed`() {
        val refused = DeleteResult(plan, DeleteOutcome.Failed(phoneTrashed = false, cause = UpdatePendingException()))
        assertEquals(R.string.update_pending_blocked, finishedMessage(refused))
        assertEquals(R.string.delete_failed_nas, finishedMessage(DeleteResult(plan, DeleteOutcome.Failed(phoneTrashed = false))))
    }

    @Test
    fun `a grouped delete hides all its items with one notice and one undo cancels all of them`() = runTest {
        val other = DeletePlan(phone = listOf(PhoneTarget("media:2", "content://media/2")))
        val batch = BatchPlan(listOf(plan, other))
        var runs = 0
        val controller = DeletionController(backgroundScope, { ran += it; outcome }, undoMillis = 5_000, executeBatch = {
            runs++
            BatchReport(emptyList(), emptyList())
        })
        val notices = mutableListOf<BatchNotice>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.batchNotices.toList(notices) }

        val ticket = controller.scheduleBatch(batch)!!
        assertEquals(setOf("media:1", "/photo/a.jpg", "media:2"), controller.hidden.value)
        assertEquals(listOf<BatchNotice>(BatchNotice.Scheduled(ticket, batch)), notices)
        advanceTimeBy(4_000)
        assertTrue(controller.undo(ticket))
        assertEquals(emptySet<String>(), controller.hidden.value)
        advanceTimeBy(10_000)
        assertEquals(0, runs)
        assertTrue(ran.isEmpty())

        controller.scheduleBatch(batch)
        advanceTimeBy(5_001)
        assertEquals(1, runs)
        assertEquals(emptySet<String>(), controller.hidden.value)
    }

    @Test
    fun `a grouped delete holds back updates only during its undo time, not while it runs or Android asks`() = runTest {
        val asking = CompletableDeferred<BatchReport>()
        val controller = DeletionController(backgroundScope, { ran += it; outcome }, undoMillis = 5_000, executeBatch = {
            asking.await()
        })
        assertFalse(controller.reserved)
        controller.scheduleBatch(BatchPlan(listOf(plan)))
        assertTrue(controller.reserved)
        advanceTimeBy(5_001)
        assertFalse(controller.reserved)
        assertEquals(setOf("media:1", "/photo/a.jpg"), controller.hidden.value)
        asking.complete(BatchReport(emptyList(), emptyList()))
        runCurrent()
        assertEquals(emptySet<String>(), controller.hidden.value)
    }

    @Test
    fun `a single delete holds back updates until it finished`() = runTest {
        val running = CompletableDeferred<DeleteOutcome>()
        val controller = DeletionController(backgroundScope, { running.await() }, undoMillis = 5_000)
        controller.schedule(plan)
        advanceTimeBy(5_001)
        assertTrue(controller.reserved)
        running.complete(outcome)
        runCurrent()
        assertFalse(controller.reserved)
    }

    @Test
    fun `a second grouped delete is refused while one runs and a stale undo does not touch it`() = runTest {
        val other = BatchPlan(listOf(DeletePlan(phone = listOf(PhoneTarget("media:2", "content://media/2")))))
        val gate = CompletableDeferred<BatchReport>()
        val controller = DeletionController(backgroundScope, { ran += it; outcome }, undoMillis = 5_000, executeBatch = {
            gate.await()
        })
        val first = controller.scheduleBatch(BatchPlan(listOf(plan)))!!
        assertNull(controller.scheduleBatch(other))
        advanceTimeBy(5_001)
        assertNull(controller.scheduleBatch(other))
        gate.complete(BatchReport(emptyList(), emptyList()))
        runCurrent()

        val second = controller.scheduleBatch(other)!!
        assertFalse(controller.undo(first))
        assertEquals(setOf("media:2"), controller.hidden.value)
        assertTrue(controller.undo(second))
        assertEquals(emptySet<String>(), controller.hidden.value)
    }

    @Test
    fun `a grouped delete that fails or is cancelled shows its items again`() = runTest {
        val notices = mutableListOf<BatchNotice>()
        val failing = DeletionController(backgroundScope, { ran += it; outcome }, undoMillis = 5_000, executeBatch = {
            throw IllegalStateException("broken")
        })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { failing.batchNotices.toList(notices) }
        failing.scheduleBatch(BatchPlan(listOf(plan)))
        advanceTimeBy(5_001)
        assertEquals(emptySet<String>(), failing.hidden.value)
        val report = (notices.last() as BatchNotice.Finished).report
        assertEquals(PhoneFate.UNCONFIRMED, report.phone.single().fate)

        val scope = TestScope(testScheduler)
        val cancelled = DeletionController(scope, { ran += it; outcome }, undoMillis = 5_000, executeBatch = {
            awaitCancellation()
        })
        cancelled.scheduleBatch(BatchPlan(listOf(plan)))
        advanceTimeBy(5_001)
        assertEquals(setOf("media:1", "/photo/a.jpg"), cancelled.hidden.value)
        scope.cancel()
        runCurrent()
        assertEquals(emptySet<String>(), cancelled.hidden.value)
    }
}
