// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.core.backup.DateTargetStrategy
import io.github.dewitweb.nasbackup.core.media.MediaKind

/**
 * Phone folder (MediaStore RELATIVE_PATH, ending with `/`) to restore a NAS photo/video to, derived from its category
 * folder on the NAS (`<baseDir>/<category>/yyyy/MM/<name>`):
 * Camera and no category go to `DCIM/Camera`, Screenshots to `Pictures/Screenshots`, other categories to
 * `Pictures/<category>` (images) or `Movies/<category>` (videos).
 */
object PhoneFolders {
    private const val CAMERA = "DCIM/Camera/"

    fun forNasPath(baseDir: String, nasPath: String, kind: MediaKind): String {
        val category = DateTargetStrategy.categoryOf(baseDir, nasPath) ?: return CAMERA
        val root = if (kind == MediaKind.IMAGE) "Pictures" else "Movies"
        return when {
            category.equals("Camera", ignoreCase = true) -> CAMERA
            category.equals("Screenshots", ignoreCase = true) -> "Pictures/Screenshots/"
            // A category named after a standard folder (photos that were directly in e.g. Pictures) maps to that folder.
            category.equals("DCIM", ignoreCase = true) -> "DCIM/"
            category.equals("Pictures", ignoreCase = true) -> "Pictures/"
            category.equals("Movies", ignoreCase = true) && kind == MediaKind.VIDEO -> "Movies/"
            else -> "$root/$category/"
        }
    }
}
