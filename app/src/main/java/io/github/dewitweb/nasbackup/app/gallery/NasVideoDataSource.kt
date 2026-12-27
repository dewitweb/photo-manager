// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import java.io.IOException
import java.io.InputStream

/**
 * The NAS connection of one video player, separate from the gallery's shared session so streaming never blocks
 * browsing. It connects on first use (on the player's loading thread) and is closed when the player is released.
 * A dropped connection is replaced once per open; login and host key errors are never retried.
 */
class NasVideoConnection(private val connect: () -> RemoteFs) : AutoCloseable {
    private var remote: RemoteFs? = null
    private var closed = false

    @Synchronized
    fun openRead(path: String, offset: Long): InputStream {
        if (closed) throw IOException("NAS video connection is closed")
        val existing = remote
        if (existing != null) {
            try {
                return existing.openRead(path, offset)
            } catch (e: IOException) {
                if (e is AuthenticationFailedException || e is UnknownHostKeyException || e is HostKeyMismatchException) throw e
                // A file-level error on a healthy connection must not trigger a reconnect and retry.
                if (runCatching { existing.stat("/") }.isSuccess) throw e
                drop()
            }
        }
        return connect().also { remote = it }.openRead(path, offset)
    }

    private fun drop() {
        runCatching { remote?.close() }
        remote = null
    }

    @Synchronized
    override fun close() {
        closed = true
        drop()
    }
}

/**
 * Media3 [DataSource] that streams [path] from the NAS: each open (also after a seek) reads from the requested
 * position with [RemoteFs.openRead], so the file is never downloaded whole.
 */
@OptIn(UnstableApi::class)
class NasVideoDataSource(
    private val connection: NasVideoConnection,
    private val path: String,
    private val size: Long,
) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var stream: InputStream? = null
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val position = dataSpec.position
        if (position > size) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        val available = size - position
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(dataSpec.length, available)
        stream = connection.openRead(path, position)
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val input = stream ?: throw IOException("NAS video stream is not open")
        val read = input.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (read == -1) return C.RESULT_END_OF_INPUT
        remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try {
            stream?.close()
        } finally {
            stream = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    class Factory(private val connection: NasVideoConnection, private val path: String, private val size: Long) : DataSource.Factory {
        override fun createDataSource(): DataSource = NasVideoDataSource(connection, path, size)
    }
}
