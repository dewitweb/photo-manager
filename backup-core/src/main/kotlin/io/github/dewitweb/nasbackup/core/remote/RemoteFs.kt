// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

/** Metadata of a file or directory on the NAS. */
data class RemoteEntry(
    val path: String,
    val name: String,
    val size: Long,
    val isDirectory: Boolean,
    val modifiedAt: Instant?,
    /** Only from [RemoteFs.list], which does not follow links: a symbolic link, never also [isDirectory]. */
    val isLink: Boolean = false,
)

enum class RemoteNodeType { FILE, DIRECTORY, SYMLINK, OTHER, UNKNOWN }

/** Attributes of the path itself, without following its final component. Missing attributes stay null. */
data class RemoteNode(val type: RemoteNodeType, val size: Long?, val modifiedAt: Instant?)

/**
 * Minimal remote file system used by the sync engine. Implementations are blocking;
 * callers run them on an I/O dispatcher. Paths are absolute, '/'-separated.
 */
interface RemoteFs : AutoCloseable {
    /** Returns the entry at [path], or null if it does not exist. */
    fun stat(path: String): RemoteEntry?

    /**
     * Inspects the final component without following it. Unsupported implementations must throw rather than use stat.
     * This does not prevent another party changing components between inspection and a later operation.
     */
    fun lstat(path: String): RemoteNode? = throw UnsupportedOperationException("No no-follow inspection")

    /** Lists the direct children of directory [path] (without `.` and `..`). */
    fun list(path: String): List<RemoteEntry>

    /** Creates [path] and all missing parent directories. */
    fun mkdirs(path: String)

    /**
     * Opens [path] for writing starting at [offset]. Offset 0 creates or truncates the file;
     * a positive offset appends to an existing partial file (used to resume uploads).
     */
    fun openWrite(path: String, offset: Long = 0): OutputStream

    /** Opens [path] for reading starting at [offset]. */
    fun openRead(path: String, offset: Long = 0): InputStream

    /** Renames [from] to [to]. Fails if [to] already exists. */
    fun rename(from: String, to: String)

    /** Deletes a file or an empty directory. Does nothing if [path] does not exist. */
    fun delete(path: String)

    /**
     * Removes the file [path] and returns only when the NAS acknowledged the remove. Throws when the file is not there,
     * is a folder or the NAS refuses; there is no existence check first, so a remove is never assumed. Only
     * [RemoveRefusedException] tells that nothing was removed; after any other failure the NAS may still have done it.
     */
    fun removeFile(path: String): Unit = throw UnsupportedOperationException("This NAS connection cannot confirm a remove")

    /** Sets the modification time of the existing file [path], in whole seconds. */
    fun setModifiedAt(path: String, instant: Instant): Unit =
        throw UnsupportedOperationException("This NAS connection cannot set a file time")
}

open class RemoteFsException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The NAS answered the remove itself with a refusal that proves nothing was removed: no permission, or not supported. */
class RemoveRefusedException(message: String, cause: Throwable? = null) : RemoteFsException(message, cause)

class AuthenticationFailedException(message: String, cause: Throwable? = null) : RemoteFsException(message, cause)

/** The NAS presented a host key that has not been confirmed yet (first connection). */
class UnknownHostKeyException(val fingerprint: String) :
    RemoteFsException("Unknown host key $fingerprint; confirm it before connecting")

/** The NAS presented a different host key than the pinned one (possible man-in-the-middle). */
class HostKeyMismatchException(val expected: String, val actual: String) :
    RemoteFsException("Host key mismatch: expected $expected but got $actual")
