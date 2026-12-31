// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import java.text.Normalizer

/** Path helpers for the NAS: safe names, normalized base directories and conflict-free names. */
object RemotePaths {
    private const val MAX_CONFLICT_SUFFIX = 10_000
    private const val MAX_NAME_BYTES = 255
    private const val FALLBACK_NAME = "unnamed"
    private const val UNIQUE_HASH_CHARS = 8
    private val CONFLICT_COUNTER = Regex("[1-9][0-9]{0,3}")
    private val ILLEGAL_CHARS = Regex("""[\\/:*?"<>|\p{Cntrl}]""")

    /**
     * Makes a single path segment safe for DSM shares (SMB-compatible names):
     * replaces illegal characters, strips trailing dots/spaces and limits the length to 255 UTF-8 bytes.
     */
    fun sanitizeSegment(name: String): String {
        var cleaned = ILLEGAL_CHARS.replace(name, "_").trim().trimEnd('.', ' ')
        if (cleaned.isEmpty() || cleaned.all { it == '.' }) cleaned = FALLBACK_NAME
        return truncateUtf8(cleaned)
    }

    /**
     * Like [sanitizeSegment], but distinct inputs always give distinct outputs: when a name has to be changed,
     * a short hash of the original name is appended (`a:b.txt` → `a_b~1f2e3d4c.txt`), so `a:b.txt` and `a?b.txt`
     * never end up at the same NAS path. Used where a collision would replace another file.
     */
    fun sanitizeSegmentUnique(name: String): String {
        val safe = sanitizeSegment(name)
        if (safe == name) return safe
        val suffix = "~" + Sha256.of(name.toByteArray(Charsets.UTF_8)).take(UNIQUE_HASH_CHARS)
        val (stem, ext) = splitExtension(safe)
        return truncateStem(stem, MAX_NAME_BYTES - utf8Size(suffix) - utf8Size(ext)) + suffix + ext
    }

    /** Validates a configured base directory and normalizes duplicate/trailing slashes. */
    fun normalizeBaseDir(dir: String): String {
        require(dir.isNotBlank()) { "baseDir must not be blank" }
        val segments = dir.split('/').filter { it.isNotEmpty() }
        require(segments.none { it == "." || it == ".." }) { "baseDir must not contain '.' or '..' segments" }
        return (if (dir.startsWith("/")) "/" else "") + segments.joinToString("/")
    }

    /**
     * Whether two NAS folders are the same or one contains the other. Ignores case and Unicode form, as SMB and DSM shares
     * can. True when either is not an absolute folder below `/`: such a folder is never known to be apart.
     */
    fun overlap(a: String, b: String): Boolean = isAtOrBelow(a, b) || isAtOrBelow(b, a)

    /** Whether [path] is [base] or lies below it, by the rules of [overlap]; also true when either is invalid. */
    fun isAtOrBelow(path: String, base: String): Boolean {
        val p = comparable(path) ?: return true
        val b = comparable(base) ?: return true
        return p == b || p.startsWith("$b/")
    }

    private fun comparable(path: String): String? {
        if (!path.startsWith("/") || '\u0000' in path) return null
        val normalized = try {
            normalizeBaseDir(path)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (normalized == "/") return null
        // Per character, both ways: equal for every pair that String.equals(ignoreCase = true) takes as equal.
        val folded = nfc(normalized).map { it.uppercaseChar().lowercaseChar() }.joinToString("")
        return nfc(folded)
    }

    private fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)

    fun join(vararg parts: String): String =
        parts.filter { it.isNotEmpty() }.joinToString("/").replace(Regex("/+"), "/")

    fun parent(path: String): String = path.substringBeforeLast('/', "").ifEmpty { "/" }

    /**
     * Returns [path] if it is not taken according to [isTaken], otherwise the first free variant
     * with ` (1)`, ` (2)`, … before the extension.
     */
    fun resolveConflict(path: String, isTaken: (String) -> Boolean): String {
        if (!isTaken(path)) return path
        val slash = path.lastIndexOf('/')
        val dir = path.substring(0, slash + 1)
        val (stem, ext) = splitExtension(path.substring(slash + 1))
        for (counter in 1 until MAX_CONFLICT_SUFFIX) {
            val candidate = "$dir$stem ($counter)$ext"
            if (!isTaken(candidate)) return candidate
        }
        throw IllegalStateException("No free name found for $path after $MAX_CONFLICT_SUFFIX attempts")
    }

    /** Whether [candidate] is [path] or a name [resolveConflict] can give instead of it. */
    fun isConflictVariant(path: String, candidate: String): Boolean {
        if (candidate == path) return true
        val slash = path.lastIndexOf('/')
        val (stem, ext) = splitExtension(path.substring(slash + 1))
        val counter = candidate.removeSurrounding(path.substring(0, slash + 1) + "$stem (", ")$ext")
        return counter != candidate && CONFLICT_COUNTER.matches(counter)
    }

    private fun truncateUtf8(name: String): String {
        if (utf8Size(name) <= MAX_NAME_BYTES) return name
        val (stem, ext) = splitExtension(name)
        return truncateStem(stem, MAX_NAME_BYTES - utf8Size(ext)).ifEmpty { FALLBACK_NAME } + ext
    }

    private fun truncateStem(stem: String, budget: Int): String {
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < stem.length) {
            val chars = Character.toChars(stem.codePointAt(i))
            val bytes = utf8Size(String(chars))
            if (used + bytes > budget) break
            sb.append(chars)
            used += bytes
            i += chars.size
        }
        return sb.toString().trimEnd('.', ' ')
    }

    private fun utf8Size(s: String) = s.toByteArray(Charsets.UTF_8).size

    private fun splitExtension(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0 || name.length - dot > 10) name to "" else name.substring(0, dot) to name.substring(dot)
    }
}
