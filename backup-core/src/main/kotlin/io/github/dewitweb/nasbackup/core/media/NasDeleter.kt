// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import java.io.IOException

/** The remove of a file on the NAS failed: the NAS may have done it all the same, so it is never sent again. */
class RemoveResultUnknown(cause: Throwable) : IOException("It is not known whether the NAS removed the file", cause)

/**
 * Deletes one photo/video on the NAS at the user's explicit request, together with the thumbnails Synology Photos
 * keeps for it in `@eaDir/<name>/`. Never deletes folders or other files. Blocking; run on an I/O thread.
 */
class NasDeleter {
    /**
     * Returns false when the file was already gone. Throws [RemoveResultUnknown] when the remove itself failed; after any
     * other failure no remove was sent.
     */
    fun delete(remote: RemoteFs, path: String): Boolean {
        val entry = remote.stat(path)
        require(entry == null || !entry.isDirectory) { "Not a file: $path" }
        if (entry != null) {
            try {
                remote.delete(path)
            } catch (e: Exception) {
                throw RemoveResultUnknown(e)
            }
        }
        val thumbnails = RemotePaths.join(RemotePaths.parent(path), "@eaDir", path.substringAfterLast('/'))
        // Best effort: `@eaDir` is owned by Synology and may not be writable; the file itself is already gone.
        try {
            if (remote.stat(thumbnails)?.isDirectory == true) deleteTree(remote, thumbnails)
        } catch (_: Exception) {
        }
        return entry != null
    }

    /**
     * Deletes the last copy of a file: true only when the NAS acknowledged the remove of [path] ([RemoteFs.removeFile]).
     * A file that is already gone, a folder or a refused remove throws [RemoveResultUnknown]; it is never taken as deleted.
     * After an acknowledged remove the file is deleted, so a failed thumbnail cleanup goes to [onCleanupFailed] and does not change the result.
     */
    fun deleteSoleCopy(remote: RemoteFs, path: String, onCleanupFailed: (Exception) -> Unit): Boolean {
        try {
            remote.removeFile(path)
        } catch (e: Exception) {
            throw RemoveResultUnknown(e)
        }
        val thumbnails = RemotePaths.join(RemotePaths.parent(path), "@eaDir", path.substringAfterLast('/'))
        try {
            if (remote.stat(thumbnails)?.isDirectory == true) deleteTree(remote, thumbnails)
        } catch (e: Exception) {
            onCleanupFailed(e)
        }
        return true
    }

    private fun deleteTree(remote: RemoteFs, dir: String) {
        remote.list(dir).forEach { if (it.isDirectory) deleteTree(remote, it.path) else remote.delete(it.path) }
        remote.delete(dir)
    }
}
