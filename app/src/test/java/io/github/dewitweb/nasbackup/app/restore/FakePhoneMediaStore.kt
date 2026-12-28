// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.core.media.MediaKind
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * In-memory [PhoneMediaStore]: finished files and pending items by `<folder><name>`. Like MediaStore, a finished
 * file whose name is taken gets a free `<stem> (n).<ext>` name. Items get a MediaStore id when created; [scanOne] and
 * [scanAll] report finished files like the backup scan does.
 */
class FakePhoneMediaStore : PhoneMediaStore {
    val files = mutableMapOf<String, ByteArray>()
    val pendingItems = mutableMapOf<String, ByteArray>()
    /** Size of each existing backed-up original, by URI. */
    val existingUris = mutableMapOf<String, Long>()
    val ids = mutableMapOf<String, Long>()
    val datesTaken = mutableMapOf<Long, Long>()
    private val pendingIds = mutableMapOf<String, Long>()
    private var nextId = 1L

    /** DATE_MODIFIED (millis) of every file. */
    var modifiedAt = 1_700_000_000_000L

    /** DATE_TAKEN that publishing sets, as MediaStore does from the file's own metadata. */
    var dateTakenOnPublish: Long? = null

    /** When true, DATE_TAKEN writes are ignored. */
    var ignoresDateTakenWrites = false

    /** When set, writing a pending item fails once it holds this many bytes. */
    var failWriteAt: Int? = null

    override fun exists(uri: String, size: Long) = existingUris[uri] == size

    override fun hasFile(folder: String, name: String, size: Long) = files.any { (key, data) ->
        key.substringBeforeLast('/') + "/" == folder && MediaStoreNames.isSameOrRenamed(key.substringAfterLast('/'), name) &&
            data.size.toLong() == size
    }

    override fun pending(folder: String, name: String, kind: MediaKind): PendingMedia {
        val key = "$folder$name"
        pendingItems.getOrPut(key) { ByteArray(0) }
        return Target(key, pendingIds.getOrPut(key) { nextId++ })
    }

    override fun scanOne(id: Long): ScannedFile? = ids.entries.firstOrNull { it.value == id }?.let { scanned(it.key) }

    fun scanAll(): List<ScannedFile> = files.keys.map(::scanned)

    override fun dateTaken(uri: String) = datesTaken[uri.substringAfterLast('/').toLong()]

    override fun setDateTaken(uri: String, millis: Long) {
        if (!ignoresDateTakenWrites) datesTaken[uri.substringAfterLast('/').toLong()] = millis
    }

    private fun scanned(key: String): ScannedFile {
        val id = ids.getOrPut(key) { nextId++ }
        return ScannedFile(
            key = "media:$id", source = "media", uri = "content://media/external/file/$id", name = key.substringAfterLast('/'),
            relativePath = key, size = files.getValue(key).size.toLong(), modifiedAt = modifiedAt,
            capturedAt = datesTaken[id]?.takeIf { it > 0 } ?: modifiedAt,
        )
    }

    private inner class Target(private val key: String, override val id: Long) : PendingMedia {
        override val contentUri = "content://media/external_primary/images/media/$id"

        override fun partialSize() = pendingItems[key]?.size?.toLong() ?: 0

        override fun openWrite(offset: Long): OutputStream {
            pendingItems[key] = (pendingItems[key] ?: ByteArray(0)).copyOf(offset.toInt())
            return object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                override fun write(b: ByteArray, off: Int, len: Int) {
                    val current = pendingItems[key] ?: throw IOException("item was removed")
                    val limit = failWriteAt
                    if (limit != null && current.size + len > limit) throw IOException("disk full")
                    pendingItems[key] = current + b.copyOfRange(off, off + len)
                }
            }
        }

        override fun openRead(): InputStream = ByteArrayInputStream(pendingItems[key] ?: throw IOException("item was removed"))

        override fun commit() {
            val data = pendingItems.remove(key) ?: throw IOException("item was removed")
            val stem = key.substringBeforeLast('.')
            val ext = key.substring(stem.length)
            val free = generateSequence(0) { it + 1 }.map { if (it == 0) key else "$stem ($it)$ext" }.first { it !in files }
            files[free] = data
            ids[free] = pendingIds.remove(key) ?: id
            dateTakenOnPublish?.let { datesTaken[id] = it }
        }

        override fun discard() {
            pendingItems.remove(key)
            pendingIds.remove(key)
        }
    }
}
