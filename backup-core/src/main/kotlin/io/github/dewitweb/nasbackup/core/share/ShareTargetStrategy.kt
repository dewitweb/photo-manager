// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.share

import io.github.dewitweb.nasbackup.core.backup.ConflictPolicy
import io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.TargetPlan
import java.time.Instant

/**
 * The content and place the user approved for one shared copy. [folder] is the plain folder name inside [yearFolder]:
 * a day folder (eight digits first) or a month folder (`01` to `12`).
 */
data class ApprovedShare(val yearFolder: String, val folder: String, val name: String, val sha256: String, val modifiedAt: Instant?, val partId: String)

/**
 * Shared copies: `<sharedDir>/<yearFolder>/<folder>/<name>`. The folder is used as approved, because it can be an
 * existing folder that other people use too; only the file name is made safe.
 */
class ShareTargetStrategy(sharedDir: String) {
    private val sharedDir: String

    init {
        val normalized = RemotePaths.normalizeBaseDir(sharedDir)
        require(normalized.startsWith("/") && normalized != "/") { "sharedDir must be an absolute path below /" }
        require(ProtectedRemoteFs.plainAbsolutePath(normalized)) { "sharedDir must be a plain absolute path" }
        this.sharedDir = normalized
    }

    fun plan(share: ApprovedShare): TargetPlan {
        require(isDigits(share.yearFolder, YEAR_LENGTH)) { "yearFolder must be four digits" }
        requireValidFolder(share.folder, share.yearFolder)
        require(SHA256_HEX.matches(share.sha256)) { "sha256 must be 64 hex characters" }
        val path = RemotePaths.join(sharedDir, share.yearFolder, share.folder, safeFileName(share.name))
        return TargetPlan(
            path = path,
            conflictPolicy = ConflictPolicy.KEEP_BOTH,
            dedupeByContent = false,
            modifiedAt = share.modifiedAt,
            expectedSha256 = share.sha256,
            partId = share.partId,
            recoverReplace = false,
        )
    }

    private fun requireValidFolder(folder: String, yearFolder: String) {
        require(folder.isNotBlank()) { "folder must not be blank" }
        require(folder != "." && folder != "..") { "folder must not be '.' or '..'" }
        require(folder.none { it == '/' || it == '\\' || it == '\u0000' }) { "folder must be one plain path segment" }
        if (MONTH_FOLDER.matches(folder)) return
        require(folder.length >= DATE_LENGTH && isDigits(folder.take(DATE_LENGTH), DATE_LENGTH)) {
            "folder must start with eight digits"
        }
        require(folder.take(YEAR_LENGTH) == yearFolder) { "folder must start with the year of yearFolder" }
    }

    /** A name with the `.nas-backup-` prefix is taken by part and replace files, which would delete a shared file. */
    private fun safeFileName(name: String): String {
        val safe = RemotePaths.sanitizeSegment(name)
        return if (safe.startsWith(RESERVED_PREFIX, ignoreCase = true)) "_" + safe.drop(1) else safe
    }

    private fun isDigits(text: String, length: Int): Boolean =
        text.length == length && text.all { it in '0'..'9' }

    private companion object {
        const val YEAR_LENGTH = 4
        const val DATE_LENGTH = 8
        const val RESERVED_PREFIX = ".nas-backup-"
        val SHA256_HEX = Regex("[0-9A-Fa-f]{64}")
        val MONTH_FOLDER = Regex("0[1-9]|1[0-2]")
    }
}
