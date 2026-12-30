// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.source.ExcludedPhoto
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import java.io.IOException

class ExclusionsViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val rules = MutableStateFlow(MediaExclusions())
    private val damaged = MutableStateFlow(0)
    private val folderCalls = mutableListOf<Pair<String, Boolean>>()
    private val appCalls = mutableListOf<Pair<String, Boolean>>()
    private val includeCalls = mutableListOf<Set<String>>()
    private var removeCalls = 0
    private var failChanges = false

    private val phone = listOf(
        file(1, "DCIM/Camera/a.jpg"),
        file(2, "DCIM/Camera/b.jpg"),
        file(3, "DCIM/Camera/Sub/c.jpg"),
        file(4, "Pictures/Screenshots/s.png"),
    )

    private fun TestScope.vm(
        scan: suspend () -> List<ScannedFile> = { phone },
        exclusions: Flow<MediaExclusions> = rules,
    ): ExclusionsViewModel {
        val model = ExclusionsViewModel(
            scan = scan,
            exclusions = exclusions,
            damaged = damaged,
            setFolderExcluded = { path, excluded ->
                if (failChanges) throw IOException("disk full")
                folderCalls += path to excluded
            },
            setAppExcluded = { name, excluded ->
                if (failChanges) throw IOException("disk full")
                appCalls += name to excluded
            },
            includePhotos = { keys -> includeCalls += keys },
            removeDamaged = { removeCalls++ },
            computeDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect {} }
        return model
    }

    private fun TestScope.scanned(model: ExclusionsViewModel): ExclusionsState {
        model.refresh()
        return model.state.value
    }

    @Test
    fun `lists apps and folders with the counts of the scan`() = runTest {
        val model = vm()
        val state = scanned(model)

        assertEquals(PhoneScanState.READY, state.scan)
        assertEquals(listOf("Camera" to 3, "Screenshots" to 1), state.apps.map { it.name to it.count })
        assertEquals(
            listOf("DCIM/Camera" to 3, "DCIM/Camera/Sub" to 1, "Pictures/Screenshots" to 1),
            state.folders.map { it.path to it.count },
        )
    }

    @Test
    fun `a folder count includes the files of its subfolders at any depth`() = runTest {
        val model = vm(scan = { listOf(file(1, "DCIM/Camera/a.jpg"), file(2, "DCIM/Camera/Sub/Deep/b.jpg"), file(3, "DCIM/Other/c.jpg")) })
        val state = scanned(model)

        assertEquals(
            listOf("DCIM/Camera" to 2, "DCIM/Camera/Sub/Deep" to 1, "DCIM/Other" to 1),
            state.folders.map { it.path to it.count },
        )
    }

    @Test
    fun `a folder rule in another case excludes the folder and its subfolders`() = runTest {
        rules.value = MediaExclusions(folders = setOf("dcim/camera"))
        val model = vm()
        val state = scanned(model)

        val parent = state.folders.first { it.path == "DCIM/Camera" }
        assertTrue(parent.excluded)
        assertEquals(3, parent.count)
        assertEquals("DCIM/Camera", state.folders.first { it.path == "DCIM/Camera/Sub" }.through)
    }

    @Test
    fun `a folder rule of the real store, stored in lower case, excludes the folder in any case`() = TestScope(UnconfinedTestDispatcher()).runTest {
        val store = ExclusionStore(PreferenceDataStoreFactory.create(scope = backgroundScope) { tmp.root.resolve("s.preferences_pb") })
        store.setFolderExcluded("dcim/camera", true)
        val model = vm(exclusions = flowOf(store.exclusions.first()))
        val state = scanned(model)

        assertTrue(state.folders.first { it.path == "DCIM/Camera" }.excluded)
        assertEquals(3, state.folders.first { it.path == "DCIM/Camera" }.count)
        assertTrue(state.folders.first { it.path == "DCIM/Camera/Sub" }.excluded)
        assertFalse(state.folders.first { it.path == "Pictures/Screenshots" }.excluded)
    }

    @Test
    fun `a subfolder of an excluded folder is excluded through that folder`() = runTest {
        rules.value = MediaExclusions(folders = setOf("DCIM/Camera"))
        val model = vm()
        val state = scanned(model)

        val parent = state.folders.first { it.path == "DCIM/Camera" }
        assertTrue(parent.excluded)
        assertNull(parent.through)
        val sub = state.folders.first { it.path == "DCIM/Camera/Sub" }
        assertTrue(sub.excluded)
        assertEquals("DCIM/Camera", sub.through)
        assertFalse(state.folders.first { it.path == "Pictures/Screenshots" }.excluded)
    }

    @Test
    fun `excluded folders and apps not on the phone are listed without a count when there is no scan`() = runTest {
        rules.value = MediaExclusions(folders = setOf("Old/Gone"), apps = setOf("WhatsApp"))
        val model = vm(scan = { throw SecurityException("no access") })
        val state = scanned(model)

        assertEquals(PhoneScanState.NO_PERMISSION, state.scan)
        assertEquals(listOf("Old/Gone"), state.folders.map { it.path })
        assertNull(state.folders.single().count)
        assertTrue(state.folders.single().excluded)
        assertEquals(listOf("WhatsApp"), state.apps.map { it.name })
        assertNull(state.apps.single().count)
    }

    @Test
    fun `before the first scan the state is waiting`() = runTest {
        val model = vm()
        assertEquals(PhoneScanState.WAITING, model.state.value.scan)
    }

    @Test
    fun `switches call the store with the new value`() = runTest {
        val model = vm()
        scanned(model)

        model.setApp("Camera", true)
        model.setFolder("DCIM/Camera", false)

        assertEquals(listOf("Camera" to true), appCalls)
        assertEquals(listOf("DCIM/Camera" to false), folderCalls)
    }

    @Test
    fun `include one photo and include all again end single exclusions only`() = runTest {
        val first = ExcludedPhoto("${MediaStoreScanner.SOURCE}:1", "DCIM/Camera/a.jpg", 1, 1, 1)
        val second = ExcludedPhoto("${MediaStoreScanner.SOURCE}:2", "Pictures/b.jpg", 1, 1, 1)
        rules.value = MediaExclusions(photos = setOf(first, second))
        val model = vm()
        val state = scanned(model)

        assertEquals(2, state.photos.size)
        assertEquals("a.jpg", state.photos.first { it.key == first.key }.name)
        assertEquals("DCIM/Camera", state.photos.first { it.key == first.key }.folder)

        model.includePhoto(first.key)
        assertEquals(listOf(setOf(first.key)), includeCalls)

        model.includeAllPhotos()
        assertEquals(listOf(setOf(first.key), setOf(first.key, second.key)), includeCalls)
    }

    @Test
    fun `damaged exclusions are counted and can be removed`() = runTest {
        damaged.value = 2
        val model = vm()
        val state = scanned(model)

        assertEquals(2, state.damaged)
        model.removeDamagedExclusions()
        assertEquals(1, removeCalls)
    }

    @Test
    fun `unreadable exclusions show no rows and say so`() = runTest {
        val broken = flow<MediaExclusions> { throw IOException("cannot read") }
        val model = vm(exclusions = broken)
        val state = scanned(model)

        assertTrue(state.unreadable)
        assertTrue(state.apps.isEmpty())
        assertTrue(state.folders.isEmpty())
        assertTrue(state.photos.isEmpty())
    }

    @Test
    fun `a failed change sends one notice and the stored value stays`() = runTest {
        rules.value = MediaExclusions()
        val model = vm()
        scanned(model)
        val notices = mutableListOf<ExclusionsNotice>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.changeNotices.collect { notices += it } }

        failChanges = true
        model.setFolder("DCIM/Camera", true)

        assertEquals(listOf<ExclusionsNotice>(ExclusionsNotice.ChangeFailed), notices)
        assertFalse(model.state.value.folders.first { it.path == "DCIM/Camera" }.excluded)
    }

    @Test
    fun `without permission the rules stay visible and can be changed`() = runTest {
        rules.value = MediaExclusions(apps = setOf("Camera"))
        val model = vm(scan = { throw SecurityException("no access") })
        val state = scanned(model)

        assertEquals(PhoneScanState.NO_PERMISSION, state.scan)
        assertFalse(state.unreadable)
        assertEquals(listOf("Camera"), state.apps.filter { it.excluded }.map { it.name })
        model.setApp("Camera", false)
        assertEquals(listOf("Camera" to false), appCalls)
    }

    private fun file(id: Long, path: String) = ScannedFile(
        key = "${MediaStoreScanner.SOURCE}:$id", source = MediaStoreScanner.SOURCE, uri = "content://media/$id",
        name = path.substringAfterLast('/'), relativePath = path, size = 1, modifiedAt = 1, capturedAt = 1,
    )

    @Test
    fun `regression - a folder hidden by an app rule tells so, also when only a part of it is hidden`() = runTest {
        rules.value = MediaExclusions(apps = setOf("camera", "Pictures"))
        val state = scanned(vm(scan = { phone + file(5, "Pictures/p.jpg") }))

        fun row(path: String) = state.folders.first { it.path == path }.let { it.excluded to it.through }
        assertEquals(true to "Camera", row("DCIM/Camera"))
        assertEquals(true to "Camera", row("DCIM/Camera/Sub"))
        assertEquals(false to "Pictures", row("Pictures"))
        assertEquals(false to null, row("Pictures/Screenshots"))
    }

    @Test
    fun `regression - a single excluded photo shows the folder or app that also excludes it`() = runTest {
        rules.value = MediaExclusions(folders = setOf("pictures"), apps = setOf("camera"), photos = phone.map(ExcludedPhoto::of).toSet())
        val state = scanned(vm())
        assertEquals(setOf("a.jpg" to "Camera", "b.jpg" to "Camera", "c.jpg" to "Camera", "s.png" to "Pictures"), state.photos.map { it.name to it.through }.toSet())

        rules.value = MediaExclusions(photos = rules.value.photos)
        assertEquals(setOf(null), scanned(vm()).photos.map { it.through }.toSet())
    }

    @Test
    fun `regression - a folder hidden by several excluded apps names each of them once`() = runTest {
        rules.value = MediaExclusions(apps = setOf("whatsapp", "camera"))
        val files = listOf(file(1, "DCIM/WhatsApp/w.jpg"), file(2, "DCIM/Camera/a.jpg"), file(3, "DCIM/camera/b.jpg"), file(4, "DCIM/x.jpg"))
        val folder = scanned(vm(scan = { files })).folders.first { it.path == "DCIM" }
        assertEquals(false to "Camera, WhatsApp", folder.excluded to folder.through)
    }
}
