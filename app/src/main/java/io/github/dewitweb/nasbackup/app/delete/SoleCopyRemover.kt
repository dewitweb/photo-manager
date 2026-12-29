// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.core.media.NasDeleter
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry

/**
 * Removes the last NAS copy of a file on its own connection ([NasSessionProvider.useOwn]): the connect is limited in time
 * and the remove is sent at most once, right after [beforeRemove]. A connect that fails or takes too long sends nothing, and
 * neither does a [beforeRemove] that throws. A remove the NAS refused throws
 * [io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException]; one that fails in another way or gets no answer in time throws [io.github.dewitweb.nasbackup.core.media.RemoveResultUnknown]: the NAS may still have done it.
 */
suspend fun removeSoleCopy(
    sessions: NasSessionProvider, path: String, beforeRemove: () -> Unit, onCleanupFailed: (Exception) -> Unit,
): Boolean = sessions.useOwn { NasDeleter().deleteSoleCopy(it, path, beforeRemove, onCleanupFailed) }

/** A look at a NAS file while locks are held: on its own connection, so a NAS that hangs cannot hold them without limit. */
suspend fun statOnOwn(sessions: NasSessionProvider, path: String): RemoteEntry? = sessions.useOwn { it.stat(path) }
