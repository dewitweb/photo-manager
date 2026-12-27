// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.media.ExifInterface
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import io.github.dewitweb.nasbackup.core.media.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap

/** A full-size NAS photo for the viewer. [size] and [modifiedAtMillis] invalidate the cached copy when it changed. */
data class NasImage(val path: String, val size: Long, val modifiedAtMillis: Long)

/** Full-size NAS photos on the phone: each is downloaded once (also when the picture and its date are asked together). */
class NasImageStore(private val session: NasSessionProvider, private val cache: ThumbnailCache) {
    private val downloads = ConcurrentHashMap<String, Mutex>()

    suspend fun file(image: NasImage): File {
        val key = key(image)
        return downloads.getOrPut(image.path) { Mutex() }.withLock {
            cache.get(key) ?: cache.put(key, session.use { remote -> remote.openRead(image.path).use { it.readBytes() } })
        }
    }

    /** The photo when it is already on the phone, without downloading it. */
    fun cached(image: NasImage): File? = cache.get(key(image))

    private fun key(image: NasImage) = NasThumbnail(image.path, image.size, image.modifiedAtMillis, MediaKind.IMAGE)

    /** Capture time from the photo's EXIF data, or null when it has none. */
    suspend fun takenAt(image: NasImage): LocalDateTime? {
        val file = file(image)
        return withContext(Dispatchers.IO) { parseExifDate(ExifInterface(file).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)) }
    }
}

private val EXIF_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")

/** EXIF dates look like `2026:12:24 14:32:05`; cameras without a clock write blanks or zeros. */
fun parseExifDate(value: String?): LocalDateTime? = try {
    value?.trim()?.takeIf { it.isNotEmpty() }?.let { LocalDateTime.parse(it, EXIF_DATE) }
} catch (_: DateTimeParseException) {
    null
}

/** Coil fetcher for [NasImage]; Coil decodes the cached file at screen size. */
class NasImageFetcher(private val store: NasImageStore, private val image: NasImage) : Fetcher {
    override suspend fun fetch(): FetchResult =
        SourceFetchResult(ImageSource(store.file(image).toOkioPath(), FileSystem.SYSTEM), mimeType = null, dataSource = DataSource.DISK)

    class Factory(private val store: NasImageStore) : Fetcher.Factory<NasImage> {
        override fun create(data: NasImage, options: Options, imageLoader: ImageLoader): Fetcher = NasImageFetcher(store, data)
    }
}
