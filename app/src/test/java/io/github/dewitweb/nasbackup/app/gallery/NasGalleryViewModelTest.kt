// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.core.media.NasBrowser
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.YearMonth

@OptIn(ExperimentalCoroutinesApi::class)
class NasGalleryViewModelTest {
    private val nas = FakeNas()
    private var root: String? = "/photo/Phone/"
    private var failure: Exception? = null

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private var continuous = false
    private val folderSortDesc = kotlinx.coroutines.flow.MutableStateFlow(false)

    private fun vm() = NasGalleryViewModel(
        rootDir = { root },
        browse = { path -> failLate(); failure?.let { throw it } ?: nas.connect().use { NasBrowser().list(it, path) }.also { reads++; readGate?.await() } },
        continuous = { continuous },
        walk = { walker -> failLate(); failure?.let { throw it } ?: nas.connect().use { walker.next(it, minMedia = 1) }.also { reads++; readGate?.await() } },
        capturedAt = { paths -> dates.filterKeys { it in paths } },
        zone = java.time.ZoneId.of("UTC"),
        locks = locks,
        setLocked = { path, locked -> locks.value = if (locked) locks.value + path else locks.value - path },
        setContinuous = { continuous = it },
        folderSortDescending = folderSortDesc,
        setFolderSortDescending = { folderSortDesc.value = it },
        hidden = hidden,
        deleted = deleted,
        startRestore = { paths ->
            restoreGate?.await()
            restoreFailure?.let { throw it }
            restored += listOf(paths)
            io.github.dewitweb.nasbackup.app.restore.RestoreQueued(queued = paths.size - queueOnPhone, onPhone = queueOnPhone, workId = queueWorkId)
        },
        onRestoreFailed = { restoreErrors += it },
        presence = presence,
        restoring = restoring,
        finishedRestores = finishedRestores,
        collectFolder = { path -> failure?.let { throw it } ?: nas.files.keys.filter { it.startsWith("$path/") } },
        searchPhone = { media, progress -> progress(SearchProgress(1, 2)); searches.getValue(media.path).await() },
        backupRuns = backupRuns,
    )

    /** A read that started with this set does not notice a cancel: it goes on and then fails, like a blocking NAS call. */
    private var lateFailure: kotlinx.coroutines.CompletableDeferred<Exception>? = null

    private suspend fun failLate() = lateFailure?.let { late -> throw withContext(NonCancellable) { late.await() } }

    /** How often the NAS was read, and what a read waits for after it has its result. */
    private var reads = 0
    private var readGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private val backupRuns = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /** Results of "Search on phone" by NAS path, completed by the test. */
    private val searches = mutableMapOf<String, kotlinx.coroutines.CompletableDeferred<PhoneSearchResult>>()

    /** Phone presence: the files of the older tests are known to be missing from the phone. */
    private val presence = kotlinx.coroutines.flow.MutableStateFlow<PhonePresenceIndex?>(
        PhonePresenceIndex(present = emptySet(), absent = setOf("/photo/Phone/a.jpg", "/photo/Phone/b.jpg", "/photo/Phone/c.jpg")),
    )
    private val restoring = kotlinx.coroutines.flow.MutableStateFlow(setOf<String>())
    private val finishedRestores = kotlinx.coroutines.flow.MutableStateFlow(setOf<java.util.UUID>())
    /** Work id of the restore the fake queues. */
    private var queueWorkId: java.util.UUID? = null
    /** How many files the final phone check before queuing finds on the phone. */
    private var queueOnPhone = 0

    private val restored = mutableListOf<List<String>>()
    private var restoreFailure: Exception? = null
    private var restoreGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private val restoreErrors = mutableListOf<Exception>()

