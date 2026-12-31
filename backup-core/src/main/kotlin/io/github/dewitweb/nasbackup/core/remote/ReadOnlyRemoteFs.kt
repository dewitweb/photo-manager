// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

/**
 * [remote] for reading only: every change throws before it reaches the NAS. Written out without `by`, so that a function
 * added to [RemoteFs] later is not passed on by itself. Closing it does nothing: the connection belongs to the caller.
 */
class ReadOnlyRemoteFs(private val remote: RemoteFs) : RemoteFs {
    override fun stat(path: String): RemoteEntry? = remote.stat(path)

    override fun lstat(path: String): RemoteNode? = remote.lstat(path)

    override fun list(path: String): List<RemoteEntry> = remote.list(path)

    override fun openRead(path: String, offset: Long): InputStream = remote.openRead(path, offset)

    override fun mkdirs(path: String): Unit = refuse()

    override fun openWrite(path: String, offset: Long): OutputStream = refuse()

    override fun rename(from: String, to: String): Unit = refuse()

    override fun delete(path: String): Unit = refuse()

    override fun removeFile(path: String): Unit = refuse()

    override fun setModifiedAt(path: String, instant: Instant): Unit = refuse()

    override fun close() = Unit

    private fun refuse(): Nothing = throw UnsupportedOperationException("This NAS connection is for reading only")
}
