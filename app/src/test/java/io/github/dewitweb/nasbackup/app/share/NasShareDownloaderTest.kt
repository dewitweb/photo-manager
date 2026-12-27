// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.share

import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

class NasShareDownloaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val nas = FakeNas()
    private val settings = NasSettings(addresses = listOf(NasAddress("nas")), username = "u", password = "p", hostKeyFingerprint = "SHA256:a")
    private val cache by lazy { ShareCache(File(tmp.root, "share")) }
    private var videoConnects = 0
    private var cached: File? = null

    private fun TestScope.downloader(): NasShareDownloader {
        val io = StandardTestDispatcher(testScheduler)
        return NasShareDownloader(
            cache,
            NasSessionProvider({ settings }, backgroundScope, { { nas.connect() } }, io),
            connectVideo = { videoConnects++; nas.connect() },
            cachedPhoto = { cached },
            io = io,
        )
    }

    private fun media(path: String, kind: MediaKind) =
        NasMedia(RemoteEntry(path, path.substringAfterLast('/'), nas.files.getValue(path).size.toLong(), false, Instant.EPOCH), kind)

    private fun shares() = cache.dir.listFiles().orEmpty().toList()

    @Test
    fun `photos and a large video are streamed to one share folder with progress`() = runTest {
        val photo = ByteArray(1000) { 1 }
        val video = ByteArray(1024 * 1024) { (it % 251).toByte() }
        nas.put("/p/2026/12/a.jpg", photo)
        nas.put("/p/2026/12/v.mp4", video)
        nas.put("/p/2026/11/a.jpg", byteArrayOf(2))
        val progress = mutableListOf<ShareProgress>()

        val files = downloader().download(
            listOf(media("/p/2026/12/a.jpg", MediaKind.IMAGE), media("/p/2026/12/v.mp4", MediaKind.VIDEO), media("/p/2026/11/a.jpg", MediaKind.IMAGE)),
        ) { progress += it }

        assertEquals(listOf("a.jpg", "v.mp4", "a (2).jpg"), files.map { it.name })
        assertEquals(1, files.map { it.parentFile }.toSet().size)
        assertArrayEquals(photo, files[0].readBytes())
        assertArrayEquals(video, files[1].readBytes())
        assertEquals(1, videoConnects)
        val total = 1000L + video.size + 1
        assertTrue("the video is reported in several steps: $progress", progress.count { it.doneBytes in 1001 until 1001L + video.size } >= 3)
        assertEquals(ShareProgress(total, total), progress.last())
    }

    @Test
    fun `a photo already in the viewer cache is copied without connecting`() = runTest {
        nas.put("/p/a.jpg", byteArrayOf(1, 2))
        cached = tmp.newFile("cached.jpg").apply { writeBytes(byteArrayOf(9, 9)) }

        val files = downloader().download(listOf(media("/p/a.jpg", MediaKind.IMAGE)))

        assertArrayEquals(byteArrayOf(9, 9), files.single().readBytes())
        assertEquals(0, nas.connects)
    }

    @Test
    fun `cancelling a download removes the partial share`() = runTest {
        nas.put("/p/v.mp4", ByteArray(2 * 1024 * 1024))
        lateinit var job: Job
        job = launch {
            downloader().download(listOf(media("/p/v.mp4", MediaKind.VIDEO))) { if (it.doneBytes > 0) job.cancel() }
        }
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(emptyList<File>(), shares())
    }

    @Test
    fun `a failed download removes the partial share`() = runTest {
        nas.put("/p/a.jpg", byteArrayOf(1))
        val missing = NasMedia(RemoteEntry("/p/gone.jpg", "gone.jpg", 1, false, null), MediaKind.IMAGE)

        val failure = runCatching { downloader().download(listOf(media("/p/a.jpg", MediaKind.IMAGE), missing)) }.exceptionOrNull()

        assertTrue(failure is RemoteFsException)
        assertEquals(emptyList<File>(), shares())
    }
}
