// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Lists of NAS paths waiting to be restored, one file per request in [dir]. WorkManager input data is limited to
 * 10 KB, too small for a whole folder, so the worker only gets the id of the list.
 */
class RestoreQueue(private val dir: File) {
    fun add(paths: List<String>): String {
        val id = UUID.randomUUID().toString()
        write(id, paths)
        return id
    }

    /** The paths of request [id], or null when it is unknown (already finished). */
    fun load(id: String): List<String>? = file(id).takeIf { it.isFile }?.readLines()?.filter { it.isNotEmpty() }

    fun replace(id: String, paths: List<String>) = write(id, paths)

    /** The paths of all unfinished requests; a list removed while it is read counts as finished. */
    fun allPaths(): Set<String> = pathsOf(ids())

    /** The paths of requests [ids]; a list removed while it is read counts as finished. */
    fun pathsOf(ids: Collection<String>): Set<String> = ids.flatMapTo(HashSet()) { id ->
        try {
            load(id).orEmpty()
        } catch (_: IOException) {
            emptyList()
        }
    }

    /** Ids of all unfinished requests, oldest first. */
    fun ids(): List<String> = dir.listFiles { f -> f.name.endsWith(".txt") }.orEmpty()
        .sortedBy { it.lastModified() }
        .map { it.name.removeSuffix(".txt") }
        .filter { it.matches(ID) }

    fun remove(id: String) {
        file(id).delete()
        waitsFile(id).delete()
    }

    /**
     * How often the restore of [id] waited for an app update. Such waits use WorkManager retries but are no NAS
     * attempts, so they are kept apart from the retry budget for an unreachable NAS.
     */
    fun updateWaits(id: String): Int = try {
        waitsFile(id).takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: 0
    } catch (_: IOException) {
        0
    }

    fun addUpdateWait(id: String) {
        dir.mkdirs()
        waitsFile(id).writeText((updateWaits(id) + 1).toString())
    }

    private fun write(id: String, paths: List<String>) {
        dir.mkdirs()
        val tmp = File(dir, "$id.tmp")
        tmp.writeText(paths.filterNot { '\n' in it || '\r' in it }.joinToString("\n"))
        if (!tmp.renameTo(file(id))) {
            tmp.delete()
            error("Cannot save the restore list")
        }
    }

    private fun file(id: String): File {
        require(id.matches(ID)) { "invalid restore id" }
        return File(dir, "$id.txt")
    }

    private fun waitsFile(id: String): File {
        require(id.matches(ID)) { "invalid restore id" }
        return File(dir, "$id.waits")
    }

    private companion object {
        val ID = Regex("[0-9a-f-]{36}")
    }
}
