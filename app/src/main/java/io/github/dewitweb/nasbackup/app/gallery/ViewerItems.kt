package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.core.media.NasMedia

fun PhoneGalleryState.viewerRequest(opened: PhoneItem): ViewerRequest {
    val items = months.flatMap { it.items }
    return ViewerRequest(items.map { it.toViewerItem() }, items.indexOfFirst { it.key == opened.key }.coerceAtLeast(0))
}

fun NasGalleryState.viewerRequest(opened: NasMedia): ViewerRequest {
    val items = folder?.media.orEmpty()
    return ViewerRequest(items.map { it.toViewerItem() }, items.indexOfFirst { it.path == opened.path }.coerceAtLeast(0))
}

private fun PhoneItem.toViewerItem() = ViewerItem(key, name, kind, image = uri, preview = LocalThumbnail(uri, VIEWER_PREVIEW_PX))

private fun NasMedia.toViewerItem(): ViewerItem {
    val modified = entry.modifiedAt?.toEpochMilli() ?: 0
    return ViewerItem(
        id = path,
        name = name,
        kind = kind,
        image = NasImage(path, entry.size, modified),
        preview = NasThumbnail(path, entry.size, modified, kind),
    )
}

private const val VIEWER_PREVIEW_PX = 512
