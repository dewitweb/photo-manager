// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.Move
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.dbbackup.ConfigGroup
import io.github.dewitweb.nasbackup.app.dbbackup.ConfigRestore
import io.github.dewitweb.nasbackup.app.source.ExcludedPhoto
import io.github.dewitweb.nasbackup.app.source.ExclusionCarrier
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator

@OptIn(ExperimentalCoroutinesApi::class)
class ExclusionStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = TestScope(UnconfinedTestDispatcher())
    private val store by lazy { PreferenceDataStoreFactory.create(scope = scope.backgroundScope) { tmp.root.resolve("s.preferences_pb") } }
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val exclusions by lazy { ExclusionStore(store) }

    private fun photo(id: Int, path: String = "DCIM/Camera/IMG_$id.jpg") =
        ScannedFile("media:$id", "media", "content://$id", path.substringAfterLast('/'), path, 10L + id, 20, 30)

    private fun row(file: ScannedFile) =
        BackupFileEntity(file.key, file.source, file.uri, file.name, file.relativePath, file.size, file.modifiedAt, file.capturedAt)

    private suspend fun now() = ExclusionStore(store).exclusions.first()

    @Test
    fun `folders, apps and photos can be excluded and included again`() = scope.runTest {
        assertEquals(MediaExclusions(), now())
        exclusions.setFolderExcluded("/DCIM/Camera/", true)
        exclusions.setAppExcluded("WhatsApp", true)
        val tab = photo(2, "Pictures/a\tb\nc.jpg")
        exclusions.excludePhotos(listOf(photo(1), tab))
        assertEquals(
            MediaExclusions(setOf("DCIM/Camera"), setOf("WhatsApp"), setOf(ExcludedPhoto.of(photo(1)), ExcludedPhoto.of(tab))), now(),
        )

        exclusions.setFolderExcluded("dcim/camera", false)
        exclusions.setAppExcluded("whatsapp", false)
        exclusions.includePhotos(setOf("media:1", "media:2"))
        assertEquals(MediaExclusions(), now())
    }

    @Test
    fun `excluding a photo again replaces its old look`() = scope.runTest {
        exclusions.excludePhotos(listOf(photo(1)))
        exclusions.excludePhotos(listOf(photo(1, "Pictures/new.jpg")))
        assertEquals(setOf(ExcludedPhoto.of(photo(1, "Pictures/new.jpg"))), now().photos)
    }

    @Test
    fun `saving, updating and restoring settings keep the exclusions and a settings backup never has them`() = scope.runTest {
        exclusions.setFolderExcluded("DCIM/Secret", true)
        exclusions.excludePhotos(listOf(photo(77)))
        val before = now()
        val repo = SettingsRepository(store, SecretCipher { key })
        repo.save(NasSettings(username = "user", password = "secret"))
        repo.update { it.copy(nasContinuous = true) }
        val saved = ConfigRestore.snapshotOf(repo.current(), AppLanguage.EN, false)
        repo.applyConfig(saved, ConfigGroup.entries.toSet(), repo.versioned.first().generation)

        assertEquals(before, now())
        assertFalse(saved.toString().contains("media:77"))
        assertFalse(saved.toString().contains("Secret"))
    }

    @Test
    fun `a store that cannot be read is an error, never no exclusion`() = scope.runTest {
        val broken = ExclusionStore(object : DataStore<Preferences> {
            override val data = flow<Preferences> { throw IOException("disk") }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("disk")
        })
        assertTrue(runCatching { broken.exclusions.first() }.exceptionOrNull() is IOException)
        assertFalse(ExclusionCarrier(broken, known = { emptyList() }).beforeScan(emptyList()) { true })
    }

    @Test
    fun `damaged entries leave the other rules active, keep out photos with a readable key and can be removed`() = scope.runTest {
        exclusions.setFolderExcluded("DCIM/Secret", true)
        exclusions.setAppExcluded("WhatsApp", true)
        exclusions.excludePhotos(listOf(photo(1)))
        val valid = now()
        assertEquals(0, exclusions.damaged.first())
        store.edit {
            val photos = stringSetPreferencesKey("exclusion_photos")
            // The key of the second may be cut off, the third has none.
            it[photos] = it[photos].orEmpty() + setOf("media:2\tx", "media:3", "\t1\t2\t3\tDCIM/a.jpg")
            val folders = stringSetPreferencesKey("exclusion_folders")
            it[folders] = it[folders].orEmpty() + " / "
        }

        assertEquals(valid.copy(damagedPhotos = setOf("media:2")), now())
        assertEquals(4, exclusions.damaged.first())
        assertTrue(ExclusionCarrier(exclusions, known = { emptyList() }).beforeScan(listOf(photo(1).copy(size = 99))) { true })
        assertEquals(setOf("media:2"), now().damagedPhotos)
        assertTrue(now().excludes(photo(2)))

        exclusions.removeDamaged()
        assertEquals(0, exclusions.damaged.first())
        assertEquals(valid.copy(photos = setOf(ExcludedPhoto.of(photo(1).copy(size = 99)))), now())
    }

    @Test
    fun `a photo with a damaged entry can be included or excluded again`() = scope.runTest {
        store.edit { it[stringSetPreferencesKey("exclusion_photos")] = setOf("media:1\tx", "media:2\tx") }
        exclusions.includePhotos(setOf("media:1"))
        exclusions.excludePhotos(listOf(photo(2)))
        assertEquals(MediaExclusions(photos = setOf(ExcludedPhoto.of(photo(2)))), now())
        assertEquals(0, exclusions.damaged.first())
    }

    @Test
    fun `a photo included again while a scan follows it stays included`() = scope.runTest {
        exclusions.excludePhotos(listOf(photo(1)))
        val old = now().photos.single()
        exclusions.includePhotos(setOf("media:1"))
        exclusions.replacePhotos(mapOf(old to old.copy(key = "media:9")))
        assertEquals(MediaExclusions(), now())
    }

    @Test
    fun `two photos that swapped their keys both stay excluded`() = scope.runTest {
        exclusions.excludePhotos(listOf(photo(1), photo(2)))
        val a = photo(1).copy(key = "media:2")
        val b = photo(2).copy(key = "media:1")
        assertTrue(ExclusionCarrier(exclusions, known = { listOf(row(photo(1)), row(photo(2))) }).beforeScan(listOf(a, b)) { true })
        assertEquals(setOf(ExcludedPhoto.of(a), ExcludedPhoto.of(b)), now().photos)
    }

    @Test
    fun `excludePhotos returns only the keys it added, so undo never takes back an earlier exclusion`() = scope.runTest {
        exclusions.excludePhotos(listOf(photo(1)))

        assertEquals(setOf("media:2"), exclusions.excludePhotos(listOf(photo(1), photo(2))))
        exclusions.includePhotos(setOf("media:2"))

        assertEquals(setOf(ExcludedPhoto.of(photo(1))), now().photos)
    }

    @Test
    fun `regression - moving a key while the password cannot be decrypted keeps the password`() = scope.runTest {
        SettingsRepository(store, SecretCipher { key }).save(NasSettings(listOf(NasAddress("nas")), "user", "secret"))
        val password = stringPreferencesKey("password_encrypted")
        val stored = store.data.first()[password]
        assertNotNull(stored)
        exclusions.excludePhotos(listOf(photo(1)))
        val broken = SettingsRepository(store, SecretCipher { throw GeneralSecurityException("keystore") })
        assertTrue(broken.current().passwordUnreadable)

        val moved = photo(1).copy(key = "media:9")
        ExclusionCarrier(exclusions, known = { listOf(row(photo(1))) }).beforeScan(listOf(moved)) { true }

        assertEquals(setOf(ExcludedPhoto.of(moved)), now().photos)
        assertEquals(stored, store.data.first()[password])
        assertEquals("secret", SettingsRepository(store, SecretCipher { key }).current().password)
    }

    @Test
    fun `an exclusion follows content found under a new key, also renamed, but not one of a reused key`() = scope.runTest {
        exclusions.excludePhotos(listOf(photo(1), photo(2)))
        val renamed = photo(1, "Pictures/renamed.jpg").copy(key = "media:9")
        // Key 2 was given to another photo before that one moved.
        val other = photo(2, "DCIM/Camera/other.jpg")
        val carrier = ExclusionCarrier(exclusions, known = { emptyList() })
        assertTrue(carrier.beforeMove(listOf(Move(row(photo(1)), row(renamed)), Move(row(other), row(other.copy(key = "media:8"))))))
        assertEquals(setOf(ExcludedPhoto.of(renamed), ExcludedPhoto.of(photo(2))), now().photos)
    }

    @Test
    fun `regression - exclusions for the screens are read again after a failure, with a pause between the reads`() = runTest {
        val rules = MediaExclusions(apps = setOf("Camera"))
        var reads = 0
        val source = flow {
            if (++reads <= 2) throw IOException("cannot read")
            emit(rules)
            awaitCancellation()
        }
        val seen = mutableListOf<MediaExclusions>()
        backgroundScope.launch { source.orNoneWhileUnreadable(retryMs = 1_000).collect { seen += it } }

        runCurrent()
        assertEquals(1 to listOf(MediaExclusions()), reads to seen)
        advanceTimeBy(999)
        runCurrent()
        assertEquals(1, reads)
        advanceTimeBy(1_002)
        runCurrent()
        assertEquals(3 to listOf(MediaExclusions(), rules), reads to seen)
    }
}
