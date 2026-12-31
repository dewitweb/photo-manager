// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [RemoteFs] shared by all "connections" to the same fake NAS.
 * Supports injecting a connection drop after a number of written bytes. As on a POSIX server, an open write handle keeps
 * writing to the same file after a rename, and to nothing visible after a delete.
 */
class FakeNas {
    val files = mutableMapOf<String, ByteArray>()
    val dirs = mutableSetOf("/")

    /** Times set with [RemoteFs.setModifiedAt]; other files have [Instant.EPOCH]. Writing to a file resets its time. */
    val modifiedTimes = mutableMapOf<String, Instant>()

    /** When set, [RemoteFs.setModifiedAt] fails with this, e.g. an [UnsupportedOperationException]. */
    var modifiedAtFailure: Exception? = null

    private class WriteHandle(var path: String?, var position: Int)

    private val writeHandles = ConcurrentHashMap.newKeySet<WriteHandle>()

    /** When set, the next writes fail once this many bytes were written in total, then the value is cleared. */
    var dropAfterBytes: Long? = null

    /** Folders that cannot be listed (e.g. no read permission for the backup account). */
    val unreadable = mutableSetOf<String>()

    /** Paths whose [RemoteFs.stat] fails (e.g. access denied). */
    val statErrors = mutableSetOf<String>()

    /** When > 0, the next connection attempts fail. */
    var failConnects = 0

    var connects = 0
        private set
    var bytesWritten = 0L
        private set

    fun connect(): RemoteFs {
        connects++
        if (failConnects > 0) {
            failConnects--
            throw RemoteFsException("NAS unreachable")
        }
        return Connection()
    }

    fun put(path: String, data: ByteArray) {
        mkdirs(path.substringBeforeLast('/').ifEmpty { "/" })
        files[path] = data
        modifiedTimes.remove(path)
    }

    private fun mkdirs(path: String) {
        var current = ""
        for (segment in path.split('/').filter { it.isNotEmpty() }) {
            current += "/$segment"
            dirs += current
        }
    }

    private inner class Connection : RemoteFs {
        private var broken = false

        private fun check() {
            if (broken) throw RemoteFsException("connection closed")
        }

        override fun stat(path: String): RemoteEntry? {
            check()
            if (path in statErrors) throw RemoteFsException("permission denied: $path")
            return entry(path)
        }

        private fun entry(path: String): RemoteEntry? {
            files[path]?.let { return RemoteEntry(path, path.substringAfterLast('/'), it.size.toLong(), false, modifiedTimes[path] ?: Instant.EPOCH) }
            if (path in dirs) return RemoteEntry(path, path.substringAfterLast('/'), 0, true, Instant.EPOCH)
            return null
        }

        override fun list(path: String): List<RemoteEntry> {
            check()
            if (path in unreadable) throw RemoteFsException("permission denied: $path")
            val prefix = path.trimEnd('/') + "/"
            val children = (files.keys + dirs).filter { it.startsWith(prefix) && it != prefix && !it.removePrefix(prefix).contains('/') }
            return children.mapNotNull { entry(it) }
        }

        override fun mkdirs(path: String) {
            check()
            this@FakeNas.mkdirs(path)
        }

        override fun openWrite(path: String, offset: Long): OutputStream {
            check()
            if (path.substringBeforeLast('/').ifEmpty { "/" } !in dirs) throw RemoteFsException("no such directory")
            val existing = if (offset == 0L) ByteArray(0) else files[path] ?: throw RemoteFsException("no such file")
            if (offset > existing.size) throw RemoteFsException("offset beyond end")
            files[path] = existing.copyOf(offset.toInt())
            modifiedTimes.remove(path)
            val handle = WriteHandle(path, offset.toInt()).also { writeHandles += it }
            return object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                override fun write(b: ByteArray, off: Int, len: Int) {
                    check()
                    val limit = dropAfterBytes
                    if (limit != null && bytesWritten + len > limit) {
                        val allowed = (limit - bytesWritten).toInt().coerceAtLeast(0)
                        append(b, off, allowed)
                        dropAfterBytes = null
                        broken = true
                        throw RemoteFsException("connection dropped")
                    }
                    append(b, off, len)
                }

                private fun append(b: ByteArray, off: Int, len: Int) {
                    handle.path?.let { current ->
                        val old = files[current] ?: ByteArray(0)
                        files[current] = old.copyOf(maxOf(old.size, handle.position + len)).also { b.copyInto(it, handle.position, off, off + len) }
                        modifiedTimes.remove(current)
                    }
                    handle.position += len
                    bytesWritten += len
                }

                override fun close() {
                    writeHandles -= handle
                }
            }
        }

        override fun openRead(path: String, offset: Long): InputStream {
            check()
            val data = files[path] ?: throw RemoteFsException("no such file: $path")
            return ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt())
        }

        override fun rename(from: String, to: String) {
            check()
            if (to in files || to in dirs) throw RemoteFsException("target exists")
            files[to] = files.remove(from) ?: throw RemoteFsException("no such file")
            modifiedTimes.remove(to)
            modifiedTimes.remove(from)?.let { modifiedTimes[to] = it }
            writeHandles.filter { it.path == from }.forEach { it.path = to }
        }

        override fun delete(path: String) {
            check()
            files.remove(path)
            dirs.remove(path)
            forget(path)
        }

        override fun removeFile(path: String) {
            check()
            files.remove(path) ?: throw RemoteFsException("no such file: $path")
            forget(path)
        }

        private fun forget(path: String) {
            modifiedTimes.remove(path)
            writeHandles.filter { it.path == path }.forEach { it.path = null }
        }

        override fun setModifiedAt(path: String, instant: Instant) {
            check()
            modifiedAtFailure?.let { throw it }
            if (path !in files) throw RemoteFsException("no such file: $path")
            modifiedTimes[path] = instant
        }

        override fun close() {
            broken = true
        }
    }
}
