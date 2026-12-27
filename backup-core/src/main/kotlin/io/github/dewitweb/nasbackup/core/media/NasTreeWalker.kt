package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.remote.RemoteFs

/**
 * Walks all folders under [root] depth-first in [NasBrowser] order (a folder's own media, then its subfolders),
 * a few folders at a time, so a gallery can show every photo in one continuous list and load more while scrolling.
 * Not thread-safe; call [next] from one coroutine at a time. Blocking; run on an I/O thread.
 */
class NasTreeWalker(root: String, private val browser: NasBrowser = NasBrowser()) {
    private val pending = ArrayDeque(listOf(root))

    val isDone: Boolean get() = pending.isEmpty()

    /**
     * Returns the next folders that contain media, at least [minMedia] files in total unless the walk ends.
     * When listing fails, the folder is kept so calling [next] again retries it.
     */
    fun next(remote: RemoteFs, minMedia: Int = 60): List<NasFolder> {
        val found = mutableListOf<NasFolder>()
        var count = 0
        while (pending.isNotEmpty() && count < minMedia) {
            val folder = browser.list(remote, pending.last())
            pending.removeLast()
            folder.folders.asReversed().forEach { pending.addLast(it.path) }
            if (folder.media.isNotEmpty()) {
                found += folder.copy(folders = emptyList())
                count += folder.media.size
            }
        }
        return found
    }
}
