// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.media.DB_BACKUP_DIR
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import io.github.dewitweb.nasbackup.core.media.NasBrowser
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import java.io.IOException

/** Immutable identity of a durable run. The caller validates the host pin and settings for every operation. */
data class NasIndexBinding(val scope: String, val photoRoot: String, val selectedRoot: String, val generation: Long)

data class NasIndexFolder(val path: String, val folders: List<String>, val files: List<String>)

data class NasIndexFile(val path: String, val node: RemoteNode, val sha256: String)

enum class NasIndexProblem { BINDING_CHANGED, INVALID_PATH, UNSUPPORTED, UNREADABLE, CHANGED }

sealed interface NasIndexResult<out T> {
    data class Done<T>(val value: T) : NasIndexResult<T>
    data class Incomplete(val path: String, val problem: NasIndexProblem) : NasIndexResult<Nothing>
}

/**
 * Blocking one-directory and one-file operations. The caller owns the connection, closes it on cancellation or stall,
 * rechecks the binding before publication, and atomically checkpoints directory children or a completed file.
 * No result authorizes a deletion or establishes current backup safety.
 */
class NasIndexScan(
    private val remote: RemoteFs,
    private val binding: NasIndexBinding,
    private val current: (NasIndexBinding) -> Boolean,
    private val checkCancelled: () -> Unit = {},
    private val progress: (Long, Long) -> Unit = { _, _ -> },
) {
    fun listFolder(path: String): NasIndexResult<NasIndexFolder> = attempt(path) {
        requireInSelection(path)
        val before = chain(path, RemoteNodeType.DIRECTORY)
        val folders = mutableListOf<String>()
        val files = mutableListOf<String>()
        val names = HashSet<String>()
        for (entry in remote.list(path)) {
            check()
            val name = entry.name
            if (!validSegment(name) || !names.add(name) || entry.path != child(path, name)) {
                fail(path, NasIndexProblem.INVALID_PATH)
            }
            if (ignored(name)) continue
            val node = inspect(entry.path)
            when (node.type) {
                RemoteNodeType.DIRECTORY -> folders += entry.path
                RemoteNodeType.FILE -> if (MediaTypes.kindOf(name) != null) files += entry.path
                else -> fail(entry.path, NasIndexProblem.UNSUPPORTED)
            }
        }
        if (chain(path, RemoteNodeType.DIRECTORY) != before) fail(path, NasIndexProblem.CHANGED)
        check()
        NasIndexFolder(path, folders, files)
    }

    fun hashFile(path: String): NasIndexResult<NasIndexFile> = attempt(path) {
        requireInSelection(path)
        if (path == binding.selectedRoot || MediaTypes.kindOf(path.substringAfterLast('/')) == null) {
            fail(path, NasIndexProblem.INVALID_PATH)
        }
        val before = chain(path, RemoteNodeType.FILE)
        val file = before.last()
        val size = file.size ?: fail(path, NasIndexProblem.UNSUPPORTED)
        if (size < 0) fail(path, NasIndexProblem.UNSUPPORTED)
        val hash = remote.openRead(path).use { input ->
            Sha256.of(input) { bytes ->
                check()
                if (bytes > size) fail(path, NasIndexProblem.CHANGED)
                progress(bytes, size)
            }
        }
        if (hash.bytes != size || chain(path, RemoteNodeType.FILE) != before) fail(path, NasIndexProblem.CHANGED)
        check()
        NasIndexFile(path, file, hash.hex)
    }

    private inline fun <T> attempt(path: String, block: () -> T): NasIndexResult<T> = try {
        check()
        NasIndexResult.Done(block())
    } catch (e: Incomplete) {
        NasIndexResult.Incomplete(e.path, e.problem)
    } catch (_: UnsupportedOperationException) {
        NasIndexResult.Incomplete(path, NasIndexProblem.UNSUPPORTED)
    } catch (_: IOException) {
        NasIndexResult.Incomplete(path, NasIndexProblem.UNREADABLE)
    } catch (_: SecurityException) {
        NasIndexResult.Incomplete(path, NasIndexProblem.UNREADABLE)
    }

    private fun check() {
        checkCancelled()
        if (!current(binding)) fail(binding.selectedRoot, NasIndexProblem.BINDING_CHANGED)
    }

    private fun requireInSelection(path: String) {
        if (!validPath(binding.photoRoot) || !validPath(binding.selectedRoot) || !validPath(path) ||
            !under(binding.selectedRoot, binding.photoRoot) || !under(path, binding.selectedRoot) ||
            path.removePrefix(binding.photoRoot).split('/').filter { it.isNotEmpty() }.any { ignored(it) }
        ) fail(path, NasIndexProblem.INVALID_PATH)
    }

    private fun chain(path: String, lastType: RemoteNodeType): List<RemoteNode> {
        val paths = mutableListOf("/")
        var prefix = ""
        for (segment in path.split('/').filter { it.isNotEmpty() }) {
            prefix += "/$segment"
            paths += prefix
        }
        return paths.mapIndexed { index, part ->
            val node = inspect(part)
            val expected = if (index == paths.lastIndex) lastType else RemoteNodeType.DIRECTORY
            if (node.type != expected || node.modifiedAt == null) fail(part, NasIndexProblem.UNSUPPORTED)
            node
        }
    }

    private fun inspect(path: String): RemoteNode {
        check()
        return remote.lstat(path) ?: fail(path, NasIndexProblem.CHANGED)
    }

    private fun fail(path: String, problem: NasIndexProblem): Nothing = throw Incomplete(path, problem)

    private class Incomplete(val path: String, val problem: NasIndexProblem) : RuntimeException()

    private companion object {
        fun validSegment(value: String) = value.isNotEmpty() && value != "." && value != ".." &&
            value.none { it == '/' || it == '\\' || it == '\u0000' }

        fun ignored(name: String) = NasBrowser.isHidden(name) || name == DB_BACKUP_DIR

        fun validPath(path: String): Boolean = path == "/" ||
            path.startsWith("/") && path.substring(1).split('/').all(::validSegment)

        fun under(path: String, root: String): Boolean =
            path == root || if (root == "/") path.startsWith("/") else path.startsWith("$root/")

        fun child(parent: String, name: String) = if (parent == "/") "/$name" else "$parent/$name"
    }
}
