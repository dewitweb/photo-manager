// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.backup.LocalFile
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant

/** In-memory [LocalFile]; [data] can be swapped to simulate a file changing between reads. */
class TestFile(
    override val name: String,
    var data: ByteArray,
    override val capturedAt: Instant = Instant.parse("2026-03-15T10:00:00Z"),
    override val relativePath: String = name,
    override val id: String = relativePath,
    override val category: String? = null,
) : LocalFile {
    var unreadable = false
    var opens = 0
        private set

    override val size: Long get() = data.size.toLong()

    override fun open(): InputStream {
        opens++
        if (unreadable) throw IOException("permission denied")
        return ByteArrayInputStream(data)
    }
}
