// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.RemoteFs

/**
 * Moves files that are already on the NAS to a new location, e.g. after the folder layout changed.
 * Never overwrites: a different file at the target gets the new file a ` (1)` suffix.
 * Blocking; run on an I/O thread.
 */
class Relocator {
    /**
     * Moves [from] to [to] and returns the final path, or null when [from] no longer exists on the NAS
     * (the caller should then back the file up again).
     */
    fun move(remote: RemoteFs, from: String, to: String): String? {
        if (from == to) return remote.stat(from)?.takeUnless { it.isDirectory }?.let { from }
        val source = remote.stat(from)
        if (source == null || source.isDirectory) return null
        remote.mkdirs(RemotePaths.parent(to))
        val target = RemotePaths.resolveConflict(to) { remote.stat(it) != null }
        remote.rename(from, target)
        return target
    }

    /**
     * Removes [dir] and its parents while they are empty, stopping at (and keeping) [stopAt].
     * A folder holding only Synology's thumbnail folder `@eaDir` counts as empty; that `@eaDir` is removed with it.
     */
    fun removeEmptyDirs(remote: RemoteFs, dir: String, stopAt: String) {
        val root = stopAt.trimEnd('/')
        var current = dir.trimEnd('/')
        while (current.startsWith("$root/") && current != root) {
            val entry = remote.stat(current) ?: break
            if (!entry.isDirectory) break
            val children = remote.list(current)
            if (children.any { !(it.isDirectory && it.name == SYNOLOGY_THUMBNAILS) }) break
            children.forEach { deleteTree(remote, it.path) }
            remote.delete(current)
            current = RemotePaths.parent(current)
        }
    }

    private fun deleteTree(remote: RemoteFs, path: String) {
        remote.list(path).forEach { if (it.isDirectory) deleteTree(remote, it.path) else remote.delete(it.path) }
        remote.delete(path)
    }

    private companion object {
        const val SYNOLOGY_THUMBNAILS = "@eaDir"
    }
}
