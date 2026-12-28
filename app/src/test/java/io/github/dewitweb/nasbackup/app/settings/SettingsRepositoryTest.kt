// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val file: File by lazy { tmp.newFolder().resolve("settings.preferences_pb") }
    private val store by lazy { PreferenceDataStoreFactory.create(scope = scope.backgroundScope) { file } }

    /** A fresh repository on the same store, as after an app restart. */
    private fun repo(cipher: SecretCipher = SecretCipher { key }) = SettingsRepository(store, cipher)

    private val settings = NasSettings(
        addresses = listOf(NasAddress("192.168.1.10"), NasAddress("nas.example.org", 2222)),
        username = "user",
        password = "hunter2",
        hostKeyFingerprint = "SHA256:abc",
        photoBaseDir = "/photo/Telefoon",
        photoFolderPerApp = false,
        folderBaseDir = "/homes/user/Telefoon",
        wifiOnly = false,
        chargingOnly = true,
        includeVideos = false,
        nasContinuous = true,
        phoneByFolder = true,
        folderSortDescending = true,
        phoneSwipeDelete = PhoneDeleteMode.PHONE_AND_NAS,
        dbBackupEnabled = false,
        folders = listOf(
            BackupFolder("content://com.android.externalstorage.documents/tree/primary%3ADownload", "Download"),
            BackupFolder("content://com.android.externalstorage.documents/tree/primary%3AWhatsApp", "Whats\tApp"),
        ),
    )

    @Test
    fun `defaults when nothing is stored`() = scope.runTest {
        assertEquals(NasSettings(), repo().current())
    }

    @Test
    fun `database backup is on by default and its status and restore choices are kept`() = scope.runTest {
        assertTrue(repo().current().dbBackupEnabled)
        repo().recordDbBackupFailure(5, "timeout")
        assertEquals(DbBackupStatus(null, 5, "timeout"), repo().dbBackupStatus.first())
        repo().recordDbBackupSuccess(9)
        assertEquals(DbBackupStatus(9, null, null), repo().dbBackupStatus.first())
        repo().addRestoreDecided("a")
        repo().addRestoreDecided("b")
        assertEquals(setOf("a", "b"), repo().restoreDecided.first())
    }

    @Test
    fun `saves and loads all fields`() = scope.runTest {
        repo().save(settings)
        val expected = settings.copy(folders = listOf(settings.folders[0], settings.folders[1].copy(name = "Whats App")))
        assertEquals(expected, repo().current())
    }

    @Test
    fun `the ask swipe delete mode survives a restart`() = scope.runTest {
        repo().save(settings.copy(phoneSwipeDelete = PhoneDeleteMode.ASK))
        assertEquals(PhoneDeleteMode.ASK, repo().current().phoneSwipeDelete)
    }

    @Test
    fun `password is not stored in plain text`() = scope.runTest {
        val repo = repo()
        repo.save(settings)
        repo.settings.first()
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("hunter2"))
    }

    @Test
    fun `regression - undecryptable password is treated as missing instead of crashing`() = scope.runTest {
        repo().save(settings)
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val loaded = repo(SecretCipher { otherKey }).current()
        assertEquals("", loaded.password)
        assertEquals("user", loaded.username)
    }

    @Test
    fun `regression - the choice to continue without Media beheren is remembered across restarts`() = scope.runTest {
        assertFalse(repo().manageMediaDeclined.first())
        repo().setManageMediaDeclined(true)
        repo().save(settings)
        assertTrue(repo().manageMediaDeclined.first())
    }

    @Test
    fun `regression - the dismissed restore result is remembered across restarts`() = scope.runTest {
        assertEquals(Long.MIN_VALUE, repo().restoreResultDismissedAt.first())
        repo().setRestoreResultDismissedAt(42)
        repo().save(settings)
        assertEquals(42L, repo().restoreResultDismissedAt.first())
    }

    @Test
    fun `regression - an existing installation must accept the risk warning once and the acceptance survives restarts`() = scope.runTest {
        repo().save(settings)
        assertFalse(repo().riskAccepted.first())
        repo().acceptRisk()
        repo().save(settings.copy(wifiOnly = true))
        assertTrue(repo().riskAccepted.first())
    }

    @Test
    fun `an acceptance of an older warning version does not count`() = scope.runTest {
        store.edit { it[intPreferencesKey("risk_accepted_version")] = RISK_CONSENT_VERSION - 1 }
        assertFalse(repo().riskAccepted.first())
    }

    @Test
    fun `update changes only the given fields and clearing the host key removes it`() = scope.runTest {
        val repo = repo()
        repo.save(settings)
        val clean = settings.copy(folders = settings.folders.take(1))
        repo.save(clean)
        repo.update { it.copy(hostKeyFingerprint = null, wifiOnly = true) }
        assertEquals(clean.copy(hostKeyFingerprint = null, wifiOnly = true), repo.current())
    }
}
