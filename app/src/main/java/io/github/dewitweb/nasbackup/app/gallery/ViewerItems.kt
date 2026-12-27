package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.NasMedia
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

fun PhoneGalleryState.viewerRequest(opened: PhoneItem): ViewerRequest {
    val items = shownItems
    return ViewerRequest(items.map { it.toViewerItem() }, items.indexOfFirst { it.key == opened.key }.coerceAtLeast(0))
}

fun NasGalleryState.viewerRequest(opened: NasMedia): ViewerRequest {
    val items = media
    return ViewerRequest(
        items.map { it.toViewerItem(sectionTitle(NasFolder(it.path.substringBeforeLast('/'), emptyList(), emptyList()))) },
        items.indexOfFirst { it.path == opened.path }.coerceAtLeast(0),
        LockScope.NAS,
    )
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
