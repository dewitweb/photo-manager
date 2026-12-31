// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A JPEG without a picture, with these text tags in its Exif folder. */
internal fun exifJpeg(vararg tags: Pair<Int, String>): ByteArray {
    val texts = tags.map { (it.second + "\u0000").toByteArray() }
    val dataStart = 8 + 18 + 2 + tags.size * 12 + 4
    val tiff = ByteBuffer.allocate(dataStart + texts.sumOf { it.size }).order(ByteOrder.LITTLE_ENDIAN)
    tiff.put("II".toByteArray()).putShort(42).putInt(8)
    tiff.putShort(1).putShort(0x8769.toShort()).putShort(4).putInt(1).putInt(26).putInt(0)
    tiff.putShort(tags.size.toShort())
    var at = dataStart
    tags.forEachIndexed { i, (tag, _) ->
        tiff.putShort(tag.toShort()).putShort(2).putInt(texts[i].size).putInt(at)
        at += texts[i].size
    }
    tiff.putInt(0)
    texts.forEach(tiff::put)
    val segment = "Exif\u0000\u0000".toByteArray() + tiff.array()
    return ByteArrayOutputStream().apply {
        write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte()))
        write(ByteBuffer.allocate(2).putShort((segment.size + 2).toShort()).array())
        write(segment)
        write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
    }.toByteArray()
}
