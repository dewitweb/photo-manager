// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs

enum class MediaKind { IMAGE, VIDEO }

object MediaTypes {
    private val IMAGES = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "bmp", "dng")
    private val VIDEOS = setOf("mp4", "m4v", "mov", "3gp", "3g2", "mkv", "webm", "avi")

    fun kindOf(name: String): MediaKind? {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            in IMAGES -> MediaKind.IMAGE
            in VIDEOS -> MediaKind.VIDEO
            else -> null
        }
    }
}

data class NasMedia(val entry: RemoteEntry, val kind: MediaKind) {
    val path: String get() = entry.path
    val name: String get() = entry.name
}

data class NasFolder(val path: String, val folders: List<RemoteEntry>, val media: List<NasMedia>)

/** NAS folder (under the photo folder) that holds the app's database backups; never shown as a photo folder. */
const val DB_BACKUP_DIR = "photomanager backup"

/**
 * Lists a NAS folder for the gallery: subfolders and photos/videos only. Synology system folders (`@eaDir`,
 * `#recycle`), hidden entries, unfinished uploads (`.part`) and the database backup folder ([DB_BACKUP_DIR]) are left out.
 * Year/month folders are listed newest first, other folders alphabetically; media newest first.
 * Blocking; run on an I/O thread.
 */
class NasBrowser {
    fun list(remote: RemoteFs, path: String): NasFolder {
        val entries = remote.list(path).filterNot { isHidden(it.name) || it.isDirectory && it.name == DB_BACKUP_DIR }
        val folders = entries.filter { it.isDirectory }.sortedWith(FOLDER_ORDER)
        val media = entries.filter { !it.isDirectory }
            .mapNotNull { e -> MediaTypes.kindOf(e.name)?.let { NasMedia(e, it) } }
            .sortedWith(compareByDescending<NasMedia> { it.entry.modifiedAt }.thenByDescending { it.name })
        return NasFolder(path, folders, media)
    }

    private fun isHidden(name: String) = name.startsWith('.') || name.startsWith('@') || name.startsWith('#') ||
        name.endsWith(".part")

    private companion object {
        private fun isNumber(name: String) = name.isNotEmpty() && name.all(Char::isDigit)

        /** Number folders (years, months) first and newest first; then named folders alphabetically. */
        val FOLDER_ORDER: Comparator<RemoteEntry> = Comparator { a, b ->
            val an = isNumber(a.name)
            val bn = isNumber(b.name)
            when {
                an && bn -> b.name.toLong().compareTo(a.name.toLong())
                an -> -1
                bn -> 1
                else -> a.name.compareTo(b.name, ignoreCase = true)
            }
        }
    }
}

/** Thumbnails that Synology Photos keeps next to indexed files in `@eaDir/<file name>/`. */
object SynologyThumbnails {
    enum class Size(val fileName: String) {
        SMALL("SYNOPHOTO_THUMB_SM.jpg"),
        MEDIUM("SYNOPHOTO_THUMB_M.jpg"),
        LARGE("SYNOPHOTO_THUMB_XL.jpg"),
    }

    /** Candidate thumbnail paths for [path], best match for [size] first, then the other sizes. */
    fun candidates(path: String, size: Size): List<String> {
        val dir = RemotePaths.join(RemotePaths.parent(path), "@eaDir", path.substringAfterLast('/'))
        val order = listOf(size) + Size.entries.filter { it != size }.sortedByDescending { it.ordinal }
        return order.map { RemotePaths.join(dir, it.fileName) }
    }

    /** Reads the best available Synology thumbnail of [path], or null when Synology Photos made none. */
    fun read(remote: RemoteFs, path: String, size: Size): ByteArray? {
        val found = candidates(path, size).firstOrNull { remote.stat(it)?.isDirectory == false } ?: return null
        return remote.openRead(found).use { it.readBytes() }
    }
}
