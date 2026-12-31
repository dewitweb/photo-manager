// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import java.time.Instant
import java.time.ZoneId

/** What to do when the target path already holds different content. */
enum class ConflictPolicy {
    /** Different content means a different file: keep both, add ` (1)` to the new one. */
    KEEP_BOTH,

    /** Safely replace the older version of the same local file ([OwnCopy]); any other content is kept, as with [KEEP_BOTH]. */
    REPLACE,
}

/**
 * The recorded NAS copy of the older version of a local file: the file at [path] with content [sha256]. [isOnlyUser] tells,
 * right before it is replaced, whether no other local file has its copy there: an earlier upload of the same run may have
 * changed that.
 */
class OwnCopy(val path: String, val sha256: String, val isOnlyUser: () -> Boolean)

/**
 * Where and how a local file is stored on the NAS.
 * [dedupeByContent] allows skipping the upload when identical content is known elsewhere on the NAS.
 * [ownCopy] is what [ConflictPolicy.REPLACE] may replace; [path] is used when it may not.
 *
 * The other fields are for writing into a folder that others use too; their defaults suit a normal backup:
 * - [modifiedAt]: file time for a newly uploaded file. A file that is already there keeps its time.
 * - [expectedSha256]: the only content that may be uploaded; anything else gives [UnexpectedContentException].
 * - [partId]: names the `.part` file after this upload instead of its content, so that two phones never write to the same
 *   one. Keep it the same between attempts to resume.
 * - [recoverReplace]: false leaves an interrupted replace alone: it may be a running one of another phone.
 */
data class TargetPlan(
    val path: String,
    val conflictPolicy: ConflictPolicy,
    val dedupeByContent: Boolean,
    val ownCopy: OwnCopy? = null,
    val modifiedAt: Instant? = null,
    val expectedSha256: String? = null,
    val partId: String? = null,
    val recoverReplace: Boolean = true,
) {
    init {
        require(conflictPolicy != ConflictPolicy.REPLACE || ownCopy != null) { "Only a known own copy can be replaced" }
        require(conflictPolicy != ConflictPolicy.REPLACE || recoverReplace) { "A replace must recover an interrupted one" }
        require(partId == null || PART_ID.matches(partId)) { "partId must be 1 to 64 letters, digits or hyphens" }
    }

    private companion object {
        val PART_ID = Regex("[A-Za-z0-9-]{1,64}")
    }
}

fun interface TargetStrategy {
    fun plan(file: LocalFile): TargetPlan
}

/** Photos and videos: `<baseDir>/[<category>/]yyyy/MM/<name>` by capture date in [zone]. */
class DateTargetStrategy(baseDir: String, private val zone: ZoneId = ZoneId.systemDefault()) : TargetStrategy {
    private val baseDir = RemotePaths.normalizeBaseDir(baseDir)

    override fun plan(file: LocalFile): TargetPlan {
        val date = file.capturedAt.atZone(zone)
        val category = file.category.orEmpty().split('/').filter { it.isNotBlank() }.map(RemotePaths::sanitizeSegment)
        val path = RemotePaths.join(
            baseDir,
            *category.toTypedArray(),
            date.year.toString().padStart(4, '0'),
            date.monthValue.toString().padStart(2, '0'),
            RemotePaths.sanitizeSegment(file.name),
        )
        return TargetPlan(path, ConflictPolicy.KEEP_BOTH, dedupeByContent = true)
    }

    companion object {
        /**
         * The category folder of a photo/video at [path] under [baseDir]: the first folder below [baseDir], unless that
         * is a year folder (`<baseDir>/yyyy/MM/<name>` has no category). Null when [path] is not inside [baseDir].
         */
        fun categoryOf(baseDir: String, path: String): String? {
            val root = RemotePaths.normalizeBaseDir(baseDir).trimEnd('/') + "/"
            if (!path.startsWith(root)) return null
            val first = path.removePrefix(root).split('/').filter { it.isNotEmpty() }.dropLast(1).firstOrNull() ?: return null
            return first.takeUnless { it.length == 4 && it.all(Char::isDigit) }
        }
    }
}

/**
 * Chosen folders: `<baseDir>/<folderName>/<relative path on the phone>`. A path alone never proves that the NAS file there
 * is an older version of the same file, so replacing is up to a caller that knows the [OwnCopy].
 * Names are made safe injectively, so two different local files never share one NAS path.
 */
class MirrorTargetStrategy(baseDir: String, folderName: String) : TargetStrategy {
    private val root = RemotePaths.join(RemotePaths.normalizeBaseDir(baseDir), RemotePaths.sanitizeSegmentUnique(folderName))

    override fun plan(file: LocalFile): TargetPlan {
        val segments = file.relativePath.split('/').filter { it.isNotEmpty() }
        require(segments.isNotEmpty()) { "relativePath must not be empty" }
        require(segments.none { it == "." || it == ".." }) { "relativePath must not contain '.' or '..'" }
        val path = RemotePaths.join(root, *segments.map(RemotePaths::sanitizeSegmentUnique).toTypedArray())
        return TargetPlan(path, ConflictPolicy.KEEP_BOTH, dedupeByContent = false)
    }
}
