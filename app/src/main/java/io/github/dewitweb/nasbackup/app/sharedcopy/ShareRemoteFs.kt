// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import io.github.dewitweb.nasbackup.core.backup.LocalFile
import io.github.dewitweb.nasbackup.core.backup.ProtectedOriginalException
import io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException

/** Ends one copy with [problem]. Not an [IOException]: the upload would report that as an unreadable local file. */
internal class ShareRefused(val problem: ShareProblem) : IllegalStateException("Shared copy refused: $problem")

/** The final rename failed and there is a file at its target now: another phone took the name, or this rename did succeed. */
internal class NameTakenException(path: String, cause: RemoteFsException) : RemoteFsException("The name was taken: $path", cause)

/**
 * Ends the blocking work of one copy between two steps once [active] is false: no NAS call is cut off halfway, and each
 * ends within the time limit of the connection. After the final rename the copy is finished, so then it no longer stops.
 */
internal class StopCheck(private val active: () -> Boolean) {
    @Volatile
    var finished = false

    fun check() {
        if (!finished && !active()) throw CancellationException("Sharing was stopped")
    }

    fun watch(file: LocalFile): LocalFile = object : LocalFile by file {
        override fun open(): InputStream = watch(file.open())
    }

    fun watch(input: InputStream): InputStream = object : FilterInputStream(input) {
        override fun read(): Int = check().let { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = check().let { super.read(b, off, len) }
    }

    fun watch(out: OutputStream): OutputStream = object : FilterOutputStream(out) {
        override fun write(b: Int) = check().let { out.write(b) }

        override fun write(b: ByteArray, off: Int, len: Int) = check().let { out.write(b, off, len) }
    }
}

/**
 * The NAS as one shared copy may use it: it reads anything, makes folders below [sharedDir], writes, renames and removes
 * only its own [partName] there, and gives that a free name that is not hidden. Built on [ProtectedRemoteFs], which also
 * refuses links. [refusal] is asked before every change: settings that changed during the copy stop it. Closing it does nothing:
 * the connection [remote] belongs to the caller.
 */
internal class ShareRemoteFs(
    private val remote: RemoteFs,
    private val sharedDir: String,
    private val partName: String,
    private val stop: StopCheck,
    private val refusal: () -> ShareProblem?,
) : RemoteFs {
    private val guarded = ProtectedRemoteFs(remote) { path, _ ->
        refusal()?.let { throw ShareRefused(it) }
        !isPlace(path, sharedDir, partName)
    }

    override fun stat(path: String): RemoteEntry? = stop.check().let { remote.stat(path) }

    override fun lstat(path: String): RemoteNode? = stop.check().let { remote.lstat(path) }

    override fun list(path: String): List<RemoteEntry> = stop.check().let { remote.list(path) }

    override fun openRead(path: String, offset: Long): InputStream = stop.check().let { stop.watch(remote.openRead(path, offset)) }

    /** Never creates [sharedDir] itself: that would hide a disk that is not mounted or a typo. */
    override fun mkdirs(path: String) {
        stop.check()
        if (remote.stat(sharedDir)?.isDirectory != true) throw ShareRefused(ShareProblem.FOLDER_MISSING)
        try {
            guarded.mkdirs(path)
        } catch (e: RemoteFsException) {
            // Another phone can make the same folder at the same time.
            if (remote.stat(path)?.isDirectory != true) throw e
        }
    }

    override fun openWrite(path: String, offset: Long): OutputStream {
        stop.check()
        requireOwnPart(path)
        return stop.watch(guarded.openWrite(path, offset))
    }

    override fun rename(from: String, to: String) {
        stop.check()
        requireOwnPart(from)
        try {
            guarded.rename(from, to)
        } catch (e: RemoteFsException) {
            val taken = try {
                remote.stat(to) != null
            } catch (_: IOException) {
                false
            }
            throw if (taken) NameTakenException(to, e) else e
        }
        stop.finished = true
    }

    override fun delete(path: String) {
        stop.check()
        requireOwnPart(path)
        guarded.delete(path)
    }

    override fun removeFile(path: String) {
        stop.check()
        requireOwnPart(path)
        guarded.removeFile(path)
    }

    override fun setModifiedAt(path: String, instant: Instant) {
        stop.check()
        requireOwnPart(path)
        guarded.setModifiedAt(path, instant)
    }

    override fun close() = Unit

    private fun requireOwnPart(path: String) {
        if (path.substringAfterLast('/') != partName) throw ProtectedOriginalException(path)
    }

    companion object {
        fun partName(partId: String) = ".nas-backup-$partId.part"

        /** Whether a shared copy may change [path]: below [sharedDir], and nothing hidden except the file [partName]. */
        fun isPlace(path: String, sharedDir: String, partName: String?): Boolean {
            val base = RemotePaths.normalizeBaseDir(sharedDir)
            if (!ProtectedRemoteFs.plainAbsolutePath(path) || path == base || !ProtectedRemoteFs.atOrUnder(path, base)) return false
            val below = path.removePrefix("$base/").split('/')
            return below.dropLast(1).none { it.startsWith(".") } && (!below.last().startsWith(".") || below.last() == partName)
        }
    }
}
