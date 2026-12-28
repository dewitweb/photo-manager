// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.core.media.NasBrowser
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
        browse = { path -> failure?.let { throw it } ?: nas.connect().use { NasBrowser().list(it, path) } },
        continuous = { continuous },
        walk = { walker -> failure?.let { throw it } ?: nas.connect().use { walker.next(it, minMedia = 1) } },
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
    )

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
}
