// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import io.github.dewitweb.nasbackup.core.io.readUpTo
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.SynologyThumbnails
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Loads a NAS thumbnail: from the phone cache, else Synology's own thumbnail (`@eaDir`), else made on the phone
 * from the photo or from a frame of the video. Made/downloaded thumbnails are cached.
 */
class NasThumbnailFetcher(
    private val session: NasSessionProvider,
    private val cache: ThumbnailCache,
    private val thumbnail: NasThumbnail,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val file = cache.get(thumbnail) ?: run {
            val jpeg = session.use { remote ->
                SynologyThumbnails.read(remote, thumbnail.path, SynologyThumbnails.Size.MEDIUM) ?: make(remote)
            }
            cache.put(thumbnail, jpeg)
        }
        return SourceFetchResult(
            source = ImageSource(file.toOkioPath(), FileSystem.SYSTEM),
            mimeType = "image/jpeg",
            dataSource = DataSource.DISK,
        )
    }

    private fun make(remote: RemoteFs): ByteArray {
        val bitmap = when (thumbnail.kind) {
            MediaKind.IMAGE -> decodeScaled(remote.openRead(thumbnail.path).use { it.readBytes() })
            MediaKind.VIDEO -> videoFrame(remote)
        }
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    private fun decodeScaled(bytes: ByteArray): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            decoder.setTargetSampleSize(Integer.highestOneBit((longest / SIZE_PX).coerceAtLeast(1)))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

    private fun videoFrame(remote: RemoteFs): Bitmap {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(RemoteMediaDataSource(remote, thumbnail.path, thumbnail.size))
            return retriever.getScaledFrameAtTime(FRAME_AT_US, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, SIZE_PX, SIZE_PX)
                ?: throw IOException("No frame in ${thumbnail.path}")
        } finally {
            retriever.release()
        }
    }

    class Factory(private val session: NasSessionProvider, private val cache: ThumbnailCache) : Fetcher.Factory<NasThumbnail> {
        override fun create(data: NasThumbnail, options: Options, imageLoader: ImageLoader): Fetcher =
            NasThumbnailFetcher(session, cache, data)
    }

    private companion object {
        const val SIZE_PX = 320
        const val JPEG_QUALITY = 85
        const val FRAME_AT_US = 1_000_000L
    }
}

/**
 * Random access to a NAS file for [MediaMetadataRetriever], reading in blocks so small reads stay cheap. Once [maxBytes] were
 * read the file seems to end. [beforeRead] can throw to stop.
 */
internal class RemoteMediaDataSource(
    private val remote: RemoteFs,
    private val path: String,
    private val length: Long,
    private val maxBytes: Long = Long.MAX_VALUE,
    private val beforeRead: () -> Unit = {},
) : MediaDataSource() {
    /** The last NAS error; Android does not pass it on. */
    @Volatile
    var failure: IOException? = null
        private set
    private var bytesRead = 0L
    private var blockStart = -1L
    private var block = ByteArray(0)

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= length) return -1
        if (position < blockStart || position >= blockStart + block.size) {
            if (bytesRead >= maxBytes) return -1
            beforeRead()
            blockStart = position
            block = try {
                remote.openRead(path, position).use { it.readUpTo(BLOCK_SIZE) }
            } catch (e: IOException) {
                failure = e
                block = ByteArray(0)
                throw e
            }
            bytesRead += block.size
            if (block.isEmpty()) return -1
        }
        val start = (position - blockStart).toInt()
        val count = minOf(size, block.size - start)
        System.arraycopy(block, start, buffer, offset, count)
        return count
    }

    override fun getSize(): Long = length

    override fun close() = Unit

    private companion object {
        const val BLOCK_SIZE = 256 * 1024
    }
}
