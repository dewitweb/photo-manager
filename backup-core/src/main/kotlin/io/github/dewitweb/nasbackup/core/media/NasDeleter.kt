// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException
import java.io.IOException

/** The remove of a file on the NAS failed: the NAS may have done it all the same, so it is never sent again. */
class RemoveResultUnknown(cause: Throwable) : IOException("It is not known whether the NAS removed the file", cause)

/**
 * Deletes one photo/video on the NAS at the user's explicit request, together with the thumbnails Synology Photos
 * keeps for it in `@eaDir/<name>/`. Never deletes folders or other files. Blocking; run on an I/O thread.
 */
class NasDeleter {
    /**
     * Returns false when the file was already gone. [beforeRemove] runs right before the one remove is sent; when it throws,
     * nothing is sent. Throws [RemoveRefusedException] when the NAS refused the remove, so the file is kept, and
     * [RemoveResultUnknown] when the remove failed in any other way; after any other failure no remove was sent.
     */
    fun delete(remote: RemoteFs, path: String, beforeRemove: () -> Unit = {}): Boolean {
        val entry = remote.stat(path)
        require(entry == null || !entry.isDirectory) { "Not a file: $path" }
        if (entry != null) removeOnce(remote, path, beforeRemove)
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
     * A file that is already gone or a folder throws [RemoveResultUnknown]; it is never taken as deleted. A refused remove
     * and [beforeRemove]: see [delete].
     * After an acknowledged remove the file is deleted, so a failed thumbnail cleanup goes to [onCleanupFailed] and does not change the result.
     */
    fun deleteSoleCopy(remote: RemoteFs, path: String, beforeRemove: () -> Unit = {}, onCleanupFailed: (Exception) -> Unit): Boolean {
        removeOnce(remote, path, beforeRemove)
        val thumbnails = RemotePaths.join(RemotePaths.parent(path), "@eaDir", path.substringAfterLast('/'))
        try {
            if (remote.stat(thumbnails)?.isDirectory == true) deleteTree(remote, thumbnails)
        } catch (e: Exception) {
            onCleanupFailed(e)
        }
        return true
    }

    private fun removeOnce(remote: RemoteFs, path: String, beforeRemove: () -> Unit) {
        beforeRemove()
        try {
            remote.removeFile(path)
        } catch (e: RemoveRefusedException) {
            throw e
        } catch (e: Exception) {
            throw RemoveResultUnknown(e)
        }
    }

    private fun deleteTree(remote: RemoteFs, dir: String) {
        remote.list(dir).forEach { if (it.isDirectory) deleteTree(remote, it.path) else remote.delete(it.path) }
        remote.delete(dir)
    }
}
