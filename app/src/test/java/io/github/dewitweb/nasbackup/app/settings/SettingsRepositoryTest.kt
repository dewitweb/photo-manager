package io.github.dewitweb.nasbackup.app.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        username = "wouter",
        password = "hunter2",
        hostKeyFingerprint = "SHA256:abc",
        photoBaseDir = "/photo/Telefoon",
        folderBaseDir = "/homes/wouter/Telefoon",
        wifiOnly = false,
        chargingOnly = true,
        includeVideos = false,
    )

    @Test
    fun `defaults when nothing is stored`() = scope.runTest {
        assertEquals(NasSettings(), repo().current())
    }

    @Test
    fun `saves and loads all fields`() = scope.runTest {
        repo().save(settings)
        assertEquals(settings, repo().current())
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
        assertEquals("wouter", loaded.username)
    }

    @Test
    fun `update changes only the given fields and clearing the host key removes it`() = scope.runTest {
        val repo = repo()
        repo.save(settings)
        repo.update { it.copy(hostKeyFingerprint = null, wifiOnly = true) }
        assertEquals(settings.copy(hostKeyFingerprint = null, wifiOnly = true), repo.current())
    }
}
