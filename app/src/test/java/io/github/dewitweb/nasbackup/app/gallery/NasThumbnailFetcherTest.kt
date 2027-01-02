// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.fetch.SourceFetchResult
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.OldAndroidInputStream
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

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

    @After
    fun resetShadows() {
        ShadowMediaMetadataRetriever.reset()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `makes a thumbnail from a NAS photo without a Synology thumbnail and caches it`() = runTest {
        val original = jpeg(width = 1000, height = 800)
        nas.put("/p/a.jpg", original)
        val provider = NasSessionProvider({ settings }, backgroundScope, { { nas.connect() } }, StandardTestDispatcher(testScheduler))
        val cacheDir = tmp.newFolder()
        val cache = ThumbnailCache(cacheDir)
        val photoThumb = NasThumbnail("/p/a.jpg", size = 1, modifiedAtMillis = 0, kind = MediaKind.IMAGE)

        val first = NasThumbnailFetcher(provider, cache, photoThumb).fetch() as SourceFetchResult
        val decoded = BitmapFactory.decodeFile(first.source.file().toString())
        assertNotNull(decoded)
        assertTrue(maxOf(decoded.width, decoded.height) < 1000)
        assertTrue(java.io.File(first.source.file().toString()).length() < original.size)
        assertEquals(1, cacheDir.jpgs().size)

        nas.files.clear()
        val second = NasThumbnailFetcher(provider, cache, photoThumb).fetch() as SourceFetchResult
        assertArrayEquals(java.io.File(first.source.file().toString()).readBytes(), java.io.File(second.source.file().toString()).readBytes())
        assertEquals(1, nas.connects)
    }

    @Test
    fun `makes a thumbnail from a frame of a NAS video without a Synology thumbnail and caches it`() = runTest {
        nas.put("/v/clip.mp4", ByteArray(1234))
        ShadowMediaMetadataRetriever.addScaledFrame(videoSource(), FRAME_AT_US, SIZE_PX, SIZE_PX, frame(width = 320, height = 180))
        val provider = NasSessionProvider({ settings }, backgroundScope, { { nas.connect() } }, StandardTestDispatcher(testScheduler))
        val cacheDir = tmp.newFolder()
        val cache = ThumbnailCache(cacheDir)
        val video = NasThumbnail("/v/clip.mp4", size = 1234, modifiedAtMillis = 0, kind = MediaKind.VIDEO)

        val first = NasThumbnailFetcher(provider, cache, video).fetch() as SourceFetchResult
        val decoded = BitmapFactory.decodeFile(first.source.file().toString())
        assertNotNull(decoded)
        assertEquals(320, decoded.width)
        assertEquals(180, decoded.height)
        assertEquals(1, cacheDir.jpgs().size)

        nas.files.clear()
        ShadowMediaMetadataRetriever.reset()
        val second = NasThumbnailFetcher(provider, cache, video).fetch() as SourceFetchResult
        assertArrayEquals(java.io.File(first.source.file().toString()).readBytes(), java.io.File(second.source.file().toString()).readBytes())
        assertEquals(1, nas.connects)
    }

    @Test
    fun `a NAS video without a readable frame fails and stores nothing in the cache`() = runTest {
        nas.put("/v/broken.mp4", ByteArray(1234))
        val provider = NasSessionProvider({ settings }, backgroundScope, { { nas.connect() } }, StandardTestDispatcher(testScheduler))
        val cacheDir = tmp.newFolder()
        val cache = ThumbnailCache(cacheDir)
        val video = NasThumbnail("/v/broken.mp4", size = 1234, modifiedAtMillis = 0, kind = MediaKind.VIDEO)

        val failure = runCatching { NasThumbnailFetcher(provider, cache, video).fetch() }.exceptionOrNull()

        assertTrue("expected IOException but was $failure", failure is IOException)
        assertNull(cache.get(video))
        assertEquals(emptyList<java.io.File>(), cacheDir.listFiles()?.toList().orEmpty())
    }

    @Test
    fun `regression - reads NAS video blocks on an Android version without readNBytes`() {
        val bytes = ByteArray(1234) { it.toByte() }
        nas.put("/v/clip.mp4", bytes)
        val base = nas.connect()
        val old = object : RemoteFs by base {
            override fun openRead(path: String, offset: Long): InputStream = OldAndroidInputStream(base.openRead(path, offset))
        }
        val buffer = ByteArray(100)

        val count = RemoteMediaDataSource(old, "/v/clip.mp4", bytes.size.toLong()).readAt(0, buffer, 0, buffer.size)

        assertEquals(100, count)
        assertArrayEquals(bytes.copyOf(100), buffer)
    }

    private fun java.io.File.jpgs(): List<java.io.File> = listFiles()?.filter { it.name.endsWith(".jpg") }.orEmpty()

    private fun jpeg(width: Int, height: Int): ByteArray =
        ByteArrayOutputStream().use { out ->
            frame(width, height).compress(Bitmap.CompressFormat.JPEG, 90, out)
            out.toByteArray()
        }

    private fun frame(width: Int, height: Int): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

    /** Robolectric keys every MediaDataSource the same way, so any instance matches the one the fetcher sets. */
    private fun videoSource(): DataSource = DataSource.toDataSource(object : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = -1
        override fun getSize(): Long = 0L
        override fun close() = Unit
    })

    private companion object {
        const val SIZE_PX = 320
        const val FRAME_AT_US = 1_000_000L
    }
}
