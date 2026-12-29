// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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

    private fun TestScope.controller() = DeletionController(backgroundScope, { ran += it; outcome }, visible = visible, phoneState = { emptyMap() }, undoMillis = 5_000)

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
        val controller = DeletionController(backgroundScope, { error("boom") }, visible = visible, phoneState = { emptyMap() }, undoMillis = 5_000)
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
        val controller = DeletionController(backgroundScope, { throw cause }, visible = visible, phoneState = { emptyMap() }, undoMillis = 5_000, onFailed = { reported += it })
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
        val controller = DeletionController(backgroundScope, { ran += it; outcome }, visible = visible, phoneState = { emptyMap() }, undoMillis = 5_000, executeBatch = {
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
        val controller = DeletionController(backgroundScope, { ran += it; outcome }, visible = visible, phoneState = { emptyMap() }, undoMillis = 5_000, executeBatch = {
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
        val controller = DeletionController(backgroundScope, { running.await() }, visible = visible, phoneState = { emptyMap() }, undoMillis = 5_000)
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
        val controller = DeletionController(backgroundScope, { ran += it; outcome }, visible = visible, phoneState = { emptyMap() }, undoMillis = 5_000, executeBatch = {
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
        val failing = DeletionController(backgroundScope, { ran += it; outcome }, visible = visible, phoneState = { emptyMap() }, undoMillis = 5_000, executeBatch = {
            throw IllegalStateException("broken")
        })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { failing.batchNotices.toList(notices) }
        failing.scheduleBatch(BatchPlan(listOf(plan)))
        advanceTimeBy(5_001)
        assertEquals(emptySet<String>(), failing.hidden.value)
        val report = (notices.last() as BatchNotice.Finished).report
        assertEquals(PhoneFate.UNCONFIRMED, report.phone.single().fate)

        val scope = TestScope(testScheduler)
        val cancelled = DeletionController(scope, { ran += it; outcome }, visible = visible, phoneState = { emptyMap() }, undoMillis = 5_000, executeBatch = {
            awaitCancellation()
        })
        cancelled.scheduleBatch(BatchPlan(listOf(plan)))
        advanceTimeBy(5_001)
        assertEquals(setOf("media:1", "/photo/a.jpg"), cancelled.hidden.value)
        scope.cancel()
        runCurrent()
        assertEquals(emptySet<String>(), cancelled.hidden.value)
    }

    private val visible = MutableStateFlow(true)
    private val same = PhoneItemState(trashed = false, size = 10, modifiedAt = 1_000)
    private val onPhone = mutableMapOf("content://media/1" to same, "content://media/2" to same)
    private val batchRan = mutableListOf<BatchPlan>()
    private val phoneOnly = DeletePlan(phone = listOf(PhoneTarget("media:2", "content://media/2")))
    private val batch = BatchPlan(listOf(plan, phoneOnly))

    private fun TestScope.waiting(phoneState: suspend (List<String>) -> Map<String, PhoneItemState> = { uris -> onPhone.filterKeys { it in uris } }) =
        DeletionController(
            backgroundScope,
            { ran += it; outcome },
            undoMillis = 5_000,
            executeBatch = { batchRan += it; BatchReport(emptyList(), emptyList()) },
            visible = visible,
            phoneState = phoneState,
        )

    private fun TestScope.singleNotices(controller: DeletionController) = mutableListOf<DeletionNotice>().also { seen ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.notices.toList(seen) }
    }

    private fun TestScope.groupNotices(controller: DeletionController) = mutableListOf<BatchNotice>().also { seen ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.batchNotices.toList(seen) }
    }

    private fun assertNothingLeft(controller: DeletionController) {
        assertEquals(emptySet<String>(), controller.hidden.value)
        assertFalse(controller.reserved)
    }

    @Test
    fun `regression - a phone delete whose undo time ends while the app is not visible runs once after the return`() = runTest {
        val controller = waiting()
        val notices = singleNotices(controller)
        val ticket = controller.schedule(plan)
        advanceTimeBy(2_000)
        visible.value = false
        advanceTimeBy(600_000)
        assertTrue(ran.isEmpty())
        assertEquals(plan.ids, controller.hidden.value)
        assertTrue(controller.reserved)

        visible.value = true
        advanceTimeBy(4_999)
        assertEquals(listOf(DeletionNotice.Scheduled(ticket, plan), DeletionNotice.Scheduled(ticket, plan)), notices)
        assertTrue(ran.isEmpty())
        advanceTimeBy(600_000)
        assertEquals(listOf(plan), ran)
        assertFalse(controller.undo(ticket))
        assertNothingLeft(controller)
    }

    @Test
    fun `regression - a grouped delete whose undo time ends while the app is not visible runs once after the return`() = runTest {
        val controller = waiting()
        val notices = groupNotices(controller)
        visible.value = false
        val ticket = controller.scheduleBatch(batch)!!
        advanceTimeBy(600_000)
        assertTrue(batchRan.isEmpty())
        assertEquals(batch.ids, controller.hidden.value)
        assertTrue(controller.reserved)

        visible.value = true
        advanceTimeBy(4_999)
        assertEquals(listOf<BatchNotice>(BatchNotice.Scheduled(ticket, batch), BatchNotice.Scheduled(ticket, batch)), notices)
        assertTrue(batchRan.isEmpty())
        advanceTimeBy(600_000)
        assertEquals(listOf(batch), batchRan)
        assertNothingLeft(controller)
    }

    @Test
    fun `leaving and returning within the undo time does not wait, also when the phone cannot be read`() = runTest {
        val controller = waiting { error("unreadable") }
        val notices = singleNotices(controller)
        controller.schedule(plan)
        advanceTimeBy(1_000)
        visible.value = false
        advanceTimeBy(1_000)
        visible.value = true
        advanceTimeBy(3_001)
        assertEquals(listOf(plan), ran)
        assertEquals(1, notices.size)
    }

    @Test
    fun `undo after the return cancels the delete`() = runTest {
        val controller = waiting()
        visible.value = false
        val ticket = controller.schedule(plan)
        advanceTimeBy(60_000)
        visible.value = true
        advanceTimeBy(4_000)
        assertTrue(controller.undo(ticket))
        advanceTimeBy(60_000)
        assertTrue(ran.isEmpty())
        assertNothingLeft(controller)
    }

    @Test
    fun `leaving again during the new undo time waits again`() = runTest {
        val controller = waiting()
        val notices = singleNotices(controller)
        visible.value = false
        controller.schedule(plan)
        advanceTimeBy(60_000)
        visible.value = true
        advanceTimeBy(1_000)
        visible.value = false
        advanceTimeBy(60_000)
        assertTrue(ran.isEmpty())
        visible.value = true
        advanceTimeBy(4_999)
        assertTrue(ran.isEmpty())
        assertEquals(3, notices.size)
        advanceTimeBy(2)
        assertEquals(listOf(plan), ran)
    }

    @Test
    fun `a photo changed during a second wait is compared with the first read`() = runTest {
        val controller = waiting()
        visible.value = false
        controller.schedule(plan)
        advanceTimeBy(60_000)
        visible.value = true
        advanceTimeBy(1_000)
        visible.value = false
        onPhone["content://media/1"] = same.copy(modifiedAt = 2_000)
        advanceTimeBy(60_000)
        visible.value = true
        advanceTimeBy(60_000)
        assertTrue(ran.isEmpty())
        assertNothingLeft(controller)
    }

    @Test
    fun `undo while waiting shows the items again, releases updates and allows a new grouped delete`() = runTest {
        val controller = waiting()
        val notices = groupNotices(controller)
        visible.value = false
        val single = controller.schedule(plan)
        val group = controller.scheduleBatch(batch)!!
        advanceTimeBy(60_000)
        assertNull(controller.scheduleBatch(batch))
        assertTrue(controller.undo(single))
        assertTrue(controller.undo(group))
        assertNothingLeft(controller)
        visible.value = true
        advanceTimeBy(60_000)
        assertTrue(ran.isEmpty() && batchRan.isEmpty())
        assertEquals(1, notices.size)

        assertTrue(controller.scheduleBatch(batch) != null)
        advanceTimeBy(5_001)
        assertEquals(listOf(batch), batchRan)
    }

    @Test
    fun `undo while the phone is read after the return wins and announces nothing again`() = runTest {
        val reading = CompletableDeferred<Unit>()
        var reads = 0
        val controller = waiting { uris ->
            if (++reads == 2) reading.await()
            onPhone.filterKeys { it in uris }
        }
        val notices = singleNotices(controller)
        visible.value = false
        val ticket = controller.schedule(plan)
        advanceTimeBy(60_000)
        visible.value = true
        runCurrent()
        assertEquals(2, reads)
        assertTrue(controller.undo(ticket))
        reading.complete(Unit)
        advanceTimeBy(60_000)
        assertTrue(ran.isEmpty())
        assertEquals(1, notices.size)
        assertNothingLeft(controller)
    }

    @Test
    fun `a photo that changed, is gone, is in the trash or cannot be read after the wait deletes nothing and says so`() = runTest {
        val states = listOf(same.copy(size = 11), same.copy(modifiedAt = 2_000), same.copy(trashed = true), null)
        val both = DeletePlan(phone = listOf(PhoneTarget("media:2", "content://media/2")), nasPath = "/photo/b.jpg")
        for (state in states) for (single in listOf(both, phoneOnly)) {
            visible.value = false
            onPhone["content://media/2"] = same
            val controller = waiting()
            val notices = singleNotices(controller)
            val groupNotices = groupNotices(controller)
            val executed = mutableListOf<DeleteResult>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.executed.toList(executed) }
            controller.schedule(single)
            // Only one item of the group changed: the other one is not deleted either.
            controller.scheduleBatch(batch)
            advanceTimeBy(60_000)
            if (state == null) onPhone -= "content://media/2" else onPhone["content://media/2"] = state
            visible.value = true
            advanceTimeBy(60_000)

            assertTrue("$state", ran.isEmpty() && batchRan.isEmpty())
            assertNothingLeft(controller)
            val finished = (notices.last() as DeletionNotice.Finished).result
            assertEquals(R.string.delete_changed_waiting, finishedMessage(finished))
            assertEquals(listOf(finished), executed)
            val report = (groupNotices.last() as BatchNotice.Finished).report
            assertTrue(report.causes.single() is ChangedWhileWaiting)
            assertEquals(listOf(PhoneFate.NOT_RUN, PhoneFate.NOT_RUN), report.phone.map { it.fate })
        }
    }

    @Test
    fun `a failed read before or after a wait deletes nothing and leaves nothing hidden`() = runTest {
        val errors = listOf(IllegalStateException("unreadable"), CancellationException("read stopped"))
        for (failing in 1..2) for (error in errors) {
            visible.value = false
            var reads = 0
            val controller = waiting { uris -> if (++reads == failing) throw error else onPhone.filterKeys { it in uris } }
            val notices = singleNotices(controller)
            controller.schedule(plan)
            advanceTimeBy(60_000)
            visible.value = true
            advanceTimeBy(60_000)
            assertTrue(ran.isEmpty())
            assertTrue(notices.last() is DeletionNotice.Finished)
            assertNothingLeft(controller)
        }
    }

    @Test
    fun `a delete stopped while it waits leaves nothing hidden`() = runTest {
        visible.value = false
        val scope = TestScope(testScheduler)
        val controller = DeletionController(
            scope, { ran += it; outcome }, visible = visible, phoneState = { emptyMap() }, undoMillis = 5_000,
            executeBatch = { BatchReport(emptyList(), emptyList()) },
        )
        controller.schedule(plan)
        controller.scheduleBatch(batch)
        advanceTimeBy(60_000)
        assertTrue(controller.reserved)
        scope.cancel()
        runCurrent()
        assertNothingLeft(controller)
    }

    @Test
    fun `deletes without phone files run while the app is not visible and read no phone state`() = runTest {
        val nas = DeletePlan(nasPath = "/photo/b.jpg")
        val controller = waiting { error("not needed") }
        visible.value = false
        controller.schedule(nas)
        controller.scheduleBatch(BatchPlan(listOf(nas)))
        advanceTimeBy(5_001)
        assertEquals(listOf(nas), ran)
        assertEquals(listOf(BatchPlan(listOf(nas))), batchRan)
        assertNothingLeft(controller)
    }

    /** The ticket and time of every delete [controller] announces again after a wait, in order. */
    private fun TestScope.log(controller: DeletionController) = mutableListOf<Pair<Long, Long>>().also { seen ->
        val first = HashSet<Long>()
        fun add(ticket: Long) {
            if (!first.add(ticket)) seen += ticket to testScheduler.currentTime
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.notices.collect { if (it is DeletionNotice.Scheduled) add(it.ticket) }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.batchNotices.collect { if (it is BatchNotice.Scheduled) add(it.ticket) }
        }
    }

    private val third = DeletePlan(phone = listOf(PhoneTarget("media:1", "content://media/1")))

    @Test
    fun `regression - waiting deletes, single and grouped, are announced one after the other and run once in order`() = runTest {
        val controller = waiting()
        val again = log(controller)
        visible.value = false
        val a = controller.schedule(plan)
        val b = controller.scheduleBatch(batch)!!
        val c = controller.schedule(third)
        advanceTimeBy(60_000)
        visible.value = true
        val t = testScheduler.currentTime
        runCurrent()
        assertEquals(listOf(a to t), again)
        advanceTimeBy(4_999)
        assertEquals(1, again.size)
        assertTrue(ran.isEmpty())
        advanceTimeBy(2)
        assertEquals(listOf(a to t, b to t + 5_000), again)
        assertEquals(listOf(plan), ran)
        assertTrue(batchRan.isEmpty())
        advanceTimeBy(5_000)
        assertEquals(listOf(a to t, b to t + 5_000, c to t + 10_000), again)
        assertEquals(listOf(batch), batchRan)
        assertEquals(1, ran.size)
        advanceTimeBy(60_000)
        assertEquals(listOf(plan, third), ran)
        assertEquals(1, batchRan.size)
        assertNothingLeft(controller)
    }

    @Test
    fun `undoing the announced or a queued delete lets the others go on`() = runTest {
        // Which of the three is undone while the first one is announced; the undo of a queued one works too.
        for (undone in 0..2) {
            ran.clear()
            batchRan.clear()
            val controller = waiting()
            val again = log(controller)
            visible.value = false
            val tickets = listOf(controller.schedule(plan), controller.scheduleBatch(batch)!!, controller.schedule(third))
            advanceTimeBy(60_000)
            visible.value = true
            advanceTimeBy(1_000)
            assertTrue(controller.undo(tickets[undone]))
            assertEquals(
                listOf(plan.ids, batch.ids, third.ids).filterIndexed { i, _ -> i != undone }.flatten().toSet(),
                controller.hidden.value,
            )
            runCurrent()
            assertEquals(if (undone == 0) tickets.take(2) else tickets.take(1), again.map { it.first })
            advanceTimeBy(60_000)
            assertEquals(tickets.filterIndexed { i, _ -> i != undone || i == 0 }, again.map { it.first })
            assertEquals(listOf(plan, third).filterIndexed { i, _ -> i * 2 != undone }, ran)
            assertEquals(if (undone == 1) 0 else 1, batchRan.size)
            assertNothingLeft(controller)
        }
    }

    @Test
    fun `each waiting delete can be undone when it is announced`() = runTest {
        val controller = waiting()
        val again = log(controller)
        visible.value = false
        val tickets = listOf(controller.schedule(plan), controller.scheduleBatch(batch)!!, controller.schedule(third))
        advanceTimeBy(60_000)
        visible.value = true
        tickets.forEachIndexed { i, ticket ->
            advanceTimeBy(4_000)
            assertEquals(tickets.take(i + 1), again.map { it.first })
            assertTrue(controller.undo(ticket))
        }
        advanceTimeBy(60_000)
        assertTrue(ran.isEmpty() && batchRan.isEmpty())
        assertNothingLeft(controller)
    }

    @Test
    fun `leaving again halfway keeps the order of the waiting deletes`() = runTest {
        val controller = waiting()
        val again = log(controller)
        visible.value = false
        val a = controller.schedule(plan)
        val b = controller.schedule(phoneOnly)
        advanceTimeBy(60_000)
        visible.value = true
        advanceTimeBy(1_000)
        visible.value = false
        advanceTimeBy(60_000)
        assertEquals(listOf(a), again.map { it.first })
        assertTrue(ran.isEmpty())
        visible.value = true
        advanceTimeBy(4_000)
        assertEquals(listOf(a, a), again.map { it.first })
        advanceTimeBy(60_000)
        assertEquals(listOf(a, a, b), again.map { it.first })
        assertEquals(listOf(plan, phoneOnly), ran)
    }

    @Test
    fun `a changed photo is reported for a while before the next waiting delete is announced`() = runTest {
        val controller = waiting()
        val again = log(controller)
        visible.value = false
        controller.schedule(phoneOnly)
        val b = controller.schedule(third)
        advanceTimeBy(60_000)
        onPhone -= "content://media/2"
        visible.value = true
        advanceTimeBy(4_999)
        assertEquals(third.ids, controller.hidden.value)
        assertTrue(again.isEmpty())
        advanceTimeBy(2)
        assertEquals(listOf(b), again.map { it.first })
        advanceTimeBy(5_000)
        assertEquals(listOf(third), ran)
    }

    @Test
    fun `a delete whose undo time ends while the app is visible does not queue behind waiting deletes`() = runTest {
        val controller = waiting()
        visible.value = false
        controller.schedule(plan)
        controller.schedule(third)
        advanceTimeBy(60_000)
        visible.value = true
        controller.schedule(phoneOnly)
        advanceTimeBy(5_001)
        assertEquals(setOf(plan, phoneOnly), ran.toSet())
    }

    @Test
    fun `a slow or hanging first read does not lengthen the undo time or block a delete that did not wait`() = runTest {
        val reads = listOf<suspend () -> Unit>({ delay(3_000) }, { awaitCancellation() })
        for (read in reads) {
            ran.clear()
            batchRan.clear()
            var stopped = 0
            val controller = waiting { read.runCounting { stopped++ }; emptyMap() }
            controller.schedule(plan)
            controller.scheduleBatch(batch)
            advanceTimeBy(4_999)
            assertTrue(ran.isEmpty() && batchRan.isEmpty())
            advanceTimeBy(2)
            assertEquals(listOf(plan), ran)
            assertEquals(listOf(batch), batchRan)
            assertNothingLeft(controller)
            assertEquals("the read ended", 2, stopped)
        }
    }

    private suspend fun (suspend () -> Unit).runCounting(ended: () -> Unit) = try {
        this()
    } finally {
        ended()
    }

    @Test
    fun `undo stops the first read`() = runTest {
        var stopped = false
        val controller = waiting { try { awaitCancellation() } finally { stopped = true } }
        val ticket = controller.schedule(plan)
        advanceTimeBy(1_000)
        assertFalse(stopped)
        controller.undo(ticket)
        runCurrent()
        assertTrue(stopped)
        assertNothingLeft(controller)
    }
}
