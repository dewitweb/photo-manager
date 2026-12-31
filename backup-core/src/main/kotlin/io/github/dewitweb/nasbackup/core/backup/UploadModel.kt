// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import java.io.IOException
import java.io.InputStream
import java.time.Instant

/** A local file to back up (photo, video or file from a chosen folder). [open] must return a fresh stream from the start each call. */
interface LocalFile {
    /** Stable identifier (e.g. MediaStore id or file path), used for bookkeeping by callers. */
    val id: String
    val name: String
    val size: Long
    /** Capture date for photos/videos, last-modified time for other files. */
    val capturedAt: Instant

    /** Path relative to the source folder ('/'-separated); for photos/videos usually just [name]. */
    val relativePath: String get() = name

    /**
     * Optional grouping folder(s) on the NAS for photos/videos, e.g. `Camera` or `WhatsApp/Video's`
     * ('/'-separated), placed before the year/month folders.
     */
    val category: String? get() = null

    fun open(): InputStream
}

/** Remembers which content (by SHA-256) is already on the NAS, so moved/renamed files are not uploaded twice. */
interface UploadIndex {
    fun findPath(sha256: String): String?

    fun candidates(sha256: String): List<String> = listOfNotNull(findPath(sha256))

    fun verifyCandidate(remote: RemoteFs, path: String, sha256: String, size: Long): Boolean = true

    /** [capturedAt] (epoch millis) is only used when no capture date is known yet for the same content; a known one is kept. */
    fun record(sha256: String, remotePath: String, size: Long, capturedAt: Long?)
}

class InMemoryUploadIndex : UploadIndex {
    private val entries = mutableMapOf<String, Pair<String, Long?>>()

    @Synchronized
    override fun findPath(sha256: String): String? = entries[sha256]?.first

    @Synchronized
    fun capturedAt(sha256: String): Long? = entries[sha256]?.second

    @Synchronized
    override fun record(sha256: String, remotePath: String, size: Long, capturedAt: Long?) {
        entries[sha256] = remotePath to (entries[sha256]?.second ?: capturedAt)
    }
}

sealed interface UploadResult {
    val remotePath: String
    val sha256: String

    /**
     * The file was transferred; [resumedFrom] > 0 when an earlier partial upload was continued and
     * [replacedPrevious] is true when an older version at the same path was replaced. [modifiedAtProblem] tells why
     * [TargetPlan.modifiedAt] could not be set; null when it was set or not asked for.
     */
    data class Uploaded(
        override val remotePath: String,
        override val sha256: String,
        val bytesSent: Long,
        val resumedFrom: Long,
        val replacedPrevious: Boolean = false,
        val managedModifiedAt: Long? = null,
        val modifiedAtProblem: String? = null,
    ) : UploadResult

    /** Identical content already exists on the NAS; nothing was transferred. */
    data class AlreadyPresent(override val remotePath: String, override val sha256: String) : UploadResult
}

/** The local file could not be read or changed while uploading. Retrying immediately will not help. */
open class LocalFileException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The local file does not have the content [TargetPlan.expectedSha256]; nothing was stored on the NAS. */
class UnexpectedContentException(message: String) : LocalFileException(message)
