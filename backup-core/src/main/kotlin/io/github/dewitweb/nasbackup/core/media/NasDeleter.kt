package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.RemoteFs

/**
 * Deletes one photo/video on the NAS at the user's explicit request, together with the thumbnails Synology Photos
 * keeps for it in `@eaDir/<name>/`. Never deletes folders or other files. Blocking; run on an I/O thread.
 */
class NasDeleter {
    /** Returns false when the file was already gone. */
    fun delete(remote: RemoteFs, path: String): Boolean {
        val entry = remote.stat(path)
        require(entry == null || !entry.isDirectory) { "Not a file: $path" }
        if (entry != null) remote.delete(path)
        val thumbnails = RemotePaths.join(RemotePaths.parent(path), "@eaDir", path.substringAfterLast('/'))
        if (remote.stat(thumbnails)?.isDirectory == true) deleteTree(remote, thumbnails)
        return entry != null
    }

    private fun deleteTree(remote: RemoteFs, dir: String) {
        remote.list(dir).forEach { if (it.isDirectory) deleteTree(remote, it.path) else remote.delete(it.path) }
        remote.delete(dir)
    }
}
