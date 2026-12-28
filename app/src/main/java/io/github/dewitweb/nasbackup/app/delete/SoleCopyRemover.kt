// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.core.media.NasDeleter

/**
 * Removes the last NAS copy of a file on its own connection ([NasSessionProvider.useOwn]): the connect is limited in time
 * and the remove is sent at most once. A connect that fails or takes too long sends nothing. A remove that fails or gets no
 * answer in time throws [io.github.dewitweb.nasbackup.core.media.RemoveResultUnknown]: the NAS may still have done it.
 */
suspend fun removeSoleCopy(sessions: NasSessionProvider, path: String, onCleanupFailed: (Exception) -> Unit): Boolean =
    sessions.useOwn { NasDeleter().deleteSoleCopy(it, path, onCleanupFailed) }