    private val hidden = kotlinx.coroutines.flow.MutableStateFlow(setOf<String>())
    private val deleted = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)

    private val locks = kotlinx.coroutines.flow.MutableStateFlow(listOf<String>())
    private val dates = mutableMapOf<String, Long>()

    @Test
    fun `starts in the photo folder and navigates into folders and back up`() = runTest {
        nas.put("/photo/Phone/Camera/2026/12/a.jpg", byteArrayOf(1))
        val vm = vm()
        assertEquals("/photo/Phone", vm.state.value.path)
        assertFalse(vm.state.value.canGoUp)
        assertEquals(listOf("Camera"), vm.state.value.folder!!.folders.map { it.name })

        vm.open("/photo/Phone/Camera/2026/12")
        assertEquals("Camera/2026/12", vm.state.value.title)
        assertEquals(listOf("a.jpg"), vm.state.value.folder!!.media.map { it.name })

        vm.up()
        assertEquals("/photo/Phone/Camera/2026", vm.state.value.path)
        vm.up()
        vm.up()
        vm.up()
        assertEquals("/photo/Phone", vm.state.value.path)
    }

    @Test
    fun `reports missing settings, an unreachable NAS and login problems`() = runTest {
        root = ""
        assertEquals(NasError.NOT_CONFIGURED, vm().state.value.error)

        root = "/photo"
        failure = NasNotConfiguredException()
        assertEquals(NasError.NOT_CONFIGURED, vm().state.value.error)
        failure = AuthenticationFailedException("wrong password")
        assertEquals(NasError.NEEDS_USER, vm().state.value.error)
        failure = RemoteFsException("timeout")
        val vm = vm()
        assertEquals(NasError.UNREACHABLE, vm.state.value.error)

        failure = null
        nas.put("/photo/a.jpg", byteArrayOf(1))
        vm.retry()
        assertEquals(null, vm.state.value.error)
        assertTrue(vm.state.value.folder!!.media.isNotEmpty())
    }

    @Test
    fun `timeline shows months newest first and loads more while scrolling`() = runTest {
        continuous = true
        nas.put("/photo/Phone/Camera/2026/12/a.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/Camera/2026/11/b.jpg", byteArrayOf(1))
        val vm = vm()
        assertEquals(listOf(YearMonth.of(2026, 12)), vm.state.value.sections.map { it.month })
        assertEquals("Camera / 2026 / 12", vm.state.value.folderTitle("/photo/Phone/Camera/2026/12/a.jpg"))
        assertFalse(vm.state.value.canGoUp)

        vm.loadMore()
        assertEquals(listOf("a.jpg", "b.jpg"), vm.state.value.media.map { it.name })
        vm.loadMore()
        assertTrue(vm.state.value.endReached)
    }

    @Test
    fun `timeline merges all categories per month, ordered by capture date, with the viewer in display order`() = runTest {
        continuous = true
        nas.put("/photo/Phone/Camera/2026/12/old.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/WhatsApp/2026/12/IMG-20261220-WA0001.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/2026/12/just-deleted-on-phone.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/loose.jpg", byteArrayOf(1))
        dates["/photo/Phone/Camera/2026/12/old.jpg"] = Instant.parse("2026-12-02T00:00:00Z").toEpochMilli()
        dates["/photo/Phone/2026/12/just-deleted-on-phone.jpg"] = Instant.parse("2026-12-27T21:00:00Z").toEpochMilli()
        val vm = vm()
        vm.loadMore()

        val s = vm.state.value
        assertEquals(listOf(YearMonth.of(2026, 12), null), s.sections.map { it.month })
        val names = listOf("just-deleted-on-phone.jpg", "IMG-20261220-WA0001.jpg", "old.jpg", "loose.jpg")
        assertEquals(names, s.media.map { it.name })
        val viewer = s.viewerRequest(s.media[1])
        assertEquals(names, viewer.items.map { it.name })
        assertEquals(1, viewer.startIndex)
    }

    @Test
    fun `regression - a failure while scrolling keeps what was loaded and retries the rest`() = runTest {
        continuous = true
        nas.put("/photo/Phone/Camera/2026/12/a.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/Camera/2026/11/b.jpg", byteArrayOf(1))
        val vm = vm()
        failure = RemoteFsException("timeout")
        vm.loadMore()
        assertEquals(NasError.UNREACHABLE, vm.state.value.error)
        assertEquals(1, vm.state.value.sections.size)

        failure = null
        vm.retry()
        assertEquals(listOf("a.jpg", "b.jpg"), vm.state.value.media.map { it.name })
    }

    @Test
    fun `folders of the folder view are listed 0-9, a-z or z-a and the order toggles`() = runTest {
        listOf("Camera", "whatsApp", "2026", "2024", "9").forEach { nas.put("/photo/Phone/$it/a.jpg", byteArrayOf(1)) }
        val vm = vm()
        assertEquals(listOf("9", "2024", "2026", "Camera", "whatsApp"), vm.state.value.folder!!.folders.map { it.name })

        vm.toggleFolderSort()
        assertTrue(folderSortDesc.value)
        assertEquals(listOf("whatsApp", "Camera", "2026", "2024", "9"), vm.state.value.folder!!.folders.map { it.name })
    }

    @Test
    fun `NAS files can be locked and unlocked`() = runTest {
        nas.put("/photo/Phone/a.jpg", byteArrayOf(1))
        val vm = vm()
        vm.toggleLock("/photo/Phone/a.jpg")
        assertEquals(setOf("/photo/Phone/a.jpg"), vm.state.value.locked)
        vm.toggleLock("/photo/Phone/a.jpg")
        assertEquals(emptySet<String>(), vm.state.value.locked)
    }

    @Test
    fun `switching the view is remembered and reloads the gallery`() = runTest {
        nas.put("/photo/Phone/Camera/2026/12/a.jpg", byteArrayOf(1))
        val vm = vm()
        assertFalse(vm.state.value.continuous)
        vm.showContinuous(true)
        assertTrue(continuous)
        assertTrue(vm.state.value.continuous)
        assertEquals(listOf("a.jpg"), vm.state.value.media.map { it.name })
    }

    @Test
    fun `items being deleted are hidden and deleted files are removed from the gallery`() = runTest {
        continuous = true
        nas.put("/photo/Phone/Camera/2026/12/a.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/Camera/2026/12/b.jpg", byteArrayOf(1))
        val vm = vm()

        hidden.value = setOf("/photo/Phone/Camera/2026/12/a.jpg")
        assertEquals(listOf("b.jpg"), vm.state.value.media.map { it.name })
        hidden.value = emptySet()
        assertEquals(setOf("a.jpg", "b.jpg"), vm.state.value.media.map { it.name }.toSet())

        deleted.emit("/photo/Phone/Camera/2026/12/a.jpg")
        assertEquals(listOf("b.jpg"), vm.state.value.media.map { it.name })
        deleted.emit("/photo/Phone/Camera/2026/12/b.jpg")
        assertTrue(vm.state.value.sections.isEmpty())
    }

    @Test
    fun `select mode picks NAS media and ends on cancel or navigation`() = runTest {
        nas.put("/photo/Phone/a.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/b.mp4", byteArrayOf(1))
        nas.put("/photo/Phone/Camera/c.jpg", byteArrayOf(1))
        val vm = vm()

        vm.startSelection("/photo/Phone/a.jpg")
        vm.toggleSelected("/photo/Phone/b.mp4")
        assertEquals(setOf("a.jpg", "b.mp4"), vm.state.value.selectedMedia.map { it.name }.toSet())
        vm.toggleSelected("/photo/Phone/a.jpg")
        assertEquals(listOf("b.mp4"), vm.state.value.selectedMedia.map { it.name })

        hidden.value = setOf("/photo/Phone/b.mp4")
        assertEquals(0, vm.state.value.selection.count)
        hidden.value = emptySet()

        vm.clearSelection()
        assertFalse(vm.state.value.selection.active)
        vm.startSelection("/photo/Phone/a.jpg")
        vm.open("/photo/Phone/Camera")
        assertFalse(vm.state.value.selection.active)
    }

    @Test
    fun `restore from the menu queues one shown file and keeps the selection`() = runTest {
        nas.put("/photo/Phone/a.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/b.jpg", byteArrayOf(1))
        val vm = vm()
        vm.startSelection("/photo/Phone/b.jpg")

        vm.restore("/photo/Phone/a.jpg")
        vm.restore("/photo/Phone/missing.jpg")

        assertEquals(listOf(listOf("/photo/Phone/a.jpg")), restored)
        assertEquals(NasRestoreRequest(outcome = RestoreOutcome(1, 1, 0, 0, 0)), vm.state.value.restore)
        assertEquals(1, vm.state.value.selection.count)
        vm.dismissRestore()
        assertEquals(NasRestoreRequest(), vm.state.value.restore)
    }

    @Test
    fun `restoring the selection queues the shown selected files once and then ends select mode`() = runTest {
        nas.put("/photo/Phone/a.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/b.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/c.jpg", byteArrayOf(1))
        val vm = vm()
        vm.startSelection("/photo/Phone/a.jpg")
        vm.toggleSelected("/photo/Phone/b.jpg")
        vm.toggleSelected("/photo/Phone/c.jpg")
        hidden.value = setOf("/photo/Phone/c.jpg")
        assertEquals(2, vm.state.value.selection.count)

        vm.restoreSelected()

        assertEquals(1, restored.size)
        assertEquals(listOf("/photo/Phone/a.jpg", "/photo/Phone/b.jpg"), restored.single().sorted())
        assertEquals(2, vm.state.value.restore.outcome?.queued)
        assertFalse(vm.state.value.selection.active)
    }

    @Test
    fun `a restore that cannot be queued keeps the selection, reports it, and can be tried again`() = runTest {
        nas.put("/photo/Phone/a.jpg", byteArrayOf(1))
        val vm = vm()
        vm.startSelection("/photo/Phone/a.jpg")
        restoreFailure = IllegalStateException("Cannot save the restore list")

        vm.restoreSelected()

        assertTrue(vm.state.value.restore.failed)
        assertEquals(1, restoreErrors.size)
        assertEquals(1, vm.state.value.selection.count)
        assertTrue(restored.isEmpty())

        restoreFailure = null
        vm.restoreSelected()
        assertEquals(listOf(listOf("/photo/Phone/a.jpg")), restored)
        assertFalse(vm.state.value.selection.active)
    }

    @Test
    fun `repeated restore taps while queuing are ignored`() = runTest {
        nas.put("/photo/Phone/a.jpg", byteArrayOf(1))
        val vm = vm()
        vm.startSelection("/photo/Phone/a.jpg")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        restoreGate = gate

        vm.restoreSelected()
        vm.restoreSelected()
        vm.restore("/photo/Phone/a.jpg")
        assertTrue(vm.state.value.restore.queuing)
        assertTrue(vm.state.value.selection.active)

        gate.complete(Unit)
        assertEquals(listOf(listOf("/photo/Phone/a.jpg")), restored)
        assertEquals(1, vm.state.value.restore.outcome?.queued)
    }

    @Test
    fun `regression - the queued message goes once that restore ended, not when another restore ends`() = runTest {
        nas.put("/photo/Phone/a.jpg", byteArrayOf(1))
        val work = java.util.UUID.randomUUID()
        queueWorkId = work
        finishedRestores.value = setOf(java.util.UUID.randomUUID())
        val vm = vm()

        vm.restore("/photo/Phone/a.jpg")
        assertEquals(work, vm.state.value.restore.outcome?.workId)
        finishedRestores.value = finishedRestores.value + java.util.UUID.randomUUID()
        assertEquals(1, vm.state.value.restore.outcome?.queued)

        finishedRestores.value = finishedRestores.value + work
        assertEquals(NasRestoreRequest(), vm.state.value.restore)
    }

    @Test
    fun `search result replaces the unknown presence until the next phone scan`() = runTest {
        nas.put("/photo/Phone/u.jpg", byteArrayOf(1))
        val u = "/photo/Phone/u.jpg"
        searches[u] = kotlinx.coroutines.CompletableDeferred()
        val vm = vm()
        assertEquals(PresenceInfo(PhonePresence.UNKNOWN, PresenceReason.SCAN), vm.state.value.presenceInfo(u))

        vm.searchOnPhone(u)
        assertEquals(u, vm.state.value.search?.path)
        assertEquals(SearchProgress(1, 2), vm.state.value.search?.progress)
        searches.getValue(u).complete(PhoneSearchResult(PhonePresence.PRESENT, PresenceReason.FOUND))

        assertEquals(null, vm.state.value.search)
        assertEquals(PhonePresence.PRESENT, vm.state.value.presenceOf(u))
        assertEquals(PresenceInfo(PhonePresence.PRESENT, PresenceReason.FOUND), vm.state.value.presenceInfo(u))

        presence.value = PhonePresenceIndex(present = emptySet(), absent = setOf("/photo/Phone/other.jpg"))
        assertEquals(PresenceInfo(PhonePresence.UNKNOWN, PresenceReason.SCAN), vm.state.value.presenceInfo(u))
    }

    @Test
    fun `a cancelled search or one for another file shows nothing`() = runTest {
        nas.put("/photo/Phone/u.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/v.jpg", byteArrayOf(1))
        val u = "/photo/Phone/u.jpg"
        val v = "/photo/Phone/v.jpg"
        searches[u] = kotlinx.coroutines.CompletableDeferred()
        searches[v] = kotlinx.coroutines.CompletableDeferred()
        val vm = vm()

        vm.searchOnPhone(u)
        vm.cancelSearch()
        assertEquals(null, vm.state.value.search)
        searches.getValue(u).complete(PhoneSearchResult(PhonePresence.ABSENT, PresenceReason.NOT_FOUND))
        assertEquals(PhonePresence.UNKNOWN, vm.state.value.presenceOf(u))

        searches[u] = kotlinx.coroutines.CompletableDeferred()
        vm.searchOnPhone(u)
        vm.searchOnPhone(v)
        assertEquals(v, vm.state.value.search?.path)
        searches.getValue(u).complete(PhoneSearchResult(PhonePresence.ABSENT, PresenceReason.NOT_FOUND))
        assertEquals(PhonePresence.UNKNOWN, vm.state.value.presenceOf(u))
        searches.getValue(v).complete(PhoneSearchResult(PhonePresence.ABSENT, PresenceReason.NOT_FOUND))
        assertEquals(PresenceInfo(PhonePresence.ABSENT, PresenceReason.NOT_FOUND), vm.state.value.presenceInfo(v))
    }

    @Test
    fun `files on the phone are never queued and the counts say why, absent ones are queued at once`() = runTest {
        nas.put("/photo/Phone/a.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/b.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/c.jpg", byteArrayOf(1))
        presence.value = PhonePresenceIndex(present = setOf("/photo/Phone/a.jpg"), absent = setOf("/photo/Phone/b.jpg", "/photo/Phone/c.jpg"))
        restoring.value = setOf("/photo/Phone/c.jpg")
        val vm = vm()
        assertEquals(PhonePresence.PRESENT, vm.state.value.presenceOf("/photo/Phone/a.jpg"))

        vm.restore("/photo/Phone/a.jpg")
        assertTrue(restored.isEmpty())
        assertEquals(RestoreOutcome(selected = 1, queued = 0, onPhone = 1, alreadyQueued = 0, leftOutUnknown = 0), vm.state.value.restore.outcome)

        vm.dismissRestore()
        vm.startSelection("/photo/Phone/a.jpg")
        vm.toggleSelected("/photo/Phone/b.jpg")
        vm.toggleSelected("/photo/Phone/c.jpg")
        vm.restoreSelected()
        assertEquals(listOf(listOf("/photo/Phone/b.jpg")), restored)
        assertEquals(RestoreOutcome(selected = 3, queued = 1, onPhone = 1, alreadyQueued = 1, leftOutUnknown = 0), vm.state.value.restore.outcome)
        assertFalse(vm.state.value.selection.active)
    }

    @Test
    fun `files of unknown presence need consent, the user can restore all or only the absent ones`() = runTest {
        nas.put("/photo/Phone/a.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/d.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/e.jpg", byteArrayOf(1))
        val vm = vm()
        vm.startSelection("/photo/Phone/a.jpg")
        vm.toggleSelected("/photo/Phone/d.jpg")
        vm.toggleSelected("/photo/Phone/e.jpg")

        vm.restoreSelected()
        val confirm = vm.state.value.restore.confirm!!
        assertEquals(listOf("/photo/Phone/a.jpg"), confirm.absent)
        assertEquals(setOf("/photo/Phone/d.jpg", "/photo/Phone/e.jpg"), confirm.unknown.toSet())
        assertTrue(restored.isEmpty())
        vm.restoreSelected()
        assertTrue(restored.isEmpty())

        vm.dismissRestore()
        assertEquals(NasRestoreRequest(), vm.state.value.restore)
        assertTrue(vm.state.value.selection.active)

        vm.restoreSelected()
        vm.confirmRestore(includeUnknown = false)
        assertEquals(listOf(listOf("/photo/Phone/a.jpg")), restored)
        assertEquals(RestoreOutcome(selected = 3, queued = 1, onPhone = 0, alreadyQueued = 0, leftOutUnknown = 2), vm.state.value.restore.outcome)

        vm.dismissRestore()
        presence.value = null
        vm.restore("/photo/Phone/d.jpg")
        vm.confirmRestore(includeUnknown = true)
        assertEquals(listOf("/photo/Phone/d.jpg"), restored.last())
        assertEquals(RestoreOutcome(selected = 1, queued = 1, onPhone = 0, alreadyQueued = 0, leftOutUnknown = 0), vm.state.value.restore.outcome)
    }

    @Test
    fun `restoring a folder queues the absent files in it and its subfolders and counts files found on the phone at queuing`() = runTest {
        nas.put("/photo/Phone/Camera/x.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/Camera/2026/y.jpg", byteArrayOf(1))
        nas.put("/photo/Phone/Other/z.jpg", byteArrayOf(1))
        presence.value = PhonePresenceIndex(present = emptySet(), absent = setOf("/photo/Phone/Camera/x.jpg", "/photo/Phone/Camera/2026/y.jpg"))
        queueOnPhone = 1
        val vm = vm()

        vm.restoreFolder("/photo/Phone/Camera")

        assertEquals(setOf("/photo/Phone/Camera/x.jpg", "/photo/Phone/Camera/2026/y.jpg"), restored.single().toSet())
        assertEquals(RestoreOutcome(selected = 2, queued = 1, onPhone = 1, alreadyQueued = 0, leftOutUnknown = 0), vm.state.value.restore.outcome)
    }

    @Test
    fun `a folder that cannot be listed reports it and queues nothing`() = runTest {
        nas.put("/photo/Phone/a.jpg", byteArrayOf(1))
        val vm = vm()
        failure = RemoteFsException("timeout")
        vm.restoreFolder("/photo/Phone")
        assertTrue(vm.state.value.restore.failed)
        assertTrue(restored.isEmpty())
    }

    private val dec = "/photo/Phone/Camera/2026/12/a.jpg"
    private val nov = "/photo/Phone/Camera/2026/11/b.jpg"
    private val jan = "/photo/Phone/Camera/2027/01/new.jpg"

    private fun gate() = kotlinx.coroutines.CompletableDeferred<Unit>().also { readGate = it }

    private fun names(vm: NasGalleryViewModel) = vm.state.value.media.map { it.name }

    /** A timeline with [dec] and [nov], read to its end. */
    private fun timeline(): NasGalleryViewModel {
        continuous = true
        nas.put(dec, byteArrayOf(1))
        nas.put(nov, byteArrayOf(1))
        return vm().also { vm -> while (!vm.state.value.endReached) vm.loadMore() }
    }

    /** A backup puts [jan] on the NAS and ends. */
    private fun backUp() {
        nas.put(jan, byteArrayOf(1))
        backupRuns.value++
    }

    @Test
    fun `regression - refresh after the end was reached shows the photos of a new year`() = runTest {
        val vm = timeline()
        nas.put(jan, byteArrayOf(1))

        vm.refresh()

        assertEquals(YearMonth.of(2027, 1), vm.state.value.sections.first().month)
        assertEquals(1, vm.state.value.refreshCount)
        assertFalse(vm.state.value.endReached)
        while (!vm.state.value.endReached) vm.loadMore()
        assertEquals(listOf("new.jpg", "a.jpg", "b.jpg"), names(vm))
    }

    @Test
    fun `refresh reads the open folder again and stays in it`() = runTest {
        nas.put(dec, byteArrayOf(1))
        val vm = vm()
        vm.open("/photo/Phone/Camera/2026/12")
        nas.put("/photo/Phone/Camera/2026/12/b.jpg", byteArrayOf(1))
        val gate = gate()

        vm.refresh()
        assertTrue(vm.state.value.refreshing)
        assertFalse(vm.state.value.loading)
        assertEquals(listOf("a.jpg"), names(vm))

        gate.complete(Unit)
        assertEquals(setOf("a.jpg", "b.jpg"), names(vm).toSet())
        assertEquals("Camera/2026/12", vm.state.value.title)
        assertFalse(vm.state.value.refreshing)
    }

    @Test
    fun `what is shown stays during a refresh and is replaced at once, with its locks`() = runTest {
        val vm = timeline()
        vm.toggleLock(dec)
        nas.put(jan, byteArrayOf(1))
        val seen = mutableListOf<NasGalleryState>()
        val collecting = kotlinx.coroutines.CoroutineScope(Dispatchers.Main).launch { vm.state.collect { seen += it } }
        val gate = gate()

        vm.refresh()
        assertTrue(vm.state.value.refreshing)
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))
        gate.complete(Unit)

        assertEquals(listOf("new.jpg"), names(vm))
        assertTrue(seen.all { s -> s.media.map { it.name } in listOf(listOf("a.jpg", "b.jpg"), listOf("new.jpg")) })
        assertTrue(seen.none { it.loading })
        assertEquals(setOf(dec), vm.state.value.locked)
        collecting.cancel()
    }

    @Test
    fun `regression - a load that runs when a refresh ends adds nothing to the new list`() = runTest {
        continuous = true
        nas.put(dec, byteArrayOf(1))
        nas.put(nov, byteArrayOf(1))
        val vm = vm()
        val loading = gate()
        vm.loadMore()
        assertTrue(vm.state.value.loadingMore)
        nas.put(jan, byteArrayOf(1))
        readGate = null

        vm.refresh()
        assertEquals(listOf("new.jpg"), names(vm))
        assertFalse(vm.state.value.loadingMore)
        loading.complete(Unit)
        assertEquals(listOf("new.jpg"), names(vm))

        while (!vm.state.value.endReached) vm.loadMore()
        assertEquals(listOf("new.jpg", "a.jpg", "b.jpg"), names(vm))
    }

    @Test
    fun `a load that ends during a refresh that fails is kept and the old list loads on`() = runTest {
        continuous = true
        nas.put(dec, byteArrayOf(1))
        nas.put(nov, byteArrayOf(1))
        val vm = vm()
        val loading = gate()
        vm.loadMore()
        failure = RemoteFsException("timeout")

        vm.refresh()
        assertEquals(NasError.UNREACHABLE, vm.state.value.refreshError)
        loading.complete(Unit)
        failure = null
        while (!vm.state.value.endReached) vm.loadMore()
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))
        assertEquals(null, vm.state.value.refreshError)
    }

    @Test
    fun `an unreachable NAS keeps the list of both views and tells it`() = runTest {
        val timeline = timeline()
        continuous = false
        val folder = vm().also { it.open("/photo/Phone/Camera/2026/12") }
        failure = RemoteFsException("timeout")

        for ((vm, shown) in listOf(timeline to listOf("a.jpg", "b.jpg"), folder to listOf("a.jpg"))) {
            vm.refresh()
            assertEquals(shown, names(vm))
            assertEquals(NasError.UNREACHABLE, vm.state.value.refreshError)
            assertEquals(null, vm.state.value.error)
            assertFalse(vm.state.value.refreshing)
        }

        failure = null
        nas.put(jan, byteArrayOf(1))
        timeline.refresh()
        assertEquals(null, timeline.state.value.refreshError)
        assertEquals(listOf("new.jpg"), names(timeline))
    }

    @Test
    fun `a refresh waits for a viewer opened meanwhile, and leaves out what was deleted in it`() = runTest {
        val vm = timeline()
        nas.put(jan, byteArrayOf(1))
        nas.put("/photo/Phone/Camera/2027/01/gone.jpg", byteArrayOf(1))
        val gate = gate()
        vm.refresh()
        vm.onCovered(true)
        gate.complete(Unit)
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))
        assertTrue(vm.state.value.refreshing)

        deleted.emit("/photo/Phone/Camera/2027/01/gone.jpg")
        vm.onCovered(false)
        assertEquals(listOf("new.jpg"), names(vm))
        assertFalse(vm.state.value.refreshing)
    }

    @Test
    fun `another folder or view opened during a refresh is not replaced by it`() = runTest {
        nas.put(dec, byteArrayOf(1))
        nas.put("/photo/Phone/loose.jpg", byteArrayOf(1))
        val vm = vm()
        val gate = gate()
        vm.refresh()
        readGate = null
        vm.open("/photo/Phone/Camera/2026/12")
        gate.complete(Unit)
        assertEquals(listOf("a.jpg"), names(vm))
        assertFalse(vm.state.value.refreshing)
        assertEquals(0, vm.state.value.refreshCount)
    }

    @Test
    fun `after a backup the shown tab shows the new files by itself, once`() = runTest {
        val vm = timeline()
        vm.onPlace(true)
        val before = reads

        backUp()

        assertEquals(listOf("new.jpg"), names(vm))
        assertEquals(1, vm.state.value.autoRefreshCount)
        assertEquals(0, vm.state.value.refreshCount)
        vm.onPlace(null)
        vm.onPlace(true)
        assertEquals(before + 1, reads)
    }

    @Test
    fun `without new files nothing is read when the tab is shown again`() = runTest {
        val vm = timeline()
        val before = reads
        vm.onPlace(true)
        vm.onPlace(null)
        vm.onPlace(true)
        assertEquals(before, reads)
    }

    @Test
    fun `a backup that ended while the tab was not shown is read when it is shown`() = runTest {
        val vm = timeline()
        vm.onPlace(true)
        vm.onPlace(null)
        backUp()
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))

        vm.onPlace(true)
        assertEquals(listOf("new.jpg"), names(vm))
    }

    @Test
    fun `new files wait until the viewer, the selection or the restore question is closed`() = runTest {
        presence.value = null
        val open = listOf<Pair<(NasGalleryViewModel) -> Unit, (NasGalleryViewModel) -> Unit>>(
            { vm: NasGalleryViewModel -> vm.onCovered(true) } to { it.onCovered(false) },
            { vm: NasGalleryViewModel -> vm.startSelection(dec) } to { it.clearSelection() },
            { vm: NasGalleryViewModel -> vm.restore(dec) } to { it.dismissRestore() },
        )
        for ((start, end) in open) {
            nas.files.remove(jan)
            val vm = timeline()
            vm.onPlace(true)
            start(vm)
            backUp()
            assertEquals(listOf("a.jpg", "b.jpg"), names(vm))
            end(vm)
            assertEquals(listOf("new.jpg"), names(vm))
        }
    }

    @Test
    fun `a user who scrolled down keeps the list until they are at the top again`() = runTest {
        val vm = timeline()
        vm.onPlace(false)
        val before = reads
        backUp()
        assertEquals(before, reads)

        // Scrolled away while the new list is read: it is not shown either.
        val gate = gate()
        vm.onPlace(true)
        vm.onPlace(false)
        gate.complete(Unit)
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))

        vm.onPlace(true)
        assertEquals(listOf("new.jpg"), names(vm))
    }

    @Test
    fun `a refresh by itself that fails tells nothing and is tried again only when the tab is shown again`() = runTest {
        val vm = timeline()
        vm.onPlace(true)
        failure = RemoteFsException("timeout")
        backUp()
        assertEquals(null, vm.state.value.refreshError)
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))

        failure = null
        vm.onPlace(false)
        vm.onPlace(true)
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))
        vm.onPlace(null)
        vm.onPlace(true)
        assertEquals(listOf("new.jpg"), names(vm))
    }

    @Test
    fun `a backup that ends during a load is read after it`() = runTest {
        continuous = true
        nas.put(dec, byteArrayOf(1))
        val gate = gate()
        val vm = vm()
        vm.onPlace(true)
        backUp()
        readGate = null
        gate.complete(Unit)
        assertEquals(listOf("new.jpg"), names(vm))
    }

    /** The next read fails, but only when the result is completed, also after a cancel. */
    private fun late() = kotlinx.coroutines.CompletableDeferred<Exception>().also { lateFailure = it }

    @Test
    fun `regression - a cancelled refresh that fails later changes nothing in the folder opened after it`() = runTest {
        nas.put(dec, byteArrayOf(1))
        nas.put(nov, byteArrayOf(1))
        val vm = vm()
        val late = late()
        vm.refresh()
        lateFailure = null
        vm.open("/photo/Phone/Camera/2026/12")
        nas.put("/photo/Phone/Camera/2026/12/b.jpg", byteArrayOf(1))
        val gate = gate()
        vm.refresh()
        readGate = null

        late.complete(RemoteFsException("timeout"))
        assertEquals(null, vm.state.value.refreshError)
        assertTrue(vm.state.value.refreshing)
        assertEquals(0, vm.state.value.refreshCount)

        // The running refresh is still known, so another folder ends it.
        vm.open("/photo/Phone/Camera/2026/11")
        gate.complete(Unit)
        assertEquals("Camera/2026/11", vm.state.value.title)
        assertEquals(listOf("b.jpg"), names(vm))
        assertFalse(vm.state.value.loading)
    }

    @Test
    fun `regression - a cancelled load of a folder or of more months that fails later tells no error`() = runTest {
        nas.put(dec, byteArrayOf(1))
        nas.put(nov, byteArrayOf(1))
        val folder = vm()
        val lateFolder = late()
        folder.open("/photo/Phone/Camera/2026/11")
        lateFailure = null
        folder.open("/photo/Phone/Camera/2026/12")
        lateFolder.complete(RemoteFsException("timeout"))
        assertEquals(null, folder.state.value.error)
        assertEquals(listOf("a.jpg"), names(folder))

        continuous = true
        val timeline = vm()
        val lateMonths = late()
        timeline.loadMore()
        lateFailure = null
        nas.put(jan, byteArrayOf(1))
        timeline.refresh()
        lateMonths.complete(RemoteFsException("timeout"))
        assertEquals(null, timeline.state.value.error)
        assertEquals(listOf("new.jpg"), names(timeline))
    }

    @Test
    fun `regression - a refresh by itself that fails while the tab is hidden is tried again when it is shown`() = runTest {
        val vm = timeline()
        vm.onPlace(true)
        val late = late()
        backUp()
        lateFailure = null
        vm.onPlace(null)
        late.complete(RemoteFsException("timeout"))
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))

        vm.onPlace(true)
        assertEquals(listOf("new.jpg"), names(vm))
    }

    @Test
    fun `regression - a user who scrolled down during their refresh keeps the list and place until they are at the top`() = runTest {
        val vm = timeline()
        vm.onPlace(true)
        nas.put(jan, byteArrayOf(1))
        val gate = gate()
        vm.refresh()
        vm.onPlace(false)
        vm.onCovered(true)
        gate.complete(Unit)
        readGate = null
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))
        assertFalse(vm.state.value.refreshing)
        vm.onCovered(false)
        vm.onPlace(null)
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))

        vm.onPlace(true)
        assertEquals(listOf("new.jpg"), names(vm))
        // The new month comes above the first shown item, so the screen must go to the top.
        assertEquals(1, vm.state.value.autoRefreshCount)
    }

    @Test
    fun `regression - a user who scrolls down while selecting during their refresh gets the new list at the top, without a spinner`() = runTest {
        val vm = timeline()
        vm.onPlace(true)
        nas.put(jan, byteArrayOf(1))
        val gate = gate()
        vm.refresh()
        vm.startSelection(dec)
        gate.complete(Unit)
        readGate = null
        assertTrue(vm.state.value.refreshing)

        vm.onPlace(false)
        assertFalse(vm.state.value.refreshing)
        vm.clearSelection()
        assertEquals(listOf("a.jpg", "b.jpg"), names(vm))
        assertFalse(vm.state.value.refreshing)

        vm.onPlace(true)
        assertEquals(listOf("new.jpg"), names(vm))
        // The new month comes above the first shown item, so the screen must go to the top.
        assertEquals(1, vm.state.value.autoRefreshCount)
    }

    @Test
    fun `a folder refreshed while selecting further down keeps its place`() = runTest {
        nas.put(dec, byteArrayOf(1))
        val vm = vm()
        vm.open("/photo/Phone/Camera/2026/12")
        nas.put("/photo/Phone/Camera/2026/12/b.jpg", byteArrayOf(1))
        val gate = gate()
        vm.refresh()
        vm.startSelection(dec)
        gate.complete(Unit)
        vm.onPlace(false)
        vm.clearSelection()
        assertEquals(setOf("a.jpg", "b.jpg"), names(vm).toSet())
        assertEquals(0, vm.state.value.autoRefreshCount)
    }

    @Test
    fun `a folder is read as a whole, so its refresh does not wait for the top`() = runTest {
        nas.put(dec, byteArrayOf(1))
        val vm = vm()
        vm.open("/photo/Phone/Camera/2026/12")
        vm.onPlace(false)
        nas.put("/photo/Phone/Camera/2026/12/b.jpg", byteArrayOf(1))
        vm.refresh()
        assertEquals(setOf("a.jpg", "b.jpg"), names(vm).toSet())
    }
}
