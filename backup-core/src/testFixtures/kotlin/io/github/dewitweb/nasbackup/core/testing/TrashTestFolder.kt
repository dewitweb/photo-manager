// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import java.util.UUID
import kotlin.random.Random

/** A test file: the content is random, so it can be recognised anywhere. */
class Sample(val path: String, val bytes: ByteArray)

/**
 * The one new folder inside [parent] that the test works in. It records every path before the request that makes it, as a
 * lost answer can hide that it was made. All names hold a new UUID, so a recorded path is never somebody else's.
 * [cleanUp] touches only recorded paths.
 */
class TrashTestFolder(private val parent: String) {
    val root = RemotePaths.join(parent, PREFIX + UUID.randomUUID())

    private val files = linkedSetOf<String>()
    private val folders = linkedSetOf<String>()

    fun create(fs: RemoteFs) = makeDir(fs, root)

    fun path(vararg parts: String) = RemotePaths.join(root, *parts)

    fun makeDir(fs: RemoteFs, path: String) {
        recordFolder(path)
        fs.makeDir(path)
    }

    /** Writes a new small file with a unique name in [folder], and checks it. */
    fun makeFile(fs: RemoteFs, folder: String): Sample {
        val sample = Sample(uniquePath(folder), Random.nextBytes(Random.nextInt(MIN_SIZE, MAX_SIZE)))
        check(fs.lstat(sample.path) == null) { "Name already in use" }
        record(sample.path)
        fs.openWrite(sample.path).use { it.write(sample.bytes) }
        check(fs.holds(sample.path, sample)) { "Test file not stored" }
        return sample
    }

    /** A unique path for a file in [folder], which a request can make. */
    fun newPath(folder: String) = record(uniquePath(folder))

    private fun uniquePath(folder: String) = RemotePaths.join(folder, "${UUID.randomUUID()}.bin")

    /** A path where a request can put a file. */
    fun record(path: String): String {
        require(path.startsWith("$root/"))
        files += path
        return path
    }

    fun recordFolder(path: String) {
        require(path == root || path.startsWith("$root/"))
        folders += path
    }

    /** Removes the recorded files and then the recorded folders, if empty. True when nothing is left. */
    fun cleanUp(fs: RemoteFs): Boolean {
        for (path in files) attempt {
            if (isFolder(fs, RemotePaths.parent(path)) && fs.lstat(path)?.type == RemoteNodeType.FILE) fs.removeFile(path)
        }
        for (path in folders.sortedByDescending { it.length }) attempt { if (isFolder(fs, path)) fs.removeEmptyDir(path) }
        return attempt { fs.lstat(root) == null } ?: false
    }

    private fun isFolder(fs: RemoteFs, path: String) = fs.lstat(path)?.type == RemoteNodeType.DIRECTORY

    /** One failure does not stop the rest. */
    private fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (_: Exception) {
        null
    }

    companion object {
        const val PREFIX = ".photo-manager-trash-test-"
        private const val MIN_SIZE = 2_000
        private const val MAX_SIZE = 6_000
    }
}

/** Whether exactly the content of [sample] is in a normal file at [path]. */
internal fun RemoteFs.holds(path: String, sample: Sample): Boolean {
    val node = lstat(path) ?: return false
    if (node.type != RemoteNodeType.FILE || node.size != sample.bytes.size.toLong()) return false
    return openRead(path).use { Sha256.of(it) }.hex == Sha256.of(sample.bytes)
}
