// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.ScannedFile

/**
 * One excluded photo or video as it was last seen. MediaStore can give the same [key] to another file later, so the key
 * alone never excludes; see [isStill]. [relativePath] includes the file name, as in [ScannedFile].
 */
data class ExcludedPhoto(
    val key: String,
    val relativePath: String,
    val size: Long,
    val modifiedAt: Long,
    val capturedAt: Long,
) {
    val name: String get() = relativePath.substringAfterLast('/')

    /** Whether [now], found under the same key, is still this photo: edited where it is, or moved unchanged. */
    fun isStill(now: ExcludedPhoto): Boolean =
        key == now.key && (relativePath == now.relativePath && (capturedAt == now.capturedAt || undated && now.undated) || looksLike(now))

    /** Without a capture date the scan uses the modification time, which every edit changes. */
    private val undated get() = capturedAt == modifiedAt

    /** Same name, size and dates; the key and the folder may differ. */
    fun looksLike(other: ExcludedPhoto): Boolean =
        name == other.name && size == other.size && modifiedAt == other.modifiedAt && capturedAt == other.capturedAt

    companion object {
        fun of(file: ScannedFile) = ExcludedPhoto(file.key, file.relativePath, file.size, file.modifiedAt, file.capturedAt)

        fun of(row: BackupFileEntity) = ExcludedPhoto(row.key, row.relativePath, row.size, row.modifiedAt, row.capturedAt)
    }
}

/**
 * Rules that leave phone photos and videos out of the backup. [folders] are phone folder paths such as
 * `DCIM/Camera`, [apps] are category names as [MediaCategory.of] returns them, and [photos] are single files. They never
 * apply to files of an extra chosen folder, whose paths are relative to that folder. [damagedPhotos] are the keys of
 * excluded photos whose further details are lost: with nothing left to compare, their key alone keeps them out.
 */
data class MediaExclusions(
    val folders: Set<String> = emptySet(),
    val apps: Set<String> = emptySet(),
    val photos: Set<ExcludedPhoto> = emptySet(),
    val damagedPhotos: Set<String> = emptySet(),
) {
    private val folderSegments: List<List<String>> = folders.map(::pathSegments).filter { it.isNotEmpty() }
    private val photosByKey: Map<String, List<ExcludedPhoto>> = photos.groupBy { it.key }

    val isEmpty: Boolean get() = folders.isEmpty() && apps.isEmpty() && photos.isEmpty() && damagedPhotos.isEmpty()

    fun excludes(file: ScannedFile): Boolean = file.source == MediaStoreScanner.SOURCE && excludes(ExcludedPhoto.of(file))

    fun excludes(row: BackupFileEntity): Boolean = row.source == MediaStoreScanner.SOURCE && excludes(ExcludedPhoto.of(row))

    private fun excludes(now: ExcludedPhoto): Boolean =
        photosByKey[now.key].orEmpty().any { it.isStill(now) } || now.key in damagedPhotos ||
            isInApp(now.relativePath) || isInFolder(now.relativePath)

    private fun isInApp(relativePath: String): Boolean {
        val category = MediaCategory.of(relativePath) ?: return false
        return apps.any { it.equals(category, ignoreCase = true) }
    }

    private fun isInFolder(relativePath: String): Boolean {
        val fileFolders = pathSegments(relativePath).dropLast(1)
        return folderSegments.any { excluded ->
            fileFolders.size >= excluded.size &&
                excluded.indices.all { fileFolders[it].equals(excluded[it], ignoreCase = true) }
        }
    }
}

internal fun pathSegments(path: String): List<String> = path.split('/').filter { it.isNotBlank() }
