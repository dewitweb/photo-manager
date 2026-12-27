// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.share

import java.io.File
import java.util.UUID

/**
 * Temporary copies of NAS files for the share sheet, under [dir] (the only folder the FileProvider exposes). Each
 * share gets its own subfolder, so the files keep their original names. Copies older than [maxAgeMillis] are removed
 * by [cleanup], at app start.
 */
class ShareCache(
    val dir: File,
    private val maxAgeMillis: Long = DAY_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** A new, empty folder for one share. */
    fun newFolder(): File = File(dir, UUID.randomUUID().toString()).also { check(it.mkdirs()) { "Cannot create ${it.path}" } }

    /** A not yet used file in [folder] named like [name]; a second `a.jpg` becomes `a (2).jpg`. */
    fun target(folder: File, name: String): File {
        val safe = safeName(name)
        val base = safe.substringBeforeLast('.')
        val ext = safe.substringAfterLast('.', "").let { if (it.isEmpty() || base.isEmpty()) "" else ".$it" }
        val stem = if (ext.isEmpty()) safe else base
        return generateSequence(1) { it + 1 }
            .map { n -> File(folder, if (n == 1) "$stem$ext" else "$stem ($n)$ext") }
            .first { !it.exists() }
    }

    /** Removes shares older than the maximum age. */
    fun cleanup() {
        val limit = clock() - maxAgeMillis
        dir.listFiles().orEmpty().filter { it.lastModified() < limit }.forEach { it.deleteRecursively() }
    }

    companion object {
        const val DAY_MILLIS = 24L * 60 * 60 * 1000

        /** [name] without path separators or characters that receiving apps may reject. */
        fun safeName(name: String): String =
            name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimStart('.').ifEmpty { "bestand" }
    }
}
