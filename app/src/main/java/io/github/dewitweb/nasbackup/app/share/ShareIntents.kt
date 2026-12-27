// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.share

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import io.github.dewitweb.nasbackup.app.delete.TrashUris
import io.github.dewitweb.nasbackup.core.media.MediaKind

/** MIME types for sharing, by file extension; the share sheet offers apps that accept them. */
object ShareMime {
    private val TYPES = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp",
        "heic" to "image/heic", "heif" to "image/heif", "avif" to "image/avif", "bmp" to "image/bmp", "dng" to "image/x-adobe-dng",
        "mp4" to "video/mp4", "m4v" to "video/x-m4v", "mov" to "video/quicktime", "3gp" to "video/3gpp", "3g2" to "video/3gpp2",
        "mkv" to "video/x-matroska", "webm" to "video/webm", "avi" to "video/x-msvideo",
    )
    private const val ANY = "*/*"

    /** The type of [name]; an unknown extension falls back to any image or any video for its [kind]. */
    fun forName(name: String, kind: MediaKind? = null): String =
        TYPES[name.substringAfterLast('.', "").lowercase()] ?: when (kind) {
            MediaKind.IMAGE -> "image/*"
            MediaKind.VIDEO -> "video/*"
            null -> ANY
        }

    /** One type for a whole share: the type itself when all are equal, the family wildcard for mixed photos, else any type. */
    fun common(types: List<String>): String {
        val distinct = types.toSet()
        if (distinct.size == 1) return distinct.single()
        val families = distinct.mapTo(HashSet()) { it.substringBefore('/') }
        val family = families.singleOrNull()
        return if (family != null && family != "*") "$family/*" else ANY
    }
}

object ShareIntents {
    /** ACTION_SEND for one item, ACTION_SEND_MULTIPLE for more; the receiving app may read exactly these [uris]. */
    fun send(uris: List<Uri>, mimeTypes: List<String>): Intent {
        require(uris.isNotEmpty() && uris.size == mimeTypes.size) { "Need one MIME type per URI" }
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.single())
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        val clip = ClipData("", mimeTypes.distinct().toTypedArray(), ClipData.Item(uris.first()))
        uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        intent.clipData = clip
        return intent.setType(ShareMime.common(mimeTypes)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** The share sheet; it passes the read access of [send] on to the chosen app. */
    fun chooser(send: Intent): Intent = Intent.createChooser(send, null)

    /** Other apps get the Images or Video URI of a phone item, not the generic Files URI the scanner stores. */
    fun phoneUri(uri: String, kind: MediaKind): String = TrashUris.forTrash(
        uri,
        when (kind) {
            MediaKind.IMAGE -> MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
            MediaKind.VIDEO -> MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
        },
    )
}
