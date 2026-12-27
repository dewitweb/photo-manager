// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import java.io.File

@RunWith(AndroidJUnit4::class)
class MediaStoreScannerTest {
    /** Fake MediaStore: records the last query and returns [rows]. */
    class FakeMediaProvider : ContentProvider() {
        var rows: List<Array<Any?>> = emptyList()
        var lastSelectionArgs: List<String> = emptyList()
        var lastSelection: String = ""
        var openedUri: Uri? = null
        var file: File? = null

        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
            lastSelection = selection.orEmpty()
            lastSelectionArgs = args?.toList().orEmpty()
            return MatrixCursor(projection).apply { rows.forEach(::addRow) }
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            openedUri = uri
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun getType(uri: Uri) = null
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    private lateinit var provider: FakeMediaProvider
    private val resolver get() = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver

    @Before
    fun setUp() {
        provider = Robolectric.setupContentProvider(FakeMediaProvider::class.java, MediaStore.AUTHORITY)
    }

    // Columns in projection order: _id, _display_name, _size, date_modified (s), datetaken (ms), relative_path
    private fun row(id: Long, name: String?, size: Long, modifiedSec: Long, takenMs: Long?, relative: String?) =
        arrayOf<Any?>(id, name, size, modifiedSec, takenMs, relative)

    @Test
    fun `maps rows to scanned files with capture date and relative path`() {
        provider.rows = listOf(row(7, "IMG_7.jpg", 1234, 1_700_000_000, 1_690_000_000_000, "DCIM/Camera/"))

        val file = MediaStoreScanner(resolver).scan(includeVideos = true).single()

        assertEquals("media:7", file.key)
        assertEquals("media", file.source)
        assertEquals("content://media/external/file/7", file.uri)
        assertEquals("IMG_7.jpg", file.name)
        assertEquals("DCIM/Camera/IMG_7.jpg", file.relativePath)
        assertEquals(1234L, file.size)
        assertEquals(1_700_000_000_000L, file.modifiedAt)
        assertEquals(1_690_000_000_000L, file.capturedAt)
    }

    @Test
    fun `falls back to modification time when date taken is missing`() {
        provider.rows = listOf(row(1, "a.jpg", 1, 1_700_000_000, null, null), row(2, "b.jpg", 1, 1_700_000_001, 0, ""))
        val files = MediaStoreScanner(resolver).scan(includeVideos = true)
        assertEquals(listOf(1_700_000_000_000L, 1_700_000_001_000L), files.map { it.capturedAt })
        assertEquals(listOf("a.jpg", "b.jpg"), files.map { it.relativePath })
    }

    @Test
    fun `skips rows without a name`() {
        provider.rows = listOf(row(1, null, 1, 1, null, null), row(2, "b.jpg", 1, 1, null, null))
        assertEquals(listOf("media:2"), MediaStoreScanner(resolver).scan(includeVideos = true).map { it.key })
    }

    @Test
    fun `only queries images and videos that are not pending`() {
        MediaStoreScanner(resolver).scan(includeVideos = true)
        assertEquals(listOf("1", "3"), provider.lastSelectionArgs)
        assert(provider.lastSelection.contains("is_pending = 0"))

        MediaStoreScanner(resolver).scan(includeVideos = false)
        assertEquals(listOf("1"), provider.lastSelectionArgs)
    }

    @Test
    fun `scanning one item maps it like the full scan and only finds it when it is not pending`() {
        provider.rows = listOf(row(7, "IMG_7.jpg", 1234, 1_700_000_000, null, "DCIM/Camera/"))

        val one = MediaStoreScanner(resolver).scanOne(7)
        assertEquals(listOf("7"), provider.lastSelectionArgs)
        assert(provider.lastSelection.contains("is_pending = 0"))

        assertEquals(MediaStoreScanner(resolver).scan(includeVideos = true).single(), one)
    }

    @Test
    fun `content local file reads through the content resolver`() {
        val data = byteArrayOf(1, 2, 3)
        provider.file = File.createTempFile("media", ".jpg").apply { writeBytes(data); deleteOnExit() }
        val entity = BackupFileEntity("media:7", "media", "content://media/external/file/7", "IMG_7.jpg", "DCIM/IMG_7.jpg", 3, 1, 1_000)

        val local = ContentLocalFile(resolver, entity, requireOriginal = false)

        assertArrayEquals(data, local.open().use { it.readBytes() })
        assertEquals("media:7", local.id)
        assertEquals(1_000L, local.capturedAt.toEpochMilli())
    }
}
