// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

/**
 * Derives the app folder ("category") of a photo/video from its MediaStore relative path, so the NAS can group
 * them as `<category>/yyyy/MM`. One level only, e.g.:
 * `DCIM/Camera/x.jpg` → `Camera`, `Pictures/Screenshots/x.png` → `Screenshots`,
 * `Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/x.jpg` → `WhatsApp`, `Pictures/x.jpg` → `Pictures`.
 */
object MediaCategory {
    private val STANDARD_DIRS = setOf(
        "dcim", "pictures", "movies", "download", "documents", "music", "recordings", "audiobooks", "podcasts",
    )

    /** [relativePath] includes the file name; returns null for files in the storage root. */
    fun of(relativePath: String): String? {
        val folders = relativePath.split('/').filter { it.isNotBlank() }.dropLast(1)
        if (folders.isEmpty()) return null
        return when {
            folders.size >= 3 && folders[0].equals("Android", true) && folders[1].equals("media", true) ->
                folders.getOrNull(3) ?: folders[2]
            folders[0].lowercase() in STANDARD_DIRS -> folders.getOrNull(1) ?: folders[0]
            else -> folders[0]
        }
    }
}
