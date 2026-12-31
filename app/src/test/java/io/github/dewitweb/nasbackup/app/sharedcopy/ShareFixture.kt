// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.SharedCopyEntity
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.backup.LocalFile
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.sync.Mutex
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

/** A phone, a NAS and the database around a [ShareRunner]. */
internal class ShareFixture {
    val db: BackupDatabase = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
        .allowMainThreadQueries().build()
    val copies get() = db.sharedCopies()
    val nas = FakeNas().apply { put("/photos/keep.txt", byteArrayOf(1)) }

    @Volatile
    var settings = NasSettings(
        listOf(NasAddress("nas.local"), NasAddress("vpn")), "w", "p", hostKeyFingerprint = "SHA256:x", photoBaseDir = "/photo", sharedDir = "/photos",
    )

    @Volatile
    var riskAccepted = true
    var networkAllowed = true
    val runLock = Mutex()
    val nasLock = Mutex()
    val phone = FakePhone()
    var host = HOST
    var connect: (List<SftpConfig>) -> RemoteFs = { BackupGuard(HookedFs(nas.connect())) }

    /** Called before and after each NAS call that names a path, on the thread of the call; may throw. */
    @Volatile
    var before: (op: String, path: String, fs: RemoteFs) -> Unit = { _, _, _ -> }

    @Volatile
    var after: (op: String, path: String) -> Unit = { _, _ -> }

    fun runner() = ShareRunner(
        copies, db.files(), settings = { settings }, riskAccepted = { riskAccepted }, phone = phone, connect = connect,
        nasLock = nasLock, networkAllowed = { networkAllowed }, clock = { 99 }, runLock = runLock,
    )

    inner class HookedFs(private val base: RemoteFs) : RemoteFs by base {
        private fun <T> hooked(op: String, path: String, call: () -> T): T {
            before(op, path, base)
            return call().also { after(op, path) }
        }

        override fun stat(path: String) = hooked("stat", path) { base.stat(path) }

        override fun lstat(path: String): RemoteNode? = base.stat(path)?.let {
            RemoteNode(if (it.isDirectory) RemoteNodeType.DIRECTORY else RemoteNodeType.FILE, it.size, it.modifiedAt)
        }

        override fun mkdirs(path: String) = hooked("mkdirs", path) { base.mkdirs(path) }

        override fun openWrite(path: String, offset: Long): OutputStream = object : FilterOutputStream(hooked("openWrite", path) { base.openWrite(path, offset) }) {
            override fun write(b: ByteArray, off: Int, len: Int) = hooked("write", path) { out.write(b, off, len) }
        }

        override fun openRead(path: String, offset: Long): InputStream = hooked("openRead", path) { base.openRead(path, offset) }

        override fun rename(from: String, to: String) = hooked("rename", to) { base.rename(from, to) }

        override fun delete(path: String) = hooked("delete", path) { base.delete(path) }

        override fun setModifiedAt(path: String, instant: Instant) = hooked("setModifiedAt", path) { base.setModifiedAt(path, instant) }
    }

    /** Fails the test when anything changes the backup folder. */
    class BackupGuard(private val base: RemoteFs) : RemoteFs by base {
        private fun allowed(path: String) {
            if (path == "/photo" || path.startsWith("/photo/")) throw AssertionError("The backup is changed: $path")
        }

        override fun mkdirs(path: String) = allowed(path).let { base.mkdirs(path) }

        override fun openWrite(path: String, offset: Long) = allowed(path).let { base.openWrite(path, offset) }

        override fun rename(from: String, to: String) = allowed(from).let { allowed(to) }.let { base.rename(from, to) }

        override fun delete(path: String) = allowed(path).let { base.delete(path) }

        override fun removeFile(path: String) = allowed(path).let { base.removeFile(path) }

        override fun setModifiedAt(path: String, instant: Instant) = allowed(path).let { base.setModifiedAt(path, instant) }
    }

