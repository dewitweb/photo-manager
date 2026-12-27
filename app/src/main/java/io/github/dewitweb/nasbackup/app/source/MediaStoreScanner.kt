// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import android.content.ContentResolver
import android.content.ContentUris
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import io.github.dewitweb.nasbackup.app.data.ScannedFile

/**
 * Lists photos (and optionally videos) from MediaStore. Pending (still being written) and trashed items are skipped.
 * The capture date is DATE_TAKEN, falling back to DATE_MODIFIED when the camera did not record one.
 */
class MediaStoreScanner(private val resolver: ContentResolver) {
    fun scan(includeVideos: Boolean): List<ScannedFile> {
        val types = buildList {
            add(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)
            if (includeVideos) add(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
        }
        val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (${types.joinToString { "?" }}) AND " +
            "${MediaStore.MediaColumns.IS_PENDING} = 0"
        val cursor = resolver.query(
            COLLECTION,
            PROJECTION,
            selection,
            types.map(Int::toString).toTypedArray(),
            "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
        ) ?: return emptyList()
        return cursor.use(::readAll)
    }

    /** The finished item [id] exactly as [scan] reports it, or null when it is pending, trashed or gone. */
    fun scanOne(id: Long): ScannedFile? {
        val selection = "${MediaStore.MediaColumns._ID} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        val cursor = resolver.query(COLLECTION, PROJECTION, selection, arrayOf(id.toString()), null) ?: return null
        return cursor.use(::readAll).firstOrNull()
    }

    private fun readAll(cursor: Cursor): List<ScannedFile> {
        val id = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
        val name = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
        val size = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
        val modified = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
        val taken = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
        val relative = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
        val files = ArrayList<ScannedFile>(cursor.count)
        while (cursor.moveToNext()) {
            val mediaId = cursor.getLong(id)
            val displayName = cursor.getString(name) ?: continue
            val modifiedMillis = cursor.getLong(modified) * 1000
            val takenMillis = if (cursor.isNull(taken)) 0 else cursor.getLong(taken)
            val folder = cursor.getString(relative).orEmpty().trim('/')
            files += ScannedFile(
                key = "$SOURCE:$mediaId",
                source = SOURCE,
                uri = ContentUris.withAppendedId(COLLECTION, mediaId).toString(),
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
        )
    }
}
