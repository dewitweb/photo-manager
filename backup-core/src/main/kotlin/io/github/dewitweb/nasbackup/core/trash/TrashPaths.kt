// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.trash

import io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs
import io.github.dewitweb.nasbackup.core.backup.RemotePaths

/**
 * Where the trash of the app is on the NAS. The path in the trash is never stored or chosen: it is always built from a
 * record that passed every check here, so an old or changed record cannot point to a normal file.
 */
object TrashPaths {
    const val DIR = ".photo-manager-trash"

    /** Folders of the NAS and of this app that no file is moved out of or into at a user's request. */
    private val RESERVED = setOf(DIR, ".recycle", "#recycle", "@eaDir").map { it.lowercase() }
    private val ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    /** Whether [path] is, or is in, the trash of this app, a recycle bin of the NAS or its thumbnail folder. */
    fun isReserved(path: String): Boolean = path.split('/').any { it.lowercase() in RESERVED }

    /** The backup folder that [path] belongs to: the deepest of [roots] above it, or null. */
    fun rootFor(roots: Collection<String>, path: String): String? =
        roots.filter { isUnder(path, it) }.maxByOrNull { it.length }

    fun trashDir(root: String): String = RemotePaths.join(root, DIR)

    internal class Place(val root: String, val folder: String, val file: String)

    /** The place in the trash, or null when anything in the record is not exactly as this app writes it. */
    internal fun place(roots: Collection<String>, root: String, id: String, originalPath: String, name: String): Place? {
        if (root !in roots || !isUnder(originalPath, root) || isReserved(originalPath)) return null
        if (!ID.matches(id) || name != originalPath.substringAfterLast('/')) return null
        val folder = RemotePaths.join(trashDir(root), id)
        return Place(root, folder, RemotePaths.join(folder, name))
    }

    private fun isUnder(path: String, root: String): Boolean = ProtectedRemoteFs.plainAbsolutePath(root) &&
        ProtectedRemoteFs.plainAbsolutePath(path) && path != root && ProtectedRemoteFs.atOrUnder(path, root)
}
