// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.delete.NasPin
import io.github.dewitweb.nasbackup.app.status.DifferenceGroup
import io.github.dewitweb.nasbackup.app.status.MissingPhotoGroup
import io.github.dewitweb.nasbackup.app.status.MissingPhotoGroupKind
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import io.github.dewitweb.nasbackup.core.media.NasMedia
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

fun PhoneGalleryState.viewerRequest(opened: PhoneItem): ViewerRequest {
    val items = shownItems
    return ViewerRequest(items.map { it.toViewerItem() }, items.indexOfFirst { it.key == opened.key }.coerceAtLeast(0), showNasPresence = true)
}

fun NasGalleryState.viewerRequest(opened: NasMedia): ViewerRequest {
    val items = media
    return ViewerRequest(
        items.map { it.toViewerItem(folderTitle(it.path)) },
        items.indexOfFirst { it.path == opened.path }.coerceAtLeast(0),
        LockScope.NAS,
    )
}

/**
 * The copy that is left of each item of a missing-file group, starting at its current item: the NAS copy of a file gone
 * from the phone, the phone file of a missing NAS copy. Item ids are the backup keys. A NAS copy shows only with its
 * [pins] (size and time read when it was shown); without one nothing is shown.
 */
fun MissingPhotoGroup.viewerRequest(pins: Map<String, NasPin> = emptyMap()): ViewerRequest = ViewerRequest(
    items.map { it.toSurvivorItem(kind, pins[it.key]) },
    position - 1,
    if (kind == MissingPhotoGroupKind.PHONE_GONE) LockScope.NAS else LockScope.PHONE,
)

/**
 * The items of a fixed differences group, starting at its current item. An item whose id is in [nas] shows its NAS copy,
 * only with its [pins] entry; any other item shows its phone file. Item ids are the entry ids.
 */
fun DifferenceGroup.viewerRequest(nas: Set<String>, pins: Map<String, NasPin> = emptyMap()): ViewerRequest = ViewerRequest(
    items.map { item ->
        val kind = if (item.id in nas) MissingPhotoGroupKind.PHONE_GONE else MissingPhotoGroupKind.NAS_GONE
        item.row.toSurvivorItem(kind, pins[item.id]).copy(id = item.id)
    },
    position - 1,
)

/** No picture for a NAS copy not read yet or not readable, which the group banner tells; there is nothing to load for it. */
internal data object NoNasPreview

private fun BackupFileEntity.toSurvivorItem(kind: MissingPhotoGroupKind, pin: NasPin?): ViewerItem {
    val mediaKind = MediaTypes.kindOf(name) ?: MediaKind.IMAGE
    val path = remotePath
    val takenAt = Instant.ofEpochMilli(capturedAt).atZone(ZoneId.systemDefault()).toLocalDateTime()
    val folder = relativePath.substringBeforeLast('/', "").replace("/", " / ")
    return if (kind == MissingPhotoGroupKind.PHONE_GONE && path != null) {
        if (pin == null) {
            // Never a cached older picture in its place.
            ViewerItem(key, name, mediaKind, image = NoNasPreview, preview = NoNasPreview, folder = folder, takenAt = takenAt)
        } else {
            // The size and time read when it was shown make the viewer's cache load the NAS file as it is now.
            val preview = NasThumbnail(path, pin.size, pin.modifiedAt, mediaKind)
            ViewerItem(
                key, name, mediaKind, image = if (mediaKind == MediaKind.IMAGE) NasImage(path, pin.size, pin.modifiedAt) else preview,
                preview = preview, folder = folder, takenAt = takenAt, video = if (mediaKind == MediaKind.VIDEO) NasVideo(path, pin.size) else null,
            )
        }
    } else {
        ViewerItem(
            key, name, mediaKind, image = uri, preview = LocalThumbnail(uri, VIEWER_PREVIEW_PX),
            folder = folder, takenAt = takenAt, video = if (mediaKind == MediaKind.VIDEO) LocalVideo(uri) else null,
        )
    }
}

private fun PhoneItem.toViewerItem() = ViewerItem(
    key, name, kind, image = uri, preview = LocalThumbnail(uri, VIEWER_PREVIEW_PX),
    folder = folder.replace("/", " / "),
    takenAt = Instant.ofEpochMilli(capturedAtMillis).atZone(ZoneId.systemDefault()).toLocalDateTime(),
    video = if (kind == MediaKind.VIDEO) LocalVideo(uri) else null,
)

private fun NasMedia.toViewerItem(folderTitle: String): ViewerItem {
    val modified = entry.modifiedAt?.toEpochMilli() ?: 0
    val preview = NasThumbnail(path, entry.size, modified, kind)
    return ViewerItem(
        id = path,
        name = name,
        kind = kind,
        // Videos are never downloaded whole for the viewer; they are streamed when played.
        image = if (kind == MediaKind.IMAGE) NasImage(path, entry.size, modified) else preview,
        preview = preview,
        folder = folderTitle,
        fallbackMonth = monthFromFolder(path),
        video = if (kind == MediaKind.VIDEO) NasVideo(path, entry.size) else null,
    )
}

/** `…/2026/12/a.jpg` → December 2026, for NAS files without a readable capture date. */
fun monthFromFolder(path: String): YearMonth? {
    val parts = path.split('/').dropLast(1).takeLast(2)
    val year = parts.getOrNull(0)?.takeIf { it.length == 4 }?.toIntOrNull() ?: return null
    val month = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..12 } ?: return null
    return YearMonth.of(year, month)
}

private const val VIEWER_PREVIEW_PX = 512
