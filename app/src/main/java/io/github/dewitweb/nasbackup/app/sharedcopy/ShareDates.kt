// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.content.ContentResolver
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import android.util.Log
import androidx.core.net.toUri
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.gallery.parseExifDate
import io.github.dewitweb.nasbackup.core.media.FileNameDates
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import java.io.FileNotFoundException
import java.io.InputStream
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/** Where the date of a photo in a proposal comes from; [USER]: picked or confirmed by the user. */
enum class ShareDateOrigin { FILE, FILE_NAME, USER }

/**
 * The date a photo is shared under: [day] chooses its folder and [at] becomes the time of the copy. For a photo taken in
 * another time zone [at] can be on another day in the zone of the phone; [day] is then the one a gallery shows.
 */
data class ShareDate(val day: LocalDate, val at: Instant, val origin: ShareDateOrigin)

/** The capture date in a file: the [day] as the camera saw it, and the moment. */
data class EmbeddedDate(val day: LocalDate, val at: Instant)

/** The rules for the date of a shared photo; pure. */
internal object ShareDates {
    /** Before this, a date is taken for a camera or a file without a clock (1904, 1970, 1980). */
    val EARLIEST: LocalDate = LocalDate.of(1990, 1, 1)

    /** Room for a clock that is ahead or in another zone. */
    private val AHEAD = Duration.ofDays(1)
    private val VIDEO_DATE = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss").withResolverStyle(ResolverStyle.STRICT)
    private val VIDEO_TEXT = Regex("""(\d{8}T\d{6})(?:\.\d+)?Z""")

    /** EXIF DateTimeOriginal: always its own local day; the moment with its own [offset] when that is valid, else in [zone]. */
    fun exif(original: String?, offset: String?, zone: ZoneId): EmbeddedDate? {
        val local = parseExifDate(original) ?: return null
        // The parser moves a day that does not exist, such as 30 February, to another day.
        if (original!!.trim().substring(DAY_OF_MONTH).toInt() != local.dayOfMonth) return null
        val own = try {
            offset?.trim()?.takeIf { it.isNotEmpty() }?.let { ZoneOffset.of(it) }
        } catch (_: DateTimeException) {
            null
        }
        return EmbeddedDate(local.toLocalDate(), local.atZone(own ?: zone).toInstant())
    }

    /** The recording date as Android gives it for a video, e.g. `20261231T225900.000Z`: always UTC, so the day is that in [zone]. */
    fun video(text: String?, zone: ZoneId): EmbeddedDate? {
        val match = VIDEO_TEXT.matchEntire(text?.trim().orEmpty()) ?: return null
        return try {
            LocalDateTime.parse(match.groupValues[1], VIDEO_DATE).toInstant(ZoneOffset.UTC).let { EmbeddedDate(it.atZone(zone).toLocalDate(), it) }
        } catch (_: DateTimeException) {
            null
        }
    }

    fun isPlausible(at: Instant, zone: ZoneId, now: Instant): Boolean =
        !at.atZone(zone).toLocalDate().isBefore(EARLIEST) && !at.isAfter(now + AHEAD)

    /** The date that needs no question: [embedded] in the file, else the one in its [name]; null when neither is usable. */
    fun certain(name: String, embedded: EmbeddedDate?, zone: ZoneId, now: Instant): ShareDate? {
        if (embedded != null && isPlausible(embedded.at, zone, now)) return ShareDate(embedded.day, embedded.at, ShareDateOrigin.FILE)
        val named = Instant.ofEpochMilli(FileNameDates.parse(name, zone) ?: return null)
        if (!isPlausible(named, zone, now)) return null
        val day = named.atZone(zone).toLocalDate()
        // A name with only a day reads as midnight, which is the day before for a gallery that runs in UTC.
        val at = if (named == day.atStartOfDay(zone).toInstant()) noon(day, zone) else named
        return ShareDate(day, at, ShareDateOrigin.FILE_NAME)
    }

    /** [day] as the user picked it; the time of [suggestion] is kept when it is on that day. */
    fun picked(day: LocalDate, suggestion: Instant?, zone: ZoneId): ShareDate =
        ShareDate(day, suggestion?.takeIf { it.atZone(zone).toLocalDate() == day } ?: noon(day, zone), ShareDateOrigin.USER)

    private fun noon(day: LocalDate, zone: ZoneId): Instant = day.atTime(LocalTime.NOON).atZone(zone).toInstant()

    private val DAY_OF_MONTH = 8..9
}

/** Reads the capture date from a phone file itself. */
fun interface EmbeddedDateReader {
    /**
     * The date in [file], or null when it has none or its metadata is damaged; not checked for being plausible. Blocking.
     * Throws an [java.io.IOException] or [SecurityException] when the file cannot be opened.
     */
    fun read(file: ScannedFile, zone: ZoneId): EmbeddedDate?
}

/**
 * [EmbeddedDateReader] from EXIF data (photos) and the recording date (videos). Never from MediaStore: its date can be the
 * modified time. Only the capture date counts, not the EXIF date of a scan or an edit. Without access to photo locations
 * Android blanks only the location, so the date is read then too. Nothing is written.
 */
class PhoneEmbeddedDates(
    private val openPhoto: (ScannedFile) -> InputStream,
    /** [videoDateText] of the file. */
    private val videoText: (ScannedFile) -> String?,
) : EmbeddedDateReader {
    override fun read(file: ScannedFile, zone: ZoneId): EmbeddedDate? {
        if (MediaTypes.kindOf(file.name) == MediaKind.VIDEO) return ShareDates.video(videoText(file), zone)
        return openPhoto(file).use { input ->
            damagedAsNull { exifDate(input, zone) }
        }
    }

    companion object {
        /** The capture date in the EXIF data of the photo [input]. */
        internal fun exifDate(input: InputStream, zone: ZoneId): EmbeddedDate? {
            val exif = ExifInterface(input)
            return ShareDates.exif(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL), exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL), zone)
        }

        /** Android's text of the recording date of the video at [uri]; null when there is none. */
        fun videoDateText(resolver: ContentResolver, uri: String, requireOriginal: Boolean): String? {
            val item = uri.toUri()
            val target = if (requireOriginal && item.authority == MediaStore.AUTHORITY) MediaStore.setRequireOriginal(item) else item
            val file = resolver.openFileDescriptor(target, "r") ?: throw FileNotFoundException("Cannot open $uri")
            return file.use {
                damagedAsNull {
                    MediaMetadataRetriever().use { video ->
                        video.setDataSource(it.fileDescriptor)
                        video.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                    }
                }
            }
        }

        /** The Android parsers throw all kinds of exceptions for a damaged or unknown file; such a file can still be shared. */
        internal fun <T> damagedAsNull(parse: () -> T?): T? = try {
            parse()
        } catch (e: Exception) {
            Log.w(ShareRunner.TAG, "No capture date read: ${e.javaClass.simpleName}")
            null
        }
    }
}
