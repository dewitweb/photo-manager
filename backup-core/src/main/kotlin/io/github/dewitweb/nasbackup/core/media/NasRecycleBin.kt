// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.RemoteFs

/** Whether a Synology recycle bin folder is there for a file. [FOUND] does not prove that the recycle bin is still on. */
enum class RecycleBin { FOUND, NOT_FOUND, UNKNOWN }

/**
 * Looks for the `#recycle` folder that DSM would move a deleted file to. Only reads; DSM itself moves the files.
 * Blocking; run on an I/O thread.
 */
class NasRecycleBin(private val remote: RemoteFs) {
    /** Any error, also a refused access, gives [RecycleBin.UNKNOWN]. */
    fun find(path: String): RecycleBin {
        val folder = binFolder(path) ?: return RecycleBin.UNKNOWN
        return try {
            if (remote.stat(folder)?.isDirectory == true) RecycleBin.FOUND else RecycleBin.NOT_FOUND
        } catch (_: Exception) {
            RecycleBin.UNKNOWN
        }
    }

    /**
     * The recycle bin of the shared folder (the first folder of [path]), but for a file in `/homes/<user>/` the one in the
     * folder of that user: DSM puts it there. Null when [path] is not a file in a shared folder.
     */
    private fun binFolder(path: String): String? {
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (!path.startsWith("/") || segments.size < 2 || segments.any { it == "." || it == ".." }) return null
        val root = if (segments[0] == HOMES && segments.size > 2) "/$HOMES/${segments[1]}" else "/${segments[0]}"
        return RemotePaths.join(root, RECYCLE_DIR)
    }

    private companion object {
        const val HOMES = "homes"
        const val RECYCLE_DIR = "#recycle"
    }
}
