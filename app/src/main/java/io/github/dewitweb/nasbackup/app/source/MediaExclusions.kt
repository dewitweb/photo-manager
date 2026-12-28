// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

/**
 * Rules that leave phone photos and videos out of the backup. [folders] are phone folder paths such as
 * `DCIM/Camera`, [apps] are category names as [MediaCategory.of] returns them, and [keys] are keys of single files.
 */
data class MediaExclusions(
    val folders: Set<String> = emptySet(),
    val apps: Set<String> = emptySet(),
    val keys: Set<String> = emptySet(),
) {
    private val folderSegments: List<List<String>> = folders.map(::segments).filter { it.isNotEmpty() }

    /** [relativePath] includes the file name, as in ScannedFile. */
    fun excludes(key: String, relativePath: String): Boolean =
        key in keys || isInApp(relativePath) || isInFolder(relativePath)

    private fun isInApp(relativePath: String): Boolean {
        val category = MediaCategory.of(relativePath) ?: return false
        return apps.any { it.equals(category, ignoreCase = true) }
    }

    private fun isInFolder(relativePath: String): Boolean {
        val fileFolders = segments(relativePath).dropLast(1)
        return folderSegments.any { excluded ->
            fileFolders.size >= excluded.size &&
                excluded.indices.all { fileFolders[it].equals(excluded[it], ignoreCase = true) }
        }
    }
}

private fun segments(path: String): List<String> = path.split('/').filter { it.isNotBlank() }
