// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import java.io.InputStream
import java.security.MessageDigest

/** Streaming SHA-256 helpers. Hashes are lowercase hex. */
object Sha256 {
    const val BUFFER_SIZE = 64 * 1024

    data class Result(val hex: String, val bytes: Long)

    /** Hashes [input] to the end (without closing it). [onBytes] receives the running byte count. */
    fun of(input: InputStream, onBytes: (Long) -> Unit = {}): Result {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
            total += n
            onBytes(total)
        }
        return Result(digest.digest().toHex(), total)
    }

    fun of(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun ByteArray.toHex(): String {
        val chars = CharArray(size * 2)
        forEachIndexed { i, b ->
            val v = b.toInt() and 0xff
            chars[i * 2] = HEX[v ushr 4]
            chars[i * 2 + 1] = HEX[v and 0x0f]
        }
        return String(chars)
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
