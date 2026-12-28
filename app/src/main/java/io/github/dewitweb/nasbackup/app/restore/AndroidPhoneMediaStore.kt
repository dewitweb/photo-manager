// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.core.media.MediaKind
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** [PhoneMediaStore] on Android's MediaStore. Blocking; run on an I/O thread. */
class AndroidPhoneMediaStore(private val resolver: ContentResolver) : PhoneMediaStore {
    // A query on one item's URI also returns it while it is pending or in the trash, so both are excluded explicitly
    // (IS_PENDING and IS_TRASHED exist from API 29 and 30; minSdk is 30).
    override fun exists(uri: String, size: Long): Boolean {
        val args = Bundle().apply {
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                "${MediaStore.MediaColumns.SIZE} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0 AND " +
                    "${MediaStore.MediaColumns.IS_TRASHED} = 0",
            )
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(size.toString()))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_EXCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE)
        }
        return resolver.query(uri.toUri(), arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { it.moveToFirst() }
            ?: throw IOException("Cannot check $uri on the phone")
    }

    override fun hasFile(folder: String, name: String, size: Long): Boolean {
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.SIZE} = ?"
        return resolver.query(FILES, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), selection, arrayOf(folder, size.toString()), null)
            ?.use { c ->
                var found = false
                while (!found && c.moveToNext()) found = c.getString(0)?.let { MediaStoreNames.isSameOrRenamed(it, name) } == true
                found
            } ?: throw IOException("Cannot check $folder$name on the phone")
    }

    override fun pending(folder: String, name: String, kind: MediaKind): PendingMedia {
        val collection = if (kind == MediaKind.IMAGE) IMAGES else VIDEOS
        val uri = findPending(collection, folder, name) ?: resolver.insert(
            collection,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType(name, kind))
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            },
        ) ?: throw IOException("Cannot create $folder$name on the phone")
        return MediaStoreRestoreTarget(resolver, uri)
    }

    override fun scanOne(id: Long) = MediaStoreScanner(resolver).scanOne(id)

    override fun dateTaken(uri: String): Long? =
        resolver.query(uri.toUri(), arrayOf(MediaStore.MediaColumns.DATE_TAKEN), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }

    override fun setDateTaken(uri: String, millis: Long) {
        resolver.update(uri.toUri(), ContentValues().apply { put(MediaStore.MediaColumns.DATE_TAKEN, millis) }, null, null)
    }

    private fun findPending(collection: Uri, folder: String, name: String): Uri? {
        val args = Bundle().apply {
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                    "${MediaStore.MediaColumns.IS_PENDING} = 1",
            )
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(folder, name))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        return resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { c ->
            if (c.moveToFirst()) ContentUris.withAppendedId(collection, c.getLong(0)) else null
        }
    }

    private fun mimeType(name: String, kind: MediaKind): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: if (kind == MediaKind.IMAGE) "image/jpeg" else "video/mp4"

    private companion object {
        val FILES: Uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val IMAGES: Uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val VIDEOS: Uri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }
}

/** A pending MediaStore item as [PendingMedia]: invisible to other apps until [commit] clears IS_PENDING. */
private class MediaStoreRestoreTarget(private val resolver: ContentResolver, private val uri: Uri) : PendingMedia {
    override val id: Long = ContentUris.parseId(uri)
    override val contentUri: String = uri.toString()

    override fun partialSize(): Long = try {
        resolver.openFileDescriptor(uri, "r")?.use { it.statSize.coerceAtLeast(0) } ?: 0
    } catch (_: FileNotFoundException) {
        0
    }

    override fun openWrite(offset: Long): OutputStream {
        require(offset >= 0) { "offset must not be negative" }
        if (offset == 0L) return resolver.openOutputStream(uri, "wt") ?: throw IOException("Cannot write $uri")
        val fd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("Cannot write $uri")
        return ParcelFileDescriptor.AutoCloseOutputStream(fd).also { out ->
            try {
                out.channel.truncate(offset).position(offset)
            } catch (e: IOException) {
                out.close()
                throw e
            }
        }
    }

    override fun openRead(): InputStream = resolver.openInputStream(uri) ?: throw IOException("Cannot read $uri")

    override fun commit() {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        if (resolver.update(uri, values, null, null) != 1) throw IOException("Cannot finish $uri")
    }

    override fun discard() {
        resolver.delete(uri, null, null)
    }
}
