// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.remote.ChangeFailedException
import io.github.dewitweb.nasbackup.core.remote.ChangeRefusedException
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

/**
 * In-memory [RemoteFs] shared by all "connections" to the same fake NAS.
 * Supports injecting a connection drop after a number of written bytes, and a [Fault] on a single change.
 */
class FakeNas {
    val files = mutableMapOf<String, ByteArray>()
    val dirs = mutableSetOf("/")

    /** Symbolic links: the path of the link and the absolute path it points to, which may be missing. */
    val links = mutableMapOf<String, String>()

    /** Modification times of files and folders; [Instant.EPOCH] when not set. */
    val times = mutableMapOf<String, Instant>()

    /** The clock of the NAS. When set, writes and changes give files and folders this time. */
    var now: Instant? = null

    enum class Change { MOVE_FILE, MAKE_DIR, REMOVE_EMPTY_DIR, REMOVE_FILE }

    /** [REFUSED] changes nothing. A lost connection comes [LOST_BEFORE] or [LOST_AFTER] the NAS made the change. */
    enum class Fault { REFUSED, LOST_BEFORE, LOST_AFTER }

    /** What goes wrong with the next change of each kind; used once. */
    val faults = mutableMapOf<Change, Fault>()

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
        touch(path)
    }

    private fun touch(path: String) {
        now?.let { times[path] = it }
    }

    private fun parent(path: String) = path.substringBeforeLast('/').ifEmpty { "/" }

    private fun exists(path: String) = path in files || path in dirs || path in links

    /** [path] with its links followed; a link as the last part only with [last]. */
    private fun follow(path: String, last: Boolean = true, hops: Int = 0): String {
        if (links.isEmpty()) return path
        if (hops > MAX_LINKS) throw RemoteFsException("too many links: $path")
        val parts = path.split('/').filter { it.isNotEmpty() }
        var current = ""
        for ((i, part) in parts.withIndex()) {
            current += "/$part"
            val target = links[current] ?: continue
            if (i == parts.lastIndex && !last) break
            return follow((listOf(target.trimEnd('/')) + parts.drop(i + 1)).joinToString("/"), last, hops + 1)
        }
        return current.ifEmpty { "/" }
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
            return entry(path, follow(path))
        }

        private fun entry(path: String, real: String): RemoteEntry? {
            val name = path.substringAfterLast('/')
            val time = times[real] ?: Instant.EPOCH
            files[real]?.let { return RemoteEntry(path, name, it.size.toLong(), false, time) }
            if (real in dirs) return RemoteEntry(path, name, 0, true, time)
            if (real in links) return RemoteEntry(path, name, 0, false, time)
            return null
        }

        override fun lstat(path: String): RemoteNode? {
            check()
            if (path in statErrors) throw RemoteFsException("permission denied: $path")
            val real = follow(path, last = false)
            val type = when (real) {
                in links -> RemoteNodeType.SYMLINK
                in files -> RemoteNodeType.FILE
                in dirs -> RemoteNodeType.DIRECTORY
                else -> return null
            }
            return RemoteNode(type, files[real]?.size?.toLong() ?: 0, times[real] ?: Instant.EPOCH)
        }

        override fun list(path: String): List<RemoteEntry> {
            check()
            if (path in unreadable) throw RemoteFsException("permission denied: $path")
            val prefix = follow(path).trimEnd('/') + "/"
            val children = (files.keys + dirs + links.keys)
                .filter { it.startsWith(prefix) && it != prefix && !it.removePrefix(prefix).contains('/') }
            return children.mapNotNull { entry(path.trimEnd('/') + "/" + it.removePrefix(prefix), it) }
        }

        override fun mkdirs(path: String) {
            check()
            this@FakeNas.mkdirs(path)
        }

        override fun openWrite(path: String, offset: Long): OutputStream {
            check()
            return openWriteReal(follow(path), offset)
        }

        private fun openWriteReal(path: String, offset: Long): OutputStream {
            if (path.substringBeforeLast('/').ifEmpty { "/" } !in dirs) throw RemoteFsException("no such directory")
            val existing = if (offset == 0L) ByteArray(0) else files[path] ?: throw RemoteFsException("no such file")
            if (offset > existing.size) throw RemoteFsException("offset beyond end")
            if (path !in files) touch(parent(path))
            files[path] = existing.copyOf(offset.toInt())
            touch(path)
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
                    val buf = ByteArrayOutputStream()
                    buf.write(files[path] ?: ByteArray(0))
                    buf.write(b, off, len)
                    files[path] = buf.toByteArray()
                    bytesWritten += len
                }
            }
        }

        override fun openRead(path: String, offset: Long): InputStream {
            check()
            val data = files[follow(path)] ?: throw RemoteFsException("no such file: $path")
            return ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt())
        }

        override fun rename(from: String, to: String) {
            check()
            if (exists(to)) throw RemoteFsException("target exists")
            files[to] = files.remove(from) ?: throw RemoteFsException("no such file")
            times.remove(from)?.let { times[to] = it }
        }

        override fun delete(path: String) {
            check()
            files.remove(path)
            dirs.remove(path)
            links.remove(path)
            times.remove(path)
        }

        override fun removeFile(path: String) = change(Change.REMOVE_FILE) {
            val real = follow(path, last = false)
            files.remove(real) ?: links.remove(real) ?: throw RemoteFsException("no such file: $path")
            times.remove(real)
            touch(parent(real))
        }

        override fun moveFile(from: String, to: String) {
            if (lstat(to) != null) throw ChangeRefusedException("target exists: $to")
            change(Change.MOVE_FILE) {
                val source = follow(from, last = false)
                val target = follow(to, last = false)
                if (parent(target) !in dirs) throw ChangeFailedException("no such directory: $to")
                val data = files.remove(source)
                // Like a real server this moves a link itself. Moving a folder is not supported here.
                if (data != null) files[target] = data
                else links[target] = links.remove(source) ?: throw ChangeFailedException("no such file: $from")
                times.remove(source)?.let { times[target] = it }
                touch(parent(source))
                touch(parent(target))
            }
        }

        override fun makeDir(path: String) = change(Change.MAKE_DIR) {
            val real = follow(path, last = false)
            if (exists(real)) throw ChangeFailedException("already exists: $path")
            if (parent(real) !in dirs) throw ChangeFailedException("no such directory: $path")
            dirs += real
            touch(real)
            touch(parent(real))
        }

        override fun removeEmptyDir(path: String) = change(Change.REMOVE_EMPTY_DIR) {
            val real = follow(path, last = false)
            if (real !in dirs) throw ChangeFailedException("not a folder: $path")
            if ((files.keys + dirs + links.keys).any { it.startsWith("$real/") }) throw ChangeFailedException("not empty: $path")
            dirs -= real
            times.remove(real)
            touch(parent(real))
        }

        private fun change(kind: Change, request: () -> Unit) {
            check()
            val fault = faults.remove(kind)
            if (fault == Fault.REFUSED) {
                throw if (kind == Change.REMOVE_FILE) RemoveRefusedException("refused") else ChangeRefusedException("refused")
            }
            if (fault == Fault.LOST_BEFORE) lose()
            request()
            if (fault == Fault.LOST_AFTER) lose()
        }

        private fun lose(): Nothing {
            broken = true
            throw RemoteFsException("connection lost")
        }

        override fun close() {
            broken = true
        }
    }

    private companion object {
        const val MAX_LINKS = 20
    }
}
