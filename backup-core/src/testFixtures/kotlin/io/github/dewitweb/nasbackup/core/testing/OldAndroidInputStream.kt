// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream

/** [input] as on Android 11 and 12: the methods that Java added later are not there. It also reads and skips only a little at a time. */
class OldAndroidInputStream(input: InputStream) : FilterInputStream(input) {
    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 1000))

    override fun skip(n: Long): Long = super.skip(minOf(n, 1000))

    override fun readNBytes(len: Int): ByteArray = throw NoSuchMethodError("readNBytes")

    override fun readNBytes(b: ByteArray, off: Int, len: Int): Int = throw NoSuchMethodError("readNBytes")

    override fun readAllBytes(): ByteArray = throw NoSuchMethodError("readAllBytes")

    override fun skipNBytes(n: Long): Unit = throw NoSuchMethodError("skipNBytes")

    override fun transferTo(out: OutputStream): Long = throw NoSuchMethodError("transferTo")
}
