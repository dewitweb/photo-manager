// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.share

import io.github.dewitweb.nasbackup.app.gallery.NasImage
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream

/** Bytes downloaded so far for one share, of [totalBytes]. */
data class ShareProgress(val doneBytes: Long, val totalBytes: Long)

/**
 * Downloads NAS files into the [cache] for sharing, streamed to disk in small blocks. Photos come from the viewer's
 * cache ([cachedPhoto]) when present, else over the gallery's shared connection; videos use their own connection
 * ([connectVideo]) so a long download never blocks browsing. Cancelling (or a failure) removes the partial share.
 */
class NasShareDownloader(
    private val cache: ShareCache,
    private val sessions: NasSessionProvider,
    private val connectVideo: suspend () -> RemoteFs,
    private val cachedPhoto: (NasImage) -> File? = { null },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun download(media: List<NasMedia>, onProgress: (ShareProgress) -> Unit = {}): List<File> {
        val job = currentCoroutineContext().job
        val progress = Progress(media.sumOf { it.entry.size }, onProgress)
        val folder = withContext(io) { cache.newFolder() }
        var video: RemoteFs? = null
        try {
            return media.map { item ->
                val target = withContext(io) { cache.target(folder, item.name) }
                val copy = { input: InputStream -> progress.restartItem(); copy(input, target, isActive = { job.isActive }, progress::add) }
                when (item.kind) {
                    MediaKind.IMAGE -> {
                        val cached = cachedPhoto(NasImage(item.path, item.entry.size, item.entry.modifiedAt?.toEpochMilli() ?: 0))
                        val copied = cached != null && withContext(io) {
                            try {
                                cached.inputStream().use(copy)
                                true
                            } catch (_: FileNotFoundException) {
                                false
                            }
                        }
                        if (!copied) sessions.use { remote -> remote.openRead(item.path).use(copy) }
                    }
                    MediaKind.VIDEO -> withContext(io) {
                        val remote = video ?: connectVideo().also { video = it }
                        remote.openRead(item.path).use(copy)
                    }
                }
                progress.finishItem()
                target
            }
        } catch (e: Throwable) {
            withContext(NonCancellable + io) { folder.deleteRecursively() }
            throw e
        } finally {
            video?.let { remote -> withContext(NonCancellable + io) { runCatching { remote.close() } } }
        }
    }

    private fun copy(input: InputStream, target: File, isActive: () -> Boolean, onBytes: (Int) -> Unit) {
        target.outputStream().use { out ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                if (!isActive()) throw CancellationException("Share cancelled")
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                onBytes(n)
            }
        }
    }

    /** Counts bytes over all items; a retried item (reconnect) counts from its start again. Reports at most every [REPORT_BYTES]. */
    private class Progress(private val total: Long, private val report: (ShareProgress) -> Unit) {
        private var done = 0L
        private var itemStart = 0L
        private var reported = 0L

        fun restartItem() {
            done = itemStart
        }

        fun add(bytes: Int) {
            done += bytes
            if (done - reported >= REPORT_BYTES) emit()
        }

        fun finishItem() {
            itemStart = done
            emit()
        }

        private fun emit() {
            reported = done
            report(ShareProgress(done, maxOf(total, done)))
        }
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
        const val REPORT_BYTES = 256L * 1024
    }
}
