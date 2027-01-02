// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import java.io.IOException
import java.io.OutputStream

/** An individual backup file cannot be changed without affecting an indexed original. */
class ProtectedOriginalException(path: String) : IOException("Indexed original is protected: $path")

/**
 * Restricts automatic backup mutations. [blocked] must query the durable ledger while the caller holds the same
 * NAS mutex used to publish discoveries. With [descendants] true, a protected path below [path] also blocks.
 * This wrapper is not used for explicit user deletion.
 */
class ProtectedRemoteFs(
    private val delegate: RemoteFs,
    private val blocked: (path: String, descendants: Boolean) -> Boolean,
) : RemoteFs by delegate {
    override fun mkdirs(path: String) {
        checkPath(path, descendants = false)
        delegate.mkdirs(path)
    }

    override fun openWrite(path: String, offset: Long): OutputStream {
        checkPath(path, descendants = true)
        return delegate.openWrite(path, offset)
    }

    override fun rename(from: String, to: String) {
        checkPath(from, descendants = true)
        checkPath(to, descendants = true)
        delegate.rename(from, to)
    }

    override fun delete(path: String) {
        checkPath(path, descendants = true)
        delegate.delete(path)
    }

    override fun removeFile(path: String) {
        checkPath(path, descendants = true)
        delegate.removeFile(path)
    }

    override fun moveFile(from: String, to: String) {
        checkPath(from, descendants = true)
        checkPath(to, descendants = true)
        delegate.moveFile(from, to)
    }

    override fun makeDir(path: String) {
        checkPath(path, descendants = false)
        delegate.makeDir(path)
    }

    override fun removeEmptyDir(path: String) {
        checkPath(path, descendants = true)
        delegate.removeEmptyDir(path)
    }

    private fun checkPath(path: String, descendants: Boolean) {
        if (!plainAbsolutePath(path) || blocked(path, descendants)) throw ProtectedOriginalException(path)
        // A lexical ledger cannot protect aliases reached through links. Missing suffixes may be created later.
        var current = ""
        val segments = path.removePrefix("/").split('/')
        for ((i, part) in segments.withIndex()) {
            current += "/$part"
            val node = delegate.lstat(current) ?: break
            val expectedDirectory = i < segments.lastIndex
            if (node.type == RemoteNodeType.SYMLINK || node.type == RemoteNodeType.OTHER ||
                node.type == RemoteNodeType.UNKNOWN || expectedDirectory && node.type != RemoteNodeType.DIRECTORY
            ) throw ProtectedOriginalException(path)
        }
    }

    companion object {
        fun plainAbsolutePath(path: String): Boolean =
            path == "/" || path.startsWith("/") && path.substring(1).split('/').all {
                it.isNotEmpty() && it != "." && it != ".." && '\\' !in it && '\u0000' !in it
            }

        /** Segment-aware containment; both inputs must be validated absolute paths. */
        fun atOrUnder(path: String, base: String): Boolean =
            path == base || if (base == "/") path.startsWith("/") else path.startsWith("$base/")
    }
}
