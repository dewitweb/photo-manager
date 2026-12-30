// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.content.Context
import android.graphics.BitmapFactory
import coil3.ImageLoader
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.fetch.SourceFetchResult
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.size.Size

/** Decodes a photo larger than the screen for zooming, limited by [sharpEdge]; the normal decoders do the work. */
class SharpDecoder(private val result: SourceFetchResult, private val options: Options, private val loader: ImageLoader) : Decoder {
    override suspend fun decode(): DecodeResult? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(result.source.source().peek().inputStream(), null, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        // Unknown size: no limit can be given, so nothing is decoded and the screen-size photo stays.
        check(longest > 0) { "Unknown photo size" }
        val edge = sharpEdge(longest)
        // A square, so it does not matter whether the photo is stored rotated.
        return loader.components.newDecoder(result, options.copy(size = Size(edge, edge)), loader)?.first?.decode()
    }

    object Factory : Decoder.Factory {
        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder =
            SharpDecoder(result, options, imageLoader)
    }
}

/** [image] for zooming. Kept out of the memory cache, where one such photo would push out the thumbnails. */
fun sharpRequest(context: Context, image: Any): ImageRequest =
    ImageRequest.Builder(context).data(image).decoderFactory(SharpDecoder.Factory).memoryCachePolicy(CachePolicy.DISABLED).build()
