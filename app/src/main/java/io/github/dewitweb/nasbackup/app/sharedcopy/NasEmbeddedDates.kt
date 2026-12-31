// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import io.github.dewitweb.nasbackup.app.gallery.RemoteMediaDataSource
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import java.io.IOException
import java.io.InputStream
import java.time.ZoneId

/**
 * Reads the capture date from a file on the NAS itself, by the rules of [ShareDates]. Only what holds the date is read: of a
 * photo at most the first [photoLimit] bytes, of a video at most about [videoLimit] bytes anywhere in it. A date outside
 * that is not found, and is then not guessed either.
 */
class NasEmbeddedDates(
    /** Android's text of the recording date in a video; see [PhoneEmbeddedDates.videoDateText]. */
    private val videoText: (MediaDataSource) -> String? = ::videoDateText,
    private val photoLimit: Long = 4L * 1024 * 1024,
    private val videoLimit: Long = 16L * 1024 * 1024,
) {
    /** Null when the file has no date or its metadata is damaged; throws an [IOException] when the NAS does not give the file. Blocking. */
    internal fun read(nas: RemoteFs, path: String, size: Long, zone: ZoneId, stop: StopCheck): EmbeddedDate? {
        if (MediaTypes.kindOf(path.substringAfterLast('/')) == MediaKind.VIDEO) {
            val source = RemoteMediaDataSource(nas, path, size, videoLimit, stop::check)
            val text = PhoneEmbeddedDates.damagedAsNull { videoText(source) }
            stop.check()
            source.failure?.let { throw it }
            return ShareDates.video(text, zone)
        }
        return nas.openRead(path).use { input ->
            val header = Header(stop.watch(input), minOf(size, photoLimit))
            val date = PhoneEmbeddedDates.damagedAsNull { PhoneEmbeddedDates.exifDate(header, zone) }
            stop.check()
            header.failure?.let { throw it }
            date
        }
    }

    /**
     * The first [limit] bytes of [input]. It remembers a NAS error: the Exif parser hides that, and a lost connection would
     * look like a photo without a date. The parser also needs [available] to tell how much there is.
     */
    private class Header(private val input: InputStream, private val limit: Long) : InputStream() {
        private var position = 0L
        var failure: IOException? = null
            private set

        override fun available(): Int = (limit - position).toInt()

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 1) -1 else it[0].toInt() and 0xFF }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (position >= limit) return -1
            try {
                return input.read(b, off, minOf(len.toLong(), limit - position).toInt()).also { if (it > 0) position += it }
            } catch (e: IOException) {
                failure = e
                throw e
            }
        }
    }

    private companion object {
        fun videoDateText(source: MediaDataSource): String? = MediaMetadataRetriever().use { video ->
            video.setDataSource(source)
            video.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
        }
    }
}
