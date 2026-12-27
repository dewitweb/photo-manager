// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = PreferenceDataStoreFactory.create(scope = scope.backgroundScope) { tmp.newFile("s.preferences_pb").also { it.delete() } }
        repository = SettingsRepository(store, SecretCipher { key })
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
}
