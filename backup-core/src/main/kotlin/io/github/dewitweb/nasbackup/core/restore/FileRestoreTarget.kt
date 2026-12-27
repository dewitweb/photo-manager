// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.restore

import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE

/**
 * [RestoreTarget] writing to `<destination>.nas-backup.part` and moving it to [destination] on commit.
 * Never overwrites an existing [destination].
 */
class FileRestoreTarget(val destination: Path) : RestoreTarget {
    private val part: Path = destination.resolveSibling("${destination.fileName}.nas-backup.part")

    override fun partialSize(): Long = if (Files.isRegularFile(part)) Files.size(part) else 0

    override fun openWrite(offset: Long): OutputStream {
        require(offset >= 0) { "offset must not be negative" }
        destination.parent?.let { Files.createDirectories(it) }
        val channel = if (offset == 0L) {
            FileChannel.open(part, CREATE, WRITE, TRUNCATE_EXISTING)
        } else {
            FileChannel.open(part, WRITE).also { it.truncate(offset).position(offset) }
        }
        return Channels.newOutputStream(channel)
    }

    override fun openRead(): InputStream = Files.newInputStream(part)

    override fun commit() {
        if (Files.exists(destination)) throw FileAlreadyExistsException(destination.toString())
        Files.move(part, destination, StandardCopyOption.ATOMIC_MOVE)
    }

    override fun discard() {
        Files.deleteIfExists(part)
    }
}
