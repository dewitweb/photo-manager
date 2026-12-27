// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.core.media.MediaKind
import java.io.File
import java.security.MessageDigest

/** A thumbnail of a NAS photo/video. [size] and [modifiedAtMillis] make a changed file get a new thumbnail. */
data class NasThumbnail(val path: String, val size: Long, val modifiedAtMillis: Long, val kind: MediaKind)

/**
 * Thumbnails of NAS files on the phone, so browsing a folder a second time needs no NAS access.
 * Least recently used thumbnails are removed when the cache grows beyond [maxBytes].
 */
class ThumbnailCache(private val dir: File, private val maxBytes: Long = 200L * 1024 * 1024) {
    fun get(thumbnail: NasThumbnail): File? =
        fileFor(thumbnail).takeIf { it.isFile && it.length() > 0 }?.also { it.setLastModified(System.currentTimeMillis()) }

    fun put(thumbnail: NasThumbnail, jpeg: ByteArray): File {
        dir.mkdirs()
        val target = fileFor(thumbnail)
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeBytes(jpeg)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            error("Cannot store thumbnail ${target.name}")
        }
        trim()
        return target
    }

    private fun trim() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") }.orEmpty().sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= maxBytes) break
            total -= file.length()
            file.delete()
        }
    }

    private fun fileFor(t: NasThumbnail): File {
        val digest = MessageDigest.getInstance("SHA-256").digest("${t.path}|${t.size}|${t.modifiedAtMillis}".toByteArray())
        return File(dir, digest.joinToString("") { "%02x".format(it) } + ".jpg")
    }
}
