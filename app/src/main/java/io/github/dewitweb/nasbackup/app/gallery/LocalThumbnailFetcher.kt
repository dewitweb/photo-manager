// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.content.ContentResolver
import android.util.Size
import androidx.core.net.toUri
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options

/** A phone photo/video thumbnail, loaded from Android's own thumbnail cache (fast, also for videos). */
data class LocalThumbnail(val uri: String, val sizePx: Int = 256)

class LocalThumbnailFetcher(
    private val resolver: ContentResolver,
    private val thumbnail: LocalThumbnail,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val bitmap = resolver.loadThumbnail(thumbnail.uri.toUri(), Size(thumbnail.sizePx, thumbnail.sizePx), null)
        return ImageFetchResult(image = bitmap.asImage(), isSampled = true, dataSource = DataSource.DISK)
    }

    class Factory(private val resolver: ContentResolver) : Fetcher.Factory<LocalThumbnail> {
        override fun create(data: LocalThumbnail, options: Options, imageLoader: ImageLoader): Fetcher =
            LocalThumbnailFetcher(resolver, data)
    }
}
