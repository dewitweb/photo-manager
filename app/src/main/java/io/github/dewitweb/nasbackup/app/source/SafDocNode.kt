// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException

/** [DocNode] backed by the Storage Access Framework, querying children directly for speed. */
class SafDocNode private constructor(
    private val resolver: ContentResolver,
    private val treeUri: Uri,
    override val documentId: String,
    override val name: String,
    override val isDirectory: Boolean,
    override val size: Long,
    override val lastModified: Long,
) : DocNode {
    override val uri: String
        get() = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId).toString()

    override fun children(): List<DocNode> {
        if (!isDirectory) return emptyList()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        val cursor = resolver.query(childrenUri, PROJECTION, null, null, null) ?: throw IOException("Folder listing failed")
        return cursor.use {
            buildList {
                while (it.moveToNext()) {
                    add(
                        SafDocNode(
                            resolver = resolver,
                            treeUri = treeUri,
                            documentId = it.getString(0),
                            name = it.getString(1) ?: it.getString(0),
                            isDirectory = it.getString(2) == Document.MIME_TYPE_DIR,
                            size = if (it.isNull(3)) 0 else it.getLong(3),
                            lastModified = if (it.isNull(4)) 0 else it.getLong(4),
                        ),
                    )
                }
            }
        }
    }

    companion object {
        private val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )

        /** Root of a tree the user granted access to via ACTION_OPEN_DOCUMENT_TREE. */
        fun root(resolver: ContentResolver, treeUri: Uri) = SafDocNode(
            resolver = resolver,
            treeUri = treeUri,
            documentId = DocumentsContract.getTreeDocumentId(treeUri),
            name = "",
            isDirectory = true,
            size = 0,
            lastModified = 0,
        )
    }
}
