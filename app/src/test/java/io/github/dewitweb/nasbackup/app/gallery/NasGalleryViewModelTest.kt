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
        },
        onRestoreFailed = { restoreErrors += it },
    )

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
        assertEquals(NasRestoreRequest(started = 1), vm.state.value.restore)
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
        assertEquals(2, vm.state.value.restore.started)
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
        assertEquals(1, vm.state.value.restore.started)
    }
}
