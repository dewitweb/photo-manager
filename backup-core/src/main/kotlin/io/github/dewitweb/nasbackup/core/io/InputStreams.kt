// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.io

import java.io.IOException
import java.io.InputStream

// Own loops: InputStream.readNBytes and skipNBytes are not on Android before API 33 and 34, and calling them there is an Error.

/** The most to ask of a stream at once: sshj reads further ahead after a large read, far more than is used. */
private const val MAX_READ = 8 * 1024

/** Skips exactly [count] bytes; throws an [IOException] when the stream ends early. */
fun InputStream.skipExactly(count: Long) {
    var remaining = count
    while (remaining > 0) {
        val skipped = skip(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else if (read() >= 0) {
            remaining--
        } else {
            throw IOException("Unexpected end of stream while skipping")
        }
    }
}

/** Reads [count] bytes, or fewer only when the stream ends early. */
fun InputStream.readUpTo(count: Int): ByteArray {
    val buffer = ByteArray(count)
    var read = 0
    while (read < count) {
        val n = read(buffer, read, minOf(count - read, MAX_READ))
        if (n < 0) return buffer.copyOf(read)
        read += n
    }
    return buffer
}

/** Reads exactly [count] bytes, or returns null if the stream ends early. */
fun InputStream.readExactly(count: Int): ByteArray? = readUpTo(count).takeIf { it.size == count }
