// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import java.io.IOException

/**
 * Walks all folders under [root] depth-first in [NasBrowser] order (a folder's own media, then its subfolders),
 * a few folders at a time, so a gallery can show every photo in one continuous list and load more while scrolling.
 * Not thread-safe; call [next] from one coroutine at a time. Blocking; run on an I/O thread.
 */
class NasTreeWalker(root: String, private val browser: NasBrowser = NasBrowser()) {
    private val pending = ArrayDeque(listOf(root))
    private val _skipped = mutableListOf<String>()

    val isDone: Boolean get() = pending.isEmpty()

    /** Folders left out because they could not be read while the connection itself was fine. */
    val skipped: List<String> get() = _skipped

    /**
     * Returns the next folders that contain media, at least [minMedia] files in total unless the walk ends.
     * When the connection fails, the folder is kept so calling [next] again retries it; a folder that cannot be
     * read on a healthy connection (e.g. no permission) is skipped so it cannot block the rest of the walk.
     */
    fun next(remote: RemoteFs, minMedia: Int = 60): List<NasFolder> {
        val found = mutableListOf<NasFolder>()
        var count = 0
        while (pending.isNotEmpty() && count < minMedia) {
            val folder = try {
                browser.list(remote, pending.last())
            } catch (e: IOException) {
                if (runCatching { remote.stat("/") }.isFailure) throw e
                _skipped += pending.removeLast()
                continue
            }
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
