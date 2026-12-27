package io.github.dewitweb.nasbackup.app.gallery

import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import io.github.dewitweb.nasbackup.core.media.MediaKind
import okio.FileSystem
import okio.Path.Companion.toOkioPath

/** A full-size NAS photo for the viewer. [size] and [modifiedAtMillis] invalidate the cached copy when it changed. */
data class NasImage(val path: String, val size: Long, val modifiedAtMillis: Long)

/** Downloads a NAS photo once into a phone cache; Coil then decodes it at screen size. */
class NasImageFetcher(
    private val session: NasSessionProvider,
    private val cache: ThumbnailCache,
    private val image: NasImage,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val key = NasThumbnail(image.path, image.size, image.modifiedAtMillis, MediaKind.IMAGE)
        val file = cache.get(key) ?: cache.put(key, session.use { remote -> remote.openRead(image.path).use { it.readBytes() } })
        return SourceFetchResult(ImageSource(file.toOkioPath(), FileSystem.SYSTEM), mimeType = null, dataSource = DataSource.DISK)
    }

    class Factory(private val session: NasSessionProvider, private val cache: ThumbnailCache) : Fetcher.Factory<NasImage> {
        override fun create(data: NasImage, options: Options, imageLoader: ImageLoader): Fetcher = NasImageFetcher(session, cache, data)
    }
}
