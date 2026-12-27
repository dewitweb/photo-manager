// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FolderScannerTest {
    private class Node(
        override val documentId: String,
        override val name: String,
        private val kids: List<DocNode>? = null,
        override val size: Long = 10,
        override val lastModified: Long = 1_000,
    ) : DocNode {
        override val uri get() = "content://docs/$documentId"
        override val isDirectory get() = kids != null
        override fun children() = kids.orEmpty()
    }

    private val folder = BackupFolder("content://com.android.externalstorage.documents/tree/primary%3ADownload", "Download")

    @Test
    fun `lists files recursively with relative paths`() {
        val root = Node("root", "", listOf(
            Node("1", "a.pdf"),
            Node("d", "Sub", listOf(Node("2", "b.txt", size = 5, lastModified = 2_000), Node("e", "Deeper", listOf(Node("3", "c.zip"))))),
            Node("empty", "Empty", emptyList()),
        ))

        val files = FolderScanner().scan(folder, root)

        assertEquals(listOf("a.pdf", "Sub/b.txt", "Sub/Deeper/c.zip"), files.map { it.relativePath })
        val b = files[1]
        assertEquals("${folder.source}:2", b.key)
        assertEquals(folder.source, b.source)
        assertEquals("content://docs/2", b.uri)
        assertEquals(5L, b.size)
        assertEquals(2_000L, b.modifiedAt)
        assertEquals(2_000L, b.capturedAt)
    }

    @Test
    fun `regression - directory cycles and excessive depth do not hang`() {
        val loopKids = mutableListOf<DocNode>()
        val loop = object : DocNode {
            override val documentId = "loop"
            override val name = "loop"
            override val uri = "content://docs/loop"
            override val isDirectory = true
            override val size = 0L
            override val lastModified = 0L
            override fun children() = loopKids
        }
        loopKids += loop
        loopKids += Node("f", "file.txt")

        val files = FolderScanner(maxDepth = 5).scan(folder, loop)

        assertEquals(listOf("file.txt"), files.map { it.relativePath })
    }

    @Test
    fun `source id is stable and differs per tree`() {
        assertEquals(folder.source, folder.copy(name = "Renamed").source)
        assertNotEquals(folder.source, BackupFolder("content://other/tree/x", "Download").source)
    }
}
