// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class AndroidPhoneMediaStoreTest {
    /**
     * Fake MediaStore with one item. Like the real one, a query on the item's own URI also returns it while it is
     * pending or trashed, unless the query excludes that state.
     */
    class FakeItemProvider : ContentProvider() {
        var size = 100L
        var pending = false
        var trashed = false
        var fails = false

        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<out String>?, args: Bundle?, signal: CancellationSignal?): Cursor? {
            if (fails) return null
            val selection = args?.getString(ContentResolver.QUERY_ARG_SQL_SELECTION).orEmpty()
            val selectionArgs = args?.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS).orEmpty()
            fun excludes(column: String, matchArg: String) =
                "$column = 0" in selection || args?.getInt(matchArg, MediaStore.MATCH_INCLUDE) == MediaStore.MATCH_EXCLUDE
            val visible = !(pending && excludes(MediaStore.MediaColumns.IS_PENDING, MediaStore.QUERY_ARG_MATCH_PENDING)) &&
                !(trashed && excludes(MediaStore.MediaColumns.IS_TRASHED, MediaStore.QUERY_ARG_MATCH_TRASHED)) &&
                ("${MediaStore.MediaColumns.SIZE} = ?" !in selection || size.toString() in selectionArgs)
            return MatrixCursor(projection).apply { if (visible) addRow(arrayOf<Any?>(1L)) }
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) =
            if (fails) null else MatrixCursor(projection)

        override fun getType(uri: Uri) = null
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    private lateinit var provider: FakeItemProvider
    private val store get() = AndroidPhoneMediaStore(ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver)
    private val uri = "content://media/external/file/1"

    @Before
    fun setUp() {
        provider = Robolectric.setupContentProvider(FakeItemProvider::class.java, MediaStore.AUTHORITY)
    }

    @Test
    fun `a saved original counts only when it is finished, not trashed and has the NAS size`() {
        assertTrue(store.exists(uri, 100))
        assertFalse(store.exists(uri, 99))

        provider.trashed = true
        assertFalse(store.exists(uri, 100))

        provider.trashed = false
        provider.pending = true
        assertFalse(store.exists(uri, 100))
    }

    @Test(expected = IOException::class)
    fun `regression - a failed query on the original is an error, not an absent file`() {
        provider.fails = true
        store.exists(uri, 100)
    }

    @Test(expected = IOException::class)
    fun `regression - a failed query on the target folder is an error, not an absent file`() {
        provider.fails = true
        store.hasFile("Pictures/WhatsApp/", "IMG-1.jpg", 100)
    }
}
