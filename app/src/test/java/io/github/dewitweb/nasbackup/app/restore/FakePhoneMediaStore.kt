package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.restore.RestoreTarget
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * In-memory [PhoneMediaStore]: finished files and pending items by `<folder><name>`. Like MediaStore, a finished
 * file whose name is taken gets a free `<stem> (n).<ext>` name.
 */
class FakePhoneMediaStore : PhoneMediaStore {
    val files = mutableMapOf<String, ByteArray>()
    val pendingItems = mutableMapOf<String, ByteArray>()
    val existingUris = mutableSetOf<String>()

    /** When set, writing a pending item fails once it holds this many bytes. */
    var failWriteAt: Int? = null

    override fun exists(uri: String) = uri in existingUris

    override fun hasFile(folder: String, name: String, size: Long) = files.any { (key, data) ->
        key.substringBeforeLast('/') + "/" == folder && MediaStoreNames.isSameOrRenamed(key.substringAfterLast('/'), name) &&
            data.size.toLong() == size
    }

    override fun pending(folder: String, name: String, kind: MediaKind): RestoreTarget {
        val key = "$folder$name"
        pendingItems.getOrPut(key) { ByteArray(0) }
        return Target(key)
    }

    private inner class Target(private val key: String) : RestoreTarget {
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
        }

        override fun discard() {
            pendingItems.remove(key)
        }
    }
}
