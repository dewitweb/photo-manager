// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.fetch.SourceFetchResult
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NasThumbnailFetcherTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val nas = FakeNas()
    private val settings = NasSettings(addresses = listOf(NasAddress("nas")), username = "u", password = "p")
    private val photo = NasThumbnail("/p/a.jpg", size = 1, modifiedAtMillis = 0, kind = MediaKind.IMAGE)

    @Test
    fun `uses the Synology thumbnail and serves it from the phone cache the next time`() = runTest {
        nas.put("/p/a.jpg", byteArrayOf(1))
        nas.put("/p/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(9, 8))
        val provider = NasSessionProvider({ settings }, backgroundScope, { { nas.connect() } }, StandardTestDispatcher(testScheduler))
        val cache = ThumbnailCache(tmp.newFolder())

        val first = NasThumbnailFetcher(provider, cache, photo).fetch() as SourceFetchResult
        assertArrayEquals(byteArrayOf(9, 8), java.io.File(first.source.file().toString()).readBytes())

        nas.files.clear()
        val second = NasThumbnailFetcher(provider, cache, photo).fetch() as SourceFetchResult
        assertArrayEquals(byteArrayOf(9, 8), java.io.File(second.source.file().toString()).readBytes())
        assertEquals(1, nas.connects)
    }

    @Test
    fun `downloads a full NAS photo once for the viewer`() = runTest {
        nas.put("/p/a.jpg", byteArrayOf(1, 2, 3))
        val provider = NasSessionProvider({ settings }, backgroundScope, { { nas.connect() } }, StandardTestDispatcher(testScheduler))
        val cache = ThumbnailCache(tmp.newFolder())
        val image = NasImage("/p/a.jpg", 3, 0)
        val store = NasImageStore(provider, cache)

        val first = NasImageFetcher(store, image).fetch() as SourceFetchResult
        assertArrayEquals(byteArrayOf(1, 2, 3), java.io.File(first.source.file().toString()).readBytes())
        nas.files.clear()
        val second = NasImageFetcher(store, image).fetch() as SourceFetchResult
        assertArrayEquals(byteArrayOf(1, 2, 3), java.io.File(second.source.file().toString()).readBytes())
    }
}
