// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.dewitweb.nasbackup.app.dbbackup.ConfigGroup
import io.github.dewitweb.nasbackup.app.dbbackup.ConfigRestore
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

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
    fun `screen capture choice defaults to blocked on upgrade and survives saves and restores`() = scope.runTest {
        store.edit { it[stringPreferencesKey("username")] = "existing" }
        assertTrue(repo().blockScreenCapture.first())
        repo().setBlockScreenCapture(false)
        repo().save(settings)
        val saved = ConfigRestore.snapshotOf(settings, AppLanguage.EN, false)
        repo().applyConfig(saved, ConfigGroup.entries.toSet(), repo().versioned.first().generation)
        assertFalse(repo().blockScreenCapture.first())
        repo().setBlockScreenCapture(true)
        assertTrue(repo().blockScreenCapture.first())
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
    fun `the shared folder is empty for an existing installation and is stored trimmed`() = scope.runTest {
        store.edit { it[stringPreferencesKey("photo_base_dir")] = "/photo/Telefoon" }
        assertEquals("", repo().current().sharedDir)
        repo().save(settings.copy(sharedDir = " /photos "))
        assertEquals("/photos", repo().current().sharedDir)
        repo().update { it.copy(nasContinuous = false) }
        assertEquals("/photos", repo().current().sharedDir)
    }

    @Test
    fun `restored settings with overlapping folders are reported as a problem`() = scope.runTest {
        val repo = repo()
        repo.save(settings.copy(sharedDir = "/photos"))
        assertEquals(emptyList<NasSettings.Problem>(), repo.current().problems())
        val saved = ConfigRestore.snapshotOf(settings.copy(sharedDir = "/photo"), AppLanguage.EN, false)
        repo.applyConfig(saved, setOf(ConfigGroup.TARGETS), repo.versioned.first().generation)
        assertEquals("/photo", repo.current().sharedDir)
        assertEquals(listOf(NasSettings.Problem.SHARED_DIR_OVERLAP), repo.current().problems())
        assertFalse(repo.current().canShare())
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

    @Test
    fun `settings backup is on by default, can be turned off apart from the database backup and has its own status`() = scope.runTest {
        assertTrue(repo().current().configBackupEnabled)
        repo().save(NasSettings(configBackupEnabled = false))
        assertFalse(repo().current().configBackupEnabled)
        assertTrue(repo().current().dbBackupEnabled)
        repo().recordConfigBackupSuccess(7)
        assertEquals(DbBackupStatus(7, null, null), repo().configBackupStatus.first())
        assertEquals(DbBackupStatus(), repo().dbBackupStatus.first())
    }

    @Test
    fun `restoring settings of the same account keeps password, host key and runtime data`() = scope.runTest {
        val repo = repo()
        repo.save(settings)
        repo.recordDbBackupSuccess(9)
        repo.addRestoreDecided("a")
        val saved = ConfigRestore.snapshotOf(settings.copy(wifiOnly = true, nasContinuous = false), AppLanguage.EN, false)
        repo.applyConfig(saved, ConfigGroup.entries.toSet(), repo.versioned.first().generation)
        val now = repo.current()
        assertEquals("hunter2", now.password)
        assertEquals("SHA256:abc", now.hostKeyFingerprint)
        assertTrue(now.wifiOnly)
        assertFalse(now.nasContinuous)
        assertEquals(settings.folders.map { it.treeUri }, now.folders.map { it.treeUri })
        assertEquals(DbBackupStatus(9, null, null), repo.dbBackupStatus.first())
        assertEquals(setOf("a"), repo.restoreDecided.first())
        assertEquals(AppLanguage.EN, repo.pendingLanguage())
        assertFalse(repo.dailyUpdateCheck())
    }

    @Test
    fun `restoring another address or username removes password and host key in the same step`() = scope.runTest {
        val repo = repo()
        repo.save(settings)
        val saved = ConfigRestore.snapshotOf(settings.copy(username = "other", photoBaseDir = "/photo/Other"), AppLanguage.NL, true)
        repo.applyConfig(saved, setOf(ConfigGroup.CONNECTION), repo.versioned.first().generation)
        val now = repo.current()
        assertEquals("other", now.username)
        assertEquals("", now.password)
        assertEquals(null, now.hostKeyFingerprint)
        assertEquals("/photo/Telefoon", now.photoBaseDir)

        repo.save(settings)
        val moved = ConfigRestore.snapshotOf(settings.copy(addresses = listOf(NasAddress("other.example.org"))), AppLanguage.NL, true)
        repo.applyConfig(moved, setOf(ConfigGroup.CONNECTION), repo.versioned.first().generation)
        assertEquals("", repo.current().password)
        assertEquals(null, repo.current().hostKeyFingerprint)
    }

    @Test
    fun `a restore or save based on settings changed meanwhile changes nothing`() = scope.runTest {
        val repo = repo()
        repo.save(settings)
        val stale = repo.versioned.first().generation
        repo.save(settings.copy(wifiOnly = true))
        val saved = ConfigRestore.snapshotOf(settings.copy(username = "other"), AppLanguage.EN, false)
        assertTrue(runCatching { repo.applyConfig(saved, ConfigGroup.entries.toSet(), stale) }.exceptionOrNull() is SettingsConflictException)
        assertTrue(runCatching { repo.save(settings, stale) }.exceptionOrNull() is SettingsConflictException)
        val now = repo.current()
        assertEquals("user", now.username)
        assertEquals("hunter2", now.password)
        assertTrue(now.wifiOnly)
        assertEquals(null, repo.pendingLanguage())
        assertTrue(repo.dailyUpdateCheck())
    }

    @Test
    fun `restored folder names unlink this phone's folders and wait for a folder`() = scope.runTest {
        val repo = repo()
        repo.save(settings)
        val saved = ConfigRestore.snapshotOf(settings.copy(folders = listOf(BackupFolder("x", "Camera"))), AppLanguage.NL, true)
        repo.applyConfig(saved, setOf(ConfigGroup.FOLDERS), repo.versioned.first().generation)
        assertEquals(emptyList<BackupFolder>(), repo().current().folders)
        assertEquals(listOf("Camera"), repo().current().pendingFolders)
        assertEquals(listOf("Camera"), ConfigRestore.snapshotOf(repo().current(), AppLanguage.NL, true).folderNames)
    }

    @Test
    fun `a restored language stays pending until it is stored and a failure is reported`() = scope.runTest {
        val repo = repo()
        val saved = ConfigRestore.snapshotOf(NasSettings(), AppLanguage.EN, true)
        repo.applyConfig(saved, setOf(ConfigGroup.LANGUAGE), repo.versioned.first().generation)
        assertTrue(runCatching { repo.replayPendingLanguage { false } }.exceptionOrNull() is IOException)
        assertEquals(AppLanguage.EN, repo().pendingLanguage())
        val stored = mutableListOf<AppLanguage>()
        assertEquals(AppLanguage.EN, repo().replayPendingLanguage { stored += it; true })
        assertEquals(listOf(AppLanguage.EN), stored)
        assertEquals(null, repo().pendingLanguage())
        assertEquals(null, repo().replayPendingLanguage { error("nothing pending") })
    }

    /** A key that can be made busy, fail for a few calls, or be replaced (a lost key). */
    private inner class SwitchableKey {
        var current: SecretKey = key
        var available = true
        var failingCalls = 0
        val cipher = SecretCipher {
            if (failingCalls > 0) {
                failingCalls--
                throw GeneralSecurityException("Keystore hiccup")
            }
            if (!available) throw GeneralSecurityException("Keystore busy")
            current
        }
    }

    private suspend fun storedPassword(): String? = store.data.first()[stringPreferencesKey("password_encrypted")]

    @Test
    fun `regression - a password that fails to decrypt once during an update is kept`() = scope.runTest {
        val keystore = SwitchableKey()
        repo(keystore.cipher).save(settings)
        keystore.failingCalls = 1
        repo(keystore.cipher).update { it.copy(wifiOnly = true) }
        assertEquals("hunter2", repo(keystore.cipher).current().password)
    }

    @Test
    fun `regression - a password that fails to decrypt once during a restore is kept`() = scope.runTest {
        val keystore = SwitchableKey()
        val repo = repo(keystore.cipher)
        repo.save(settings)
        val generation = repo.versioned.first().generation
        keystore.failingCalls = 1
        val saved = ConfigRestore.snapshotOf(settings.copy(wifiOnly = true), AppLanguage.EN, false)
        repo.applyConfig(saved, ConfigGroup.entries.toSet(), generation)
        assertEquals("hunter2", repo.current().password)
    }

    @Test
    fun `regression - a password that cannot be decrypted for a moment survives a save of other settings`() = scope.runTest {
        val keystore = SwitchableKey()
        repo(keystore.cipher).save(settings)
        keystore.available = false
        repo(keystore.cipher).update { it.copy(wifiOnly = true) }
        keystore.available = true
        assertEquals("hunter2", repo(keystore.cipher).current().password)
        assertTrue(repo(keystore.cipher).current().wifiOnly)
    }

    @Test
    fun `a readable password that the user cleared is removed`() = scope.runTest {
        val keystore = SwitchableKey()
        repo(keystore.cipher).save(settings)
        repo(keystore.cipher).save(settings.copy(password = ""))
        assertNull(storedPassword())
        assertEquals("", repo(keystore.cipher).current().password)
    }

    @Test
    fun `regression - an unreadable password is removed when the NAS username changes`() = scope.runTest {
        val keystore = SwitchableKey()
        repo(keystore.cipher).save(settings)
        keystore.available = false
        val loaded = repo(keystore.cipher).current()
        repo(keystore.cipher).save(loaded.copy(username = "other"))
        keystore.available = true
        assertNull(storedPassword())
    }

    @Test
    fun `regression - an unreadable password is removed when the NAS port changes`() = scope.runTest {
        val keystore = SwitchableKey()
        repo(keystore.cipher).save(settings)
        keystore.available = false
        val loaded = repo(keystore.cipher).current()
        repo(keystore.cipher).save(loaded.copy(addresses = listOf(NasAddress("192.168.1.10", 2223), settings.addresses[1])))
        keystore.available = true
        assertNull(storedPassword())
    }

    @Test
    fun `regression - an unreadable password is removed when the NAS host changes`() = scope.runTest {
        val keystore = SwitchableKey()
        repo(keystore.cipher).save(settings)
        keystore.available = false
        val loaded = repo(keystore.cipher).current()
        repo(keystore.cipher).save(loaded.copy(addresses = listOf(NasAddress("192.168.1.99"), settings.addresses[1])))
        keystore.available = true
        assertNull(storedPassword())
    }

    @Test
    fun `regression - an unreadable password is kept when the same NAS addresses are listed in another order`() = scope.runTest {
        val keystore = SwitchableKey()
        repo(keystore.cipher).save(settings)
        keystore.available = false
        val loaded = repo(keystore.cipher).current()
        repo(keystore.cipher).save(loaded.copy(addresses = settings.addresses.reversed()))
        keystore.available = true
        assertEquals("hunter2", repo(keystore.cipher).current().password)
    }

    @Test
    fun `regression - an unreadable password is replaced by a password entered now`() = scope.runTest {
        val keystore = SwitchableKey()
        repo(keystore.cipher).save(settings)
        keystore.current = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo(keystore.cipher).save(settings.copy(password = "new secret"))
        assertEquals("new secret", repo(keystore.cipher).current().password)
    }

    @Test
    fun `the layout of the shared folder is per day by default, is kept and an unknown stored value is the default`() = scope.runTest {
        assertEquals(ShareLayout.PER_DAY, repo().current().shareLayout)
        repo().save(settings.copy(sharedDir = "/photos", shareLayout = ShareLayout.PER_MONTH))
        assertEquals(ShareLayout.PER_MONTH, repo().current().shareLayout)
        repo().update { it.copy(nasContinuous = false) }
        assertEquals(ShareLayout.PER_MONTH, repo().current().shareLayout)
        store.edit { it[stringPreferencesKey("share_layout")] = "PER_WEEK" }
        assertEquals(ShareLayout.PER_DAY, repo().current().shareLayout)
        assertEquals("/photos", repo().current().sharedDir)
    }

    @Test
    fun `restoring the NAS folders takes over the layout of the shared folder`() = scope.runTest {
        val repo = repo()
        repo.save(settings)
        val saved = ConfigRestore.snapshotOf(settings.copy(sharedDir = "/photos", shareLayout = ShareLayout.PER_MONTH), AppLanguage.EN, false)
        repo.applyConfig(saved, setOf(ConfigGroup.TARGETS), repo.versioned.first().generation)
        assertEquals(ShareLayout.PER_MONTH, repo.current().shareLayout)
    }
}
