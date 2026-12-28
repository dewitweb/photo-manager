// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import android.content.ContentResolver
import android.content.ContentUris
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.IMPORTED_PREFIX
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import java.io.IOException

/**
 * Lists photos (and optionally videos) from MediaStore. Pending (still being written) and trashed items are skipped.
 * The capture date is DATE_TAKEN, falling back to DATE_MODIFIED when the camera did not record one.
 * Each item's URI names its storage volume, so a file on storage that is not mounted is not taken for a removed file.
 */
class MediaStoreScanner(private val resolver: ContentResolver) {
    /** Throws [IOException] when MediaStore gives no answer: an empty list always means the scanned types have no files. */
    fun scan(includeVideos: Boolean): List<ScannedFile> = scanCounted(includeVideos).first

    /** Like [scan], and how many rows could not be read (left out). */
    fun scanCounted(includeVideos: Boolean): Pair<List<ScannedFile>, Int> {
        val types = types(includeVideos)
        val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (${types.joinToString { "?" }}) AND " +
            "${MediaStore.MediaColumns.IS_PENDING} = 0"
        val cursor = resolver.query(
            COLLECTION,
            PROJECTION,
            selection,
            types.map(Int::toString).toTypedArray(),
            "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
        ) ?: throw IOException("MediaStore query failed")
        var skipped = 0
        return cursor.use { readAll(it) { skipped++ } } to skipped
    }

    /** How many photos (and videos) are still being written; null when MediaStore gives no answer. */
    fun pendingCount(includeVideos: Boolean): Int? {
        val types = types(includeVideos)
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (${types.joinToString { "?" }})")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, types.map(Int::toString).toTypedArray())
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
        }
        return resolver.query(COLLECTION, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { it.count }
    }

    /** The finished item [id] exactly as [scan] reports it, or null when it is pending, trashed or gone. */
    fun scanOne(id: Long): ScannedFile? {
        val selection = "${MediaStore.MediaColumns._ID} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        val cursor = resolver.query(COLLECTION, PROJECTION, selection, arrayOf(id.toString()), null) ?: return null
        return cursor.use { readAll(it) }.firstOrNull()
    }

    private fun types(includeVideos: Boolean) = buildList {
        add(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)
        if (includeVideos) add(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
    }

    private fun readAll(cursor: Cursor, onSkipped: () -> Unit = {}): List<ScannedFile> {
        val id = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
        val name = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
        val size = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
        val modified = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
        val taken = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
        val relative = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
        val volume = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.VOLUME_NAME)
        val files = ArrayList<ScannedFile>(cursor.count)
        while (cursor.moveToNext()) {
            val mediaId = cursor.getLong(id)
            val displayName = cursor.getString(name)
            if (displayName == null) {
                onSkipped()
                continue
            }
            val modifiedMillis = cursor.getLong(modified) * 1000
            val takenMillis = if (cursor.isNull(taken)) 0 else cursor.getLong(taken)
            val folder = cursor.getString(relative).orEmpty().trim('/')
            files += ScannedFile(
                key = "$SOURCE:$mediaId",
                source = SOURCE,
                uri = itemUri(cursor.getString(volume), mediaId),
                name = displayName,
                relativePath = if (folder.isEmpty()) displayName else "$folder/$displayName",
                size = cursor.getLong(size),
                modifiedAt = modifiedMillis,
                capturedAt = if (takenMillis > 0) takenMillis else modifiedMillis,
            )
        }
        return files
    }

    companion object {
        const val SOURCE = "media"
        val COLLECTION: Uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        private val PROJECTION = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.VOLUME_NAME,
        )
        private val VOLUME = Regex("^content://media/([^/]+)/")

        private fun itemUri(volume: String?, id: Long): String =
            ContentUris.withAppendedId(MediaStore.Files.getContentUri(volume ?: MediaStore.VOLUME_EXTERNAL), id).toString()

        /**
         * Which known files a successful [scan] could see, so only those count as removed when it does not find them:
         * full access to their kind (not only selected photos), their kind is scanned, and their storage volume is mounted.
         * Files recorded without a volume ("external", before volumes were stored) never count as removed.
         */
        fun scope(
            canReadImages: Boolean,
            canReadVideos: Boolean,
            includeVideos: Boolean,
            mountedVolumes: Set<String>,
        ): (BackupFileEntity) -> Boolean = { file ->
            val volume = VOLUME.find(file.uri)?.groupValues?.get(1)
            readable(canReadImages, canReadVideos, includeVideos)(file) &&
                volume != null && volume != MediaStore.VOLUME_EXTERNAL && volume in mountedVolumes
        }

        /**
         * Whether a known phone file that a scan did not find ([seen] keys) may be on storage the scan could not see: its
         * volume is not mounted now (e.g. a removed memory card, even when Android no longer lists it) or is not recorded.
         * Imported records have no phone volume and are left out.
         */
        fun onUnseenStorage(known: List<BackupFileEntity>, seen: Set<String>, mountedVolumes: Set<String>): Boolean {
            val onMounted = scope(canReadImages = true, canReadVideos = true, includeVideos = true, mountedVolumes = mountedVolumes)
            return known.any { it.source == SOURCE && !it.key.startsWith(IMPORTED_PREFIX) && it.key !in seen && !onMounted(it) }
        }

        /** Whether a successful [scan] sees all files of this kind: full access to the kind and the kind is scanned. */
        fun readable(
            canReadImages: Boolean,
            canReadVideos: Boolean,
            includeVideos: Boolean,
        ): (BackupFileEntity) -> Boolean = { file ->
            when (MediaTypes.kindOf(file.name)) {
                MediaKind.IMAGE -> canReadImages
                MediaKind.VIDEO -> canReadVideos && includeVideos
                null -> canReadImages && canReadVideos && includeVideos
            }
        }
    }
}
