// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ShareProposalViewModelTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val eve = LocalDate.of(2026, 12, 31)
    private val target = ShareTarget("h", "/photos")

    private fun photo(key: String, day: LocalDate? = eve) = SharePhoto(
        key, "content://$key", "$key.jpg", 1, 1, "a".repeat(64), day?.let { ShareDate(it, it.atTime(12, 0).atZone(zone).toInstant(), ShareDateOrigin.FILE) },
    )

    private fun proposal(vararg photos: SharePhoto, years: Map<String, YearFolders> = mapOf("2026" to YearFolders.Known(emptyList()))) =
        ShareProposal(target, ShareLayout.PER_DAY, zone, photos.toList(), years = years)

    private var prepared: suspend (progress: (Int) -> Unit) -> ShareProposal? = { proposal(photo("a")) }
    private val prepares = mutableListOf<List<String>>()

    /** What the NAS says of each year asked for. */
    private var listing: suspend (Set<String>) -> YearFolders = { YearFolders.Known(emptyList()) }
    private val listed = mutableListOf<Set<String>>()
    private var submission: suspend (ShareProposal) -> ShareSubmission = { done }

    /** What happens before the copies are stored, such as the check of the folders. */
    private var checking: suspend () -> Unit = {}
    private var stored = 0
    private val submitted = mutableListOf<ShareProposal>()
    private var backups = 0
    private var backupStarts = true
    private val done = ShareSubmission.Done(ShareSubmitResult(1, 0, 0, emptyList()))

    private val nasPrepares = mutableListOf<List<String>>()
    private val dispatcher = UnconfinedTestDispatcher()
    private var settleMillis = 0L

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val vm by lazy {
        ShareProposalViewModel(
            prepare = { keys, progress -> prepares += keys; prepared(progress) },
            listFolders = { p ->
                val years = p.yearsToList
                listed += years
                val answer = listing(years)
                p.withYears(years.associateWith { answer })
            },
            submit = { p, beforeStore ->
                submitted += p
                checking()
                beforeStore()
                stored++
                submission(p)
            },
            startBackup = { backups++; backupStarts },
            prepareFromNas = { paths, progress -> nasPrepares += paths; prepared(progress) },
            clock = { dispatcher.scheduler.currentTime },
            settleMillis = settleMillis,
        )
    }

    private fun editing() = vm.state.value as ShareScreenState.Editing

    @Test
    fun `reading shows progress, a second tap opens nothing and cancelling closes`() {
        val gate = CompletableDeferred<Unit>()
        prepared = { progress -> progress(1); gate.await(); proposal(photo("a")) }
        vm.start(emptyList())
        assertNull(vm.state.value)
        vm.start(listOf("a", "b", "a"))
        vm.start(listOf("c"))
        val loading = vm.state.value as ShareScreenState.Loading
        assertEquals(1 to 2, loading.done to loading.total)
        assertEquals(listOf(listOf("a", "b")), prepares)

        vm.close()
        gate.complete(Unit)
        assertNull(vm.state.value)
        vm.start(listOf("c"))
        assertNotEquals("a new proposal remembers nothing of the last", loading.id, editing().id)
    }

    @Test
    fun `without a shared folder or after an error there is no proposal, and it can be tried again`() {
        prepared = { null }
        vm.start(listOf("a"))
        assertTrue((vm.state.value as ShareScreenState.Stopped).notSetUp)
        prepared = { throw IOException("settings") }
        vm.restart()
        assertFalse((vm.state.value as ShareScreenState.Stopped).notSetUp)
        prepared = { proposal(photo("a")) }
        vm.restart()
        assertTrue(editing().canConfirm)
        assertEquals(3, prepares.size)
    }

    @Test
    fun `an approval is sent once, also with a double tap, and cannot be closed or edited while it is stored`() {
        val gate = CompletableDeferred<Unit>()
        submission = { gate.await(); done }
        vm.start(listOf("a"))
        vm.confirm()
        vm.confirm()
        vm.retry()
        vm.edit { it.withNewFolder(eve, "party") }
        vm.show(ShareDialog.Folder(eve))
        vm.restart()
        vm.close()
        assertTrue(editing().submitting && !editing().canConfirm)
        assertNull(editing().dialog)
        assertEquals("20261231", editing().proposal.groups.single().folder.name)

        gate.complete(Unit)
        assertEquals(done.result, (vm.state.value as ShareScreenState.Done).result)
        vm.confirm()
        assertEquals(1, submitted.size)
        vm.close()
        assertNull(vm.state.value)
    }

    @Test
    fun `changed folders are shown and approved only by a new tap`() {
        submission = { p -> ShareSubmission.FoldersChanged(p.withYears(mapOf("2026" to YearFolders.Known(listOf("20261231 a", "20261231 b"))))) }
        vm.start(listOf("a"))
        vm.confirm()
        assertEquals(setOf(eve), editing().changed)
        assertEquals(ShareBlocker.FoldersChanged, editing().blocker)
        vm.acknowledge()
        assertEquals(ShareBlocker.NoFolder(eve), editing().blocker)
        vm.confirm()
        assertEquals("not complete", 1, submitted.size)

        submission = { done }
        vm.edit { it.withExistingFolder(eve, "20261231 b") }
        assertEquals(1, submitted.size)
        vm.confirm()
        assertEquals("20261231 b", submitted.last().groups.single().folder.name)
        assertTrue(vm.state.value is ShareScreenState.Done)
    }

    @Test
    fun `an approval without an answer of the NAS keeps the proposal and is tried again only by a tap`() {
        vm.start(listOf("a"))
        vm.edit { it.withNewFolder(eve, "party") }
        ShareListProblem.entries.forEachIndexed { i, problem ->
            submission = { ShareSubmission.NotListed(problem) }
            vm.retryOrConfirm(first = i == 0)
            assertEquals(problem, editing().listProblem)
            assertEquals("20261231 party", editing().proposal.groups.single().folder.name)
            assertEquals(i + 1, submitted.size)
        }
        // An edit is no request to log in again, also not for a new year.
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2025, 5, 1)) }
        assertEquals(0, listed.size)
        assertEquals(ShareBlocker.FoldersUnknown, editing().blocker)

        vm.retry()
        assertEquals(listOf(setOf("2025")), listed)
        assertNull(editing().listProblem)
        submission = { done }
        vm.confirm()
        assertTrue(vm.state.value is ShareScreenState.Done)
    }

    @Test
    fun `once an approval was answered again a new year needs no tap`() {
        vm.start(listOf("a"))
        submission = { ShareSubmission.NotListed(ShareListProblem.BUSY) }
        vm.confirm()
        submission = { ShareSubmission.FoldersChanged(it) }
        vm.retry()
        assertEquals(ShareBlocker.FoldersChanged, editing().blocker)
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2025, 5, 1)) }
        assertEquals(listOf(setOf("2025")), listed)
    }

    @Test
    fun `regression - a second tap does not approve a changed folder the user has not seen`() {
        val other = eve.minusDays(1)
        prepared = { proposal(photo("a"), photo("b", other)) }
        submission = { p -> ShareSubmission.FoldersChanged(p.withYears(mapOf("2026" to YearFolders.Known(listOf("20261231 party"))))) }
        vm.start(listOf("a", "b"))
        vm.confirm()
        submission = { done }
        assertEquals("a single match", "20261231 party", editing().proposal.groups.last().folder.name)
        assertEquals("only the folder that is another one", setOf(eve), editing().changed)
        vm.confirm()
        vm.retry()
        // Also not after an edit, or once another year was listed.
        vm.edit { it.withDay(setOf("b"), LocalDate.of(2025, 5, 1)) }
        assertEquals(listOf(setOf("2025")), listed)
        vm.confirm()
        assertEquals(1, submitted.size)

        vm.acknowledge()
        assertEquals("no approval by itself", 1, submitted.size)
        vm.confirm()
        assertTrue(vm.state.value is ShareScreenState.Done)
    }

    @Test
    fun `regression - a late result of a closed proposal changes nothing, also not a newer one`() {
        val late = CompletableDeferred<Unit>()
        val answers = ArrayDeque<suspend () -> ShareProposal?>()
        prepared = { answers.removeFirst()() }
        for (result in listOf<() -> ShareProposal?>({ throw IOException("late") }, { null }, { proposal(photo("old")) })) {
            answers += { withContext(NonCancellable) { late.await() }; result() }
        }
        repeat(3) {
            vm.start(listOf("old"))
            vm.close()
        }
        val open = CompletableDeferred<Unit>()
        answers += { open.await(); proposal(photo("new")) }
        vm.start(listOf("new"))
        late.complete(Unit)
        assertTrue(vm.state.value is ShareScreenState.Loading)
        open.complete(Unit)
        assertEquals("new", editing().proposal.photos.single().key)
    }

    @Test
    fun `regression - a late error of a closed proposal does not open it again`() {
        val late = CompletableDeferred<Unit>()
        prepared = { withContext(NonCancellable) { late.await() }; throw IOException("late") }
        vm.start(listOf("a"))
        vm.close()
        late.complete(Unit)
        assertNull(vm.state.value)
    }

    @Test
    fun `an approval can be cancelled while the folders are checked, and then stores nothing`() {
        val check = CompletableDeferred<Unit>()
        // The check cannot be interrupted, like a connection that is being made.
        checking = { withContext(NonCancellable) { check.await() } }
        vm.start(listOf("a"))
        vm.edit { it.withNewFolder(eve, "party") }
        vm.confirm()
        assertFalse(editing().storing)
        vm.close()
        assertEquals(ShareNotice.Cancelled, editing().notice)
        assertEquals("20261231 party", editing().proposal.groups.single().folder.name)

        // A new approval does not let the cancelled one store its copies too.
        vm.confirm()
        vm.close()
        assertTrue(editing().canConfirm)
        vm.confirm()
        check.complete(Unit)
        assertEquals(3 to 1, submitted.size to stored)
        assertTrue(vm.state.value is ShareScreenState.Done)
    }

    @Test
    fun `after a cancelled check the NAS is not asked by itself, and closing again ends the proposal`() {
        val check = CompletableDeferred<Unit>()
        checking = { check.await() }
        vm.start(listOf("a"))
        vm.confirm()
        vm.close()
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2025, 5, 1)) }
        assertTrue(listed.isEmpty())
        vm.close()
        assertNull(vm.state.value)
        check.complete(Unit)
        assertEquals(0, stored)
        assertNull(vm.state.value)
    }

    private fun ShareProposalViewModel.retryOrConfirm(first: Boolean) = if (first) confirm() else retry()

    @Test
    fun `an incomplete proposal or an unexpected error queues nothing and can be approved again`() {
        vm.start(listOf("a"))
        submission = { ShareSubmission.Incomplete }
        vm.confirm()
        assertEquals(ShareNotice.Incomplete, editing().notice)
        submission = { throw IOException("disk full") }
        vm.confirm()
        assertEquals(ShareNotice.Failed, editing().notice)
        assertTrue(editing().canConfirm)
    }

    @Test
    fun `a new year is asked for by itself, also one that came while the NAS was asked`() {
        val gate = CompletableDeferred<Unit>()
        listing = { gate.await(); YearFolders.Known(emptyList()) }
        vm.start(listOf("a"))
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2025, 5, 1)) }
        assertEquals(ShareBlocker.Listing, editing().blocker)
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2024, 5, 1)) }
        assertEquals(listOf(setOf("2025")), listed)
        gate.complete(Unit)
        assertEquals(listOf(setOf("2025"), setOf("2024")), listed)
        assertEquals("20240501", editing().proposal.groups.single().folder.name)
        assertTrue(editing().canConfirm)
    }

    @Test
    fun `after a login problem the NAS is asked again only by a tap`() {
        prepared = { proposal(photo("a"), years = mapOf("2026" to YearFolders.Unknown(ShareListProblem.NEEDS_USER))) }
        listing = { YearFolders.Unknown(ShareListProblem.NEEDS_USER) }
        vm.start(listOf("a"))
        assertEquals(ShareListProblem.NEEDS_USER, editing().listProblem)
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2025, 5, 1)) }
        vm.edit { it.withDay(setOf("a"), eve) }
        vm.show(ShareDialog.Photos(eve))
        vm.show(null)
        assertTrue(listed.isEmpty())
        vm.retry()
        assertEquals(1, listed.size)
        assertEquals(ShareListProblem.NEEDS_USER, editing().listProblem)
        listing = { YearFolders.Known(emptyList()) }
        vm.retry()
        assertEquals(2, listed.size)
        assertTrue(editing().canConfirm)
        // The NAS answers again, so a new year needs no tap.
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2025, 5, 1)) }
        assertEquals(3, listed.size)
    }

    @Test
    fun `an error while listing is told and not repeated by itself`() {
        listing = { throw IOException("settings") }
        vm.start(listOf("a"))
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2025, 5, 1)) }
        assertEquals(ShareNotice.Failed, editing().notice)
        assertFalse(editing().listing)
        vm.edit { it.withNewFolder(LocalDate.of(2025, 5, 1), "x") }
        assertEquals(1, listed.size)
    }

    @Test
    fun `regression - a tap just as a listing ends does not approve folders the user has not seen`() {
        settleMillis = 1_000
        val gate = CompletableDeferred<Unit>()
        listing = { gate.await(); YearFolders.Known(listOf("20250501 party")) }
        vm.start(listOf("a"))
        assertTrue("nothing was listed on this screen yet", editing().canConfirm)
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2025, 5, 1)) }
        gate.complete(Unit)

        assertEquals("20250501 party", editing().proposal.groups.single().folder.name)
        assertFalse(editing().canConfirm)
        vm.confirm()
        dispatcher.scheduler.advanceTimeBy(999)
        vm.confirm()
        assertTrue(submitted.isEmpty())

        dispatcher.scheduler.advanceTimeBy(2)
        assertTrue(editing().canConfirm)
        assertTrue("no approval by itself", submitted.isEmpty())
        vm.confirm()
        assertTrue(vm.state.value is ShareScreenState.Done)
    }

    @Test
    fun `a later listing starts the wait again`() {
        settleMillis = 1_000
        vm.start(listOf("a"))
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2025, 5, 1)) }
        dispatcher.scheduler.advanceTimeBy(600)
        vm.edit { it.withDay(setOf("a"), LocalDate.of(2024, 5, 1)) }
        dispatcher.scheduler.advanceTimeBy(600)
        assertFalse(editing().canConfirm)
        dispatcher.scheduler.advanceTimeBy(401)
        assertTrue(editing().canConfirm)
    }

    @Test
    fun `photos chosen on the NAS are prepared from there, also when started again`() {
        prepared = { null }
        vm.startFromNas(listOf("/photo/a.jpg", "/photo/a.jpg"))
        vm.start(listOf("b"))
        vm.restart()
        assertEquals(List(2) { listOf("/photo/a.jpg") }, nasPrepares)
        assertTrue(prepares.isEmpty())
        vm.close()
        vm.start(listOf("b"))
        assertEquals(listOf(listOf("b")), prepares)
    }

    @Test
    fun `one folder is offered for photos of more days only`() {
        prepared = { proposal(photo("a"), photo("b", eve.minusDays(1))) }
        vm.start(listOf("a", "b"))
        assertTrue(editing().offersOneFolder)
        vm.edit { it.inOneFolder(true) }
        assertEquals("20261230", editing().proposal.groups.single().folder.name)
        vm.edit { it.inOneFolder(false).without(setOf("b")) }
        assertFalse(editing().offersOneFolder)
        vm.edit { it.without(setOf("a")) }
        assertEquals(ShareBlocker.NoPhotos, editing().blocker)
    }

    @Test
    fun `the backup starts once, and one that cannot start is told`() {
        vm.start(listOf("a"))
        backupStarts = false
        vm.backUp()
        assertEquals(false, editing().backupStarted)
        backupStarts = true
        vm.backUp()
        vm.backUp()
        assertEquals(true, editing().backupStarted)
        assertEquals(2, backups)
    }
}
