// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType

/**
 * Looks for file names of the test in the recycle bins of the NAS in [folder] and its parents. Only reads, and tells
 * nothing about other files. The search has limits, as a recycle bin can be very large.
 */
class RecycleBinSearch(
    private val fs: RemoteFs,
    private val folder: String,
    private val maxFolders: Int = 1_000,
    private val maxEntries: Int = 50_000,
    private val maxDepth: Int = 12,
) {
    /**
     * [found]: a name was seen. [atUsualPlace]: it was where a recycle bin keeps the old folder path or only the name.
     * [complete]: everything in the [bins] was looked at.
     */
    data class Result(val bins: Int, val found: Boolean, val atUsualPlace: Boolean, val complete: Boolean)

    /** [oldPaths] are the paths of the files before they went away; their names are unique. */
    fun search(oldPaths: List<String>): Result {
        var complete = true
        var bins = 0
        var found = false
        var usual = false
        for (parent in parents()) for (name in BIN_NAMES) {
            val bin = RemotePaths.join(parent, name)
            val type = try {
                fs.lstat(bin)?.type ?: continue
            } catch (_: Exception) {
                complete = false
                continue
            }
            bins++
            if (type != RemoteNodeType.DIRECTORY) {
                complete = false
                continue
            }
            if (oldPaths.any { atUsualPlace(bin, parent, it) }) usual = true
            val walk = walk(bin, oldPaths.map { it.substringAfterLast('/').substringBeforeLast('.') })
            if (walk.found) found = true
            if (!walk.complete) complete = false
        }
        return Result(bins, found || usual, usual, complete)
    }

    private fun parents(): List<String> = generateSequence(folder) { if (it == "/") null else RemotePaths.parent(it) }.toList()

    private fun atUsualPlace(bin: String, parent: String, oldPath: String): Boolean = try {
        fs.lstat(RemotePaths.join(bin, oldPath.removePrefix(parent))) != null ||
            fs.lstat(RemotePaths.join(bin, oldPath.substringAfterLast('/'))) != null
    } catch (_: Exception) {
        false
    }

    private class Walk(val found: Boolean, val complete: Boolean)

    private fun walk(bin: String, names: List<String>): Walk {
        val queue = ArrayDeque(listOf(bin to 0))
        var complete = true
        var folders = 0
        var entries = 0
        while (queue.isNotEmpty()) {
            val (path, depth) = queue.removeFirst()
            if (depth > maxDepth || folders >= maxFolders || entries >= maxEntries) {
                complete = false
                continue
            }
            folders++
            val children = try {
                fs.list(path)
            } catch (_: Exception) {
                complete = false
                continue
            }
            entries += children.size
            // A recycle bin can add something to a name, for a second file with the same name.
            if (children.any { child -> names.any { it in child.name } }) return Walk(found = true, complete)
            for (child in children) {
                if (!child.isDirectory) continue
                // Folders of this test first.
                val next = RemotePaths.join(path, child.name) to depth + 1
                if (child.name.startsWith(TrashTestFolder.PREFIX)) queue.addFirst(next) else queue.addLast(next)
            }
        }
        return Walk(found = false, complete)
    }

    private companion object {
        val BIN_NAMES = listOf("#recycle", ".recycle")
    }
}
