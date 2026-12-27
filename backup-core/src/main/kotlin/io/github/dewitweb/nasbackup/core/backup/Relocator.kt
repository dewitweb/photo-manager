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

    /** Removes [dir] and its parents while they are empty, stopping at (and keeping) [stopAt]. */
    fun removeEmptyDirs(remote: RemoteFs, dir: String, stopAt: String) {
        val root = stopAt.trimEnd('/')
        var current = dir.trimEnd('/')
        while (current.startsWith("$root/") && current != root) {
            val entry = remote.stat(current) ?: break
            if (!entry.isDirectory || remote.list(current).isNotEmpty()) break
            remote.delete(current)
            current = RemotePaths.parent(current)
        }
    }
}
