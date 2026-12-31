// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.core.backup.RemotePaths

/** The configured NAS folder [dir] in its normal form; null when it is blank, invalid or the NAS root itself. */
fun nasRoot(dir: String): String? =
    if (dir.startsWith("/")) normalized(dir)?.takeIf { it != "/" } else null

/** The NAS folder that files of [source] are backed up to now; null when none is set up. */
fun NasSettings.nasRootOf(source: String): String? =
    nasRoot(if (source == MediaStoreScanner.SOURCE) photoBaseDir else folderBaseDir)

/**
 * Whether [remotePath], the recorded NAS copy of a file of [source], is strictly below the NAS folder set up for that
 * source now. A copy outside it is of an earlier NAS folder: it never counts as safe on the NAS. Nor does a copy at or
 * below the shared folder, or any copy while that folder is invalid: others can delete shared files.
 */
fun NasSettings.isInNasRoot(source: String, remotePath: String?): Boolean {
    val root = nasRootOf(source) ?: return false
    return remotePath != null && normalized(remotePath)?.startsWith("$root/") == true && !mayBeShared(remotePath)
}

/** Whether [path] is at or below the shared folder, where the app removes nothing; any path may be while that folder is invalid. */
fun NasSettings.mayBeShared(path: String): Boolean =
    sharedDir.isNotBlank() && (!NasSettings.isValidSharedDir(sharedDir) || RemotePaths.isAtOrBelow(path, sharedDir))

fun BackupFileEntity.isInNasRoot(settings: NasSettings): Boolean = settings.isInNasRoot(source, remotePath)

private fun normalized(path: String): String? = try {
    RemotePaths.normalizeBaseDir(path)
} catch (_: IllegalArgumentException) {
    null
}