    class FakePhone : SharePhone {
        /** Content per URI. */
        val content = mutableMapOf<String, ByteArray>()
        val listed = mutableListOf<BackupFileEntity>()
        var sees = true
        var originals = true
        var failure: Exception? = null
        var scanFailure: Exception? = null

        override fun open(file: BackupFileEntity) = object : LocalFile {
            override val id = file.key
            override val name = file.name
            override val size = file.size
            override val capturedAt: Instant = Instant.ofEpochMilli(file.capturedAt)

            override fun open(): InputStream {
                failure?.let { throw it }
                return ByteArrayInputStream(content[file.uri] ?: throw FileNotFoundException(file.uri))
            }
        }

        override fun canSee(file: BackupFileEntity) = sees

        override fun readsOriginals() = originals

        /** How often the phone was listed; [onList] is called just before. */
        var lists = 0
        var onList: () -> Unit = {}

        override fun showsAll(name: String) = scanFailure !is SecurityException

        override fun list(): List<BackupFileEntity> {
            onList()
            lists++
            scanFailure?.let { throw it }
            return listed.toList()
        }
    }

    fun file(n: Int, data: ByteArray) = BackupFileEntity(
        key = "media:$n", source = "media", uri = "content://media/$n", name = "$n.jpg", relativePath = "DCIM/$n.jpg", size = data.size.toLong(),
        modifiedAt = 1, capturedAt = 1, status = BackupStatus.DONE, sha256 = Sha256.of(data), remotePath = "/photo/2026/12/$n.jpg",
    )

    fun copy(n: Int, data: ByteArray, name: String = "$n.jpg") = SharedCopyEntity(
        id = "$n", partId = "part-$n", sourceKey = "media:$n", host = host, sharedDir = "/photos", sha256 = Sha256.of(data),
        size = data.size.toLong(), name = name, capturedAt = CAPTURED, yearFolder = "2026", folder = "20261231", createdAt = n.toLong(), updatedAt = 1,
    )

    /** Photo [n] with [data] is on the phone and in the backup, and the user approved to share it as [name]. */
    suspend fun approved(n: Int, data: ByteArray = data(n), name: String = "$n.jpg"): ByteArray {
        phone.content["content://media/$n"] = data
        nas.put("/photo/2026/12/$n.jpg", data)
        db.files().upsert(listOf(file(n, data)))
        db.contentIndex().put(ContentIndexEntity(Sha256.of(data), "/photo/2026/12/$n.jpg", data.size.toLong(), 1))
        copies.enqueue(listOf(copy(n, data, name)))
        return data
    }

    /** Photo [n] is gone from the NAS, while its record still says that it is backed up. */
    fun loseBackup(n: Int) {
        nas.files.remove("/photo/2026/12/$n.jpg")
    }

    suspend fun state(n: Int): SharedCopyState = copies.get("$n")!!.state

    suspend fun problem(n: Int): ShareProblem? = ShareProblem.of(copies.get("$n")!!.error)

    /** Every file below the shared folder except the one that was there. */
    fun shared(): Map<String, ByteArray> = nas.files.filterKeys { it.startsWith("/photos/") && it != "/photos/keep.txt" }

    /** The tables that decide on uploads and deletes, as text. */
    fun backupTables(): String = listOf("backup_files", "content_index", "nas_managed_uploads", "nas_originals").joinToString("\n") { table ->
        db.query("SELECT * FROM $table", null).use { c ->
            buildString { while (c.moveToNext()) appendLine((0 until c.columnCount).joinToString { c.getString(it).orEmpty() }) }
        }
    }

    companion object {
        /** The NAS key and user of [settings]. */
        const val HOST = "8:SHA256:x:w"
        const val CAPTURED = 1_798_675_200_000L
        const val DAY = "/photos/2026/20261231"

        fun data(n: Int, size: Int = 1_000) = ByteArray(size) { (it * 31 + n).toByte() }
    }
}
