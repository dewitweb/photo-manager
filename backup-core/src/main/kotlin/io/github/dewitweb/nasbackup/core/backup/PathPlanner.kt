package io.github.dewitweb.nasbackup.core.backup

import java.time.Instant
import java.time.ZoneId

/**
 * Decides where a media file is stored on the NAS: `<baseDir>/<yyyy>/<MM>/<safe file name>`.
 *
 * Pure and deterministic so it can be shared between Android and a future desktop client.
 */
class PathPlanner(
    baseDir: String,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val baseDir: String = normalizeBaseDir(baseDir)

    /** Target directory for a file captured at [capturedAt]. */
    fun directoryFor(capturedAt: Instant): String {
        val date = capturedAt.atZone(zone)
        val year = date.year.toString().padStart(4, '0')
        val month = date.monthValue.toString().padStart(2, '0')
        return joinPath(baseDir, year, month)
    }

    /** Full target path, without conflict resolution. */
    fun pathFor(capturedAt: Instant, originalName: String): String =
        joinPath(directoryFor(capturedAt), sanitizeFileName(originalName))

    /**
     * Returns a path in the target directory that is not taken according to [isTaken],
     * appending ` (1)`, ` (2)`, … before the extension when needed.
     */
    fun resolveConflict(path: String, isTaken: (String) -> Boolean): String {
        if (!isTaken(path)) return path
        val slash = path.lastIndexOf('/')
        val dir = path.substring(0, slash + 1)
        val (stem, ext) = splitExtension(path.substring(slash + 1))
        var counter = 1
        while (counter < MAX_CONFLICT_SUFFIX) {
            val candidate = "$dir$stem ($counter)$ext"
            if (!isTaken(candidate)) return candidate
            counter++
        }
        throw IllegalStateException("No free name found for $path after $MAX_CONFLICT_SUFFIX attempts")
    }

    companion object {
        private const val MAX_CONFLICT_SUFFIX = 10_000
        private const val MAX_NAME_BYTES = 255
        private const val FALLBACK_NAME = "unnamed"
        private val ILLEGAL_CHARS = Regex("""[\\/:*?"<>|\p{Cntrl}]""")

        /**
         * Makes a single path segment safe for DSM shares (SMB-compatible names):
         * replaces illegal characters, strips trailing dots/spaces and limits the length to 255 UTF-8 bytes.
         */
        fun sanitizeFileName(name: String): String {
            var cleaned = ILLEGAL_CHARS.replace(name, "_").trim().trimEnd('.', ' ')
            if (cleaned.isEmpty() || cleaned.all { it == '.' }) cleaned = FALLBACK_NAME
            return truncateUtf8(cleaned)
        }

        private fun truncateUtf8(name: String): String {
            if (name.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) return name
            val (stem, ext) = splitExtension(name)
            val budget = MAX_NAME_BYTES - ext.toByteArray(Charsets.UTF_8).size
            val sb = StringBuilder()
            var used = 0
            var i = 0
            while (i < stem.length) {
                val cp = stem.codePointAt(i)
                val chars = Character.toChars(cp)
                val bytes = String(chars).toByteArray(Charsets.UTF_8).size
                if (used + bytes > budget) break
                sb.append(chars)
                used += bytes
                i += chars.size
            }
            return sb.toString().trimEnd('.', ' ').ifEmpty { FALLBACK_NAME } + ext
        }

        private fun splitExtension(name: String): Pair<String, String> {
            val dot = name.lastIndexOf('.')
            return if (dot <= 0 || name.length - dot > 10) name to "" else name.substring(0, dot) to name.substring(dot)
        }

        private fun normalizeBaseDir(dir: String): String {
            require(dir.isNotBlank()) { "baseDir must not be blank" }
            val segments = dir.split('/').filter { it.isNotEmpty() }
            require(segments.none { it == "." || it == ".." }) { "baseDir must not contain '.' or '..' segments" }
            return (if (dir.startsWith("/")) "/" else "") + segments.joinToString("/")
        }

        private fun joinPath(vararg parts: String): String =
            parts.filter { it.isNotEmpty() }.joinToString("/").replace(Regex("/+"), "/")
    }
}
