// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import io.github.dewitweb.nasbackup.app.dbbackup.ConfigGroup
import io.github.dewitweb.nasbackup.app.dbbackup.ConfigRestore
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private lateinit var repository: SettingsRepository
    private val tested = mutableListOf<NasSettings>()
    private val saved = mutableListOf<NasSettings>()
    private var nextResult: ConnectionTestResult = ConnectionTestResult.WrongPassword
    private var keyAvailable = true

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = PreferenceDataStoreFactory.create(scope = scope.backgroundScope) { tmp.newFile("s.preferences_pb").also { it.delete() } }
        repository = SettingsRepository(store, SecretCipher {
            if (!keyAvailable) throw GeneralSecurityException("Keystore busy")
            key
        })
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel() = SettingsViewModel(
        repository,
        testConnection = { tested += it; nextResult },
        onSaved = { saved += it },
        io = dispatcher,
    )

    /** DataStore writes on a real IO thread, so wait for the view model to report completion. */
    private suspend fun SettingsViewModel.awaitSaved() = state.first { !it.dirty }

    private fun SettingsViewModel.fillComplete() = edit {
        it.copy(addresses = "192.168.1.10\nnas.example.org:2222", username = "user", password = "secret", photoBaseDir = "/photo/Phone")
    }

    @Test
    fun `loads stored settings into the form`() = scope.runTest {
        repository.save(NasSettings(addresses = listOf(NasAddress("nas.local")), username = "w", password = "p"))
        val vm = viewModel()
        vm.state.first { it.loaded }
        assertTrue(vm.state.value.loaded)
        assertEquals("nas.local", vm.state.value.form.addresses)
        assertEquals("p", vm.state.value.form.password)
    }

    @Test
    fun `regression - edits made while settings are loading are not overwritten`() = scope.runTest {
        repository.save(NasSettings(username = "stored"))
        val vm = viewModel()
        vm.edit { it.copy(username = "typed") }
        vm.state.first { it.loaded }
        assertEquals("typed", vm.state.value.form.username)
    }

    @Test
    fun `invalid addresses block saving and testing`() = scope.runTest {
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.fillComplete()
        vm.edit { it.copy(addresses = "192.168.1.10, not a host") }
        assertEquals(listOf("not a host"), vm.state.value.form.invalidAddresses)
        assertFalse(vm.state.value.canSave)
        assertFalse(vm.state.value.canTest)
        vm.save()
        vm.test()
        advanceUntilIdle()
        assertEquals(NasSettings(), repository.current())
        assertTrue(tested.isEmpty())
    }

    @Test
    fun `regression - saving the form keeps the gallery views chosen in the tabs`() = scope.runTest {
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.fillComplete()
        repository.update { it.copy(nasContinuous = true, phoneByFolder = true) }
        vm.save()
        vm.awaitSaved()

        assertTrue(repository.current().nasContinuous)
        assertTrue(repository.current().phoneByFolder)
    }

    @Test
    fun `saving complete settings persists them and schedules backups`() = scope.runTest {
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.fillComplete()
        vm.save()
        vm.awaitSaved()

        val stored = repository.current()
        assertEquals(listOf(NasAddress("192.168.1.10"), NasAddress("nas.example.org", 2222)), stored.addresses)
        assertEquals(listOf(stored), saved)
        assertFalse(vm.state.value.dirty)
    }

    @Test
    fun `the swipe mode stored without a NAS is kept when a NAS is set up`() = scope.runTest {
        repository.save(NasSettings(phoneSwipeDelete = PhoneDeleteMode.ASK))
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.fillComplete()
        vm.save()
        vm.awaitSaved()

        assertEquals(BackupTargetState.READY, repository.current().targetState)
        assertEquals(PhoneDeleteMode.ASK, repository.current().phoneSwipeDelete)
    }

    @Test
    fun `incomplete settings are saved but no backup is scheduled`() = scope.runTest {
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.edit { it.copy(username = "user") }
        vm.save()
        vm.awaitSaved()
        assertEquals("user", repository.current().username)
        assertTrue(saved.isEmpty())
        assertTrue(vm.state.value.problems.isNotEmpty())
    }

    @Test
    fun `confirming the host key pins it, saves and tests again`() = scope.runTest {
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.fillComplete()
        nextResult = ConnectionTestResult.UnknownHostKey(NasAddress("192.168.1.10"), "SHA256:abc")
        vm.test()
        advanceUntilIdle()
        assertEquals(nextResult, vm.state.value.testResult)

        nextResult = ConnectionTestResult.Ok(NasAddress("192.168.1.10"), emptyList())
        vm.confirmHostKey("SHA256:abc")
        vm.awaitSaved()
        vm.state.first { !it.testing && it.testResult != null }

        assertEquals("SHA256:abc", repository.current().hostKeyFingerprint)
        assertEquals("SHA256:abc", tested.last().hostKeyFingerprint)
        assertEquals(nextResult, vm.state.value.testResult)
    }

    @Test
    fun `editing clears an old test result and folders are not added twice`() = scope.runTest {
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.fillComplete()
        vm.test()
        advanceUntilIdle()
        vm.addFolder(BackupFolder("content://t/1", "Download"))
        vm.addFolder(BackupFolder("content://t/1", "Download"))
        assertNull(vm.state.value.testResult)
        assertEquals(1, vm.state.value.form.folders.size)
        vm.removeFolder(BackupFolder("content://t/1", "Download"))
        assertTrue(vm.state.value.form.folders.isEmpty())
    }

    @Test
    fun `an open form with edits does not overwrite restored settings and a clean form shows them`() = scope.runTest {
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.fillComplete()
        val restored = ConfigRestore.snapshotOf(NasSettings(username = "restored"), AppLanguage.NL, true)
        repository.applyConfig(restored, setOf(ConfigGroup.CONNECTION), repository.versioned.first().generation)
        vm.save()
        vm.state.first { it.conflict }
        assertEquals("restored", repository.current().username)
        assertTrue(saved.isEmpty())

        vm.reload()
        vm.state.first { !it.dirty && it.form.username == "restored" }
        repository.save(NasSettings(username = "elsewhere"))
        vm.state.first { it.form.username == "elsewhere" }
    }

    @Test
    fun `a restored folder name gets a folder on this phone`() = scope.runTest {
        repository.save(NasSettings(pendingFolders = listOf("Camera")))
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.mapFolder("Camera", BackupFolder("content://t/2", "DCIM"))
        assertEquals(listOf(BackupFolder("content://t/2", "Camera")), vm.state.value.form.folders)
        assertTrue(vm.state.value.form.pendingFolders.isEmpty())
        vm.save()
        vm.awaitSaved()
        assertEquals(listOf(BackupFolder("content://t/2", "Camera")), repository.current().folders)
        assertTrue(repository.current().pendingFolders.isEmpty())
    }

    @Test
    fun `a picked folder keeps its access until its form saves or closes, and is not saved without access`() = scope.runTest {
        val released = mutableListOf<String>()
        val lost = mutableSetOf<String>()
        val grants = FolderGrants(repository, release = { released += it }, held = { it !in lost })
        val store = ViewModelStore()
        val vm = SettingsViewModel(repository, { nextResult }, { saved += it }, dispatcher, grants)
        val closed = ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>) = SettingsViewModel(repository, { nextResult }, { }, dispatcher, grants) as T
        })[SettingsViewModel::class.java]
        vm.state.first { it.loaded }
        vm.takeFolder("content://t/kept") { }
        vm.addFolder(BackupFolder("content://t/kept", "Kept"))
        closed.takeFolder("content://t/closed") { }
        grants.releaseUnused()
        assertTrue(released.isEmpty())

        // Access gone, e.g. after the app was stopped: nothing is saved and the user is told.
        lost += "content://t/kept"
        vm.save()
        vm.state.first { it.folderAccessMissing == listOf("Kept") }
        assertTrue(repository.current().folders.isEmpty())
        lost.clear()
        vm.save()
        vm.awaitSaved()
        assertEquals(listOf(BackupFolder("content://t/kept", "Kept")), repository.current().folders)

        // The other form closes unsaved: only its folder's access is given back.
        store.clear()
        grants.releaseUnused()
        assertEquals(listOf("content://t/closed"), released)
        assertTrue(repository.pendingGrantReleases().isEmpty())
    }

    @Test
    fun `a folder picked and an edit made while saving stay, unsaved, and the next save stores them`() = scope.runTest {
        val a = "content://t/a"
        val b = "content://t/b"
        val released = mutableListOf<String>()
        val lost = mutableSetOf<String>()
        lateinit var vm: SettingsViewModel
        var pick: Job? = null
        val grants = FolderGrants(repository, release = { released += it }, held = { uri ->
            // While the save holds the lock: the user edits and picks another folder, which waits for the lock.
            if (pick == null) {
                vm.edit { it.copy(username = "late") }
                pick = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.takeFolder(b) { } }
            }
            uri !in lost
        })
        vm = SettingsViewModel(repository, { nextResult }, { saved += it }, dispatcher, grants)
        vm.state.first { it.loaded }
        vm.takeFolder(a) { }
        vm.addFolder(BackupFolder(a, "A"))
        val before = vm.state.value.generation
        vm.save()
        vm.state.first { it.generation != before }
        pick!!.join()
        assertTrue(vm.state.value.dirty)
        assertEquals("late", vm.state.value.form.username)
        assertEquals(listOf(BackupFolder(a, "A")), repository.current().folders)
        vm.addFolder(BackupFolder(b, "B"))
        grants.releaseUnused()
        assertTrue(released.isEmpty())

        // A failed save keeps every reservation.
        lost += b
        vm.save()
        vm.state.first { it.folderAccessMissing == listOf("B") }
        grants.releaseUnused()
        assertTrue(released.isEmpty())
        lost.clear()
        vm.save()
        vm.awaitSaved()
        assertEquals(listOf(BackupFolder(a, "A"), BackupFolder(b, "B")), repository.current().folders)
        assertEquals("late", repository.current().username)
        grants.releaseUnused()
        assertTrue(released.isEmpty())
        assertTrue(repository.pendingGrantReleases().isEmpty())
    }

    @Test
    fun `regression - a form loaded while the key is unavailable keeps the password when another setting is saved`() = scope.runTest {
        repository.save(NasSettings(addresses = listOf(NasAddress("nas.local")), username = "w", password = "p"))
        keyAvailable = false
        val vm = viewModel()
        vm.state.first { it.loaded }
        keyAvailable = true
        vm.edit { it.copy(wifiOnly = false) }
        vm.save()
        vm.awaitSaved()
        assertEquals("p", repository.current().password)
    }

    @Test
    fun `a form loaded while the key is unavailable removes the password when the user clears it and saves`() = scope.runTest {
        repository.save(NasSettings(addresses = listOf(NasAddress("nas.local")), username = "w", password = "p"))
        keyAvailable = false
        val vm = viewModel()
        vm.state.first { it.loaded }
        keyAvailable = true
        vm.edit { it.copy(password = "x") }
        vm.edit { it.copy(password = "") }
        vm.save()
        vm.awaitSaved()
        assertEquals("", repository.current().password)
    }

    @Test
    fun `a problem with the shared folder blocks saving and testing until it is solved`() = scope.runTest {
        // Restored settings can hold such a folder.
        repository.save(NasSettings(sharedDir = "/photo"))
        val stored = repository.current()
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.fillComplete()
        listOf("/photo" to NasSettings.Problem.SHARED_DIR_OVERLAP, "photos" to NasSettings.Problem.INVALID_SHARED_DIR).forEach { (dir, problem) ->
            vm.edit { it.copy(sharedDir = dir) }
            assertEquals(problem, vm.state.value.sharedDirProblem)
            assertFalse(vm.state.value.canSave)
            assertFalse(vm.state.value.canTest)
            vm.save()
            vm.test()
            vm.confirmHostKey("SHA256:abc")
            advanceUntilIdle()
        }
        assertEquals(stored, repository.current())
        assertTrue(vm.state.value.dirty)
        assertTrue(tested.isEmpty())

        vm.edit { it.copy(sharedDir = " /photos ", shareLayout = ShareLayout.PER_MONTH) }
        assertTrue(vm.state.value.canTest)
        vm.save()
        vm.awaitSaved()
        assertEquals("/photos", repository.current().sharedDir)
        assertEquals(ShareLayout.PER_MONTH, repository.current().shareLayout)
        assertEquals(1, saved.size)
    }

    @Test
    fun `a stored shared folder with a control character is kept and shown as a problem, and can be corrected`() = scope.runTest {
        repository.save(NasSettings(sharedDir = "/pho\ttos"))
        assertEquals("/pho\ttos", repository.current().sharedDir)
        // Fail safe: nothing counts as a backup or may be deleted while it is unclear what is shared.
        assertTrue(repository.current().mayBeShared("/photo/Phone/a.jpg"))
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.fillComplete()
        assertEquals(NasSettings.Problem.INVALID_SHARED_DIR, vm.state.value.sharedDirProblem)
        vm.edit { it.copy(sharedDir = "/photos") }
        vm.save()
        vm.awaitSaved()
        assertEquals("/photos", repository.current().sharedDir)
        assertEquals(1, saved.size)
    }

    @Test
    fun `an invalid shared folder blocks saving also without a NAS`() = scope.runTest {
        val vm = viewModel()
        vm.state.first { it.loaded }
        vm.edit { it.copy(sharedDir = "photos") }
        assertFalse(vm.state.value.canSave)
        vm.edit { it.copy(sharedDir = "") }
        assertTrue(vm.state.value.canSave)
    }
}
