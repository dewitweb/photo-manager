// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.core.backup.Sha256

/** A folder the user chose to back up: a SAF tree URI plus the name used as folder on the NAS. */
data class BackupFolder(val treeUri: String, val name: String) {
    /** Stable source id for the database, independent of the display name. */
    val source: String get() = "folder:" + Sha256.of(treeUri.toByteArray()).take(12)
}

/** A node in a document tree (file or directory). */
interface DocNode {
    val documentId: String
    val name: String
    val uri: String
    val isDirectory: Boolean
    val size: Long
    val lastModified: Long
    fun children(): List<DocNode>
}

/** Recursively lists all files below a chosen folder, with paths relative to that folder. */
class FolderScanner(private val maxDepth: Int = 64) {
    fun scan(folder: BackupFolder, root: DocNode): List<ScannedFile> {
        val files = mutableListOf<ScannedFile>()
        val visited = HashSet<String>()
        fun walk(node: DocNode, prefix: String, depth: Int) {
            if (depth > maxDepth || !visited.add(node.documentId)) return
            for (child in node.children()) {
                val path = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    walk(child, path, depth + 1)
                } else {
                    files += ScannedFile(
                        key = "${folder.source}:${child.documentId}",
                        source = folder.source,
                        uri = child.uri,
                        name = child.name,
                        relativePath = path,
                        size = child.size,
                        modifiedAt = child.lastModified,
                        capturedAt = child.lastModified,
                    )
                }
            }
        }
        walk(root, "", 0)
        return files
    }
}
