// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import io.github.dewitweb.nasbackup.core.backup.ConflictPolicy
import io.github.dewitweb.nasbackup.core.backup.LocalFile
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.TargetPlan
import io.github.dewitweb.nasbackup.core.backup.UploadEngine
import io.github.dewitweb.nasbackup.core.media.DB_BACKUP_DIR
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant

/** A database backup found on the NAS. Only [Compatibility.COMPATIBLE] backups can be restored. */
data class SnapshotEntry(
    val base: String,
    val createdAt: Instant,
    val manifest: SnapshotManifest?,
    val compatibility: Compatibility,
) {
    enum class Compatibility { COMPATIBLE, NEWER, UNUSABLE }
}

/**
 * The database backups in `<photo folder>/photomanager backup` on the NAS. Backups are only added: a new one never
 * replaces or removes another. Blocking; run on an I/O thread.
 */
class SnapshotStore(photoBaseDir: String) {
    val dir: String = RemotePaths.join(RemotePaths.normalizeBaseDir(photoBaseDir), DB_BACKUP_DIR)

    /**
     * Uploads the snapshot, then its manifest, each through the verified upload (temporary file, size and SHA-256 check,
     * rename). The manifest comes last, so a backup is only listed once it is complete. Fails when a name is taken.
     */
    fun publish(remote: RemoteFs, snapshot: LocalSnapshot) {
        remote.mkdirs(dir)
        val dbPath = RemotePaths.join(dir, SnapshotNames.db(snapshot.base))
        val manifestPath = RemotePaths.join(dir, SnapshotNames.manifest(snapshot.base))
        if (remote.stat(dbPath) != null || remote.stat(manifestPath) != null) throw IOException("Database backup name already in use")
        val engine = UploadEngine()
        upload(engine, remote, FileSource(snapshot.file, snapshot.manifest.createdAt), dbPath)
        val json = snapshot.manifest.toJson().toByteArray(Charsets.UTF_8)
        upload(engine, remote, BytesSource(SnapshotNames.manifest(snapshot.base), json, snapshot.manifest.createdAt), manifestPath)
    }

    private fun upload(engine: UploadEngine, remote: RemoteFs, file: LocalFile, path: String) {
        val result = engine.upload(remote, file, TargetPlan(path, ConflictPolicy.KEEP_BOTH, dedupeByContent = false))
        if (result.remotePath != path) throw IOException("Database backup name already in use")
    }

    /**
     * The backups with a manifest, newest first. A database file without a manifest (an interrupted backup) is ignored;
     * a damaged or unknown manifest is listed as [SnapshotEntry.Compatibility.UNUSABLE]. An absent folder means no backups.
     */
    fun list(remote: RemoteFs): List<SnapshotEntry> {
        val folder = remote.stat(dir) ?: return emptyList()
        if (!folder.isDirectory) throw IOException("$DB_BACKUP_DIR is not a folder")
        val entries = remote.list(dir).filterNot { it.isDirectory }.associateBy { it.name }
        return entries.values.mapNotNull { e ->
            val base = SnapshotNames.baseOfManifest(e.name) ?: return@mapNotNull null
            val createdAt = SnapshotNames.timeOf(base) ?: return@mapNotNull null
            val manifest = try {
                if (e.size > SnapshotManifest.MAX_JSON_BYTES) throw InvalidSnapshotException("Manifest too large")
                val bytes = remote.openRead(e.path).use { readAtMost(it, SnapshotManifest.MAX_JSON_BYTES) }
                SnapshotManifest.parse(bytes.toString(Charsets.UTF_8))
            } catch (_: InvalidSnapshotException) {
                null
            }
            val db = entries[SnapshotNames.db(base)]
            val compatibility = when {
                manifest == null || manifest.createdAt != createdAt || db == null || db.size != manifest.size -> SnapshotEntry.Compatibility.UNUSABLE
                manifest.schemaVersion > SnapshotSchema.VERSION -> SnapshotEntry.Compatibility.NEWER
                SnapshotSchema.IDENTITY[manifest.schemaVersion] != manifest.identityHash -> SnapshotEntry.Compatibility.UNUSABLE
                else -> SnapshotEntry.Compatibility.COMPATIBLE
            }
            SnapshotEntry(base, createdAt, manifest, compatibility)
        }.sortedByDescending { it.createdAt }
    }

    /**
     * Downloads a compatible backup to [target] (via a `.part` file) and checks its size and SHA-256 against the manifest.
     * The file name on the NAS comes from the manifest's own name, never from its content.
     */
    fun download(remote: RemoteFs, entry: SnapshotEntry, target: File) {
        val manifest = entry.manifest
        if (entry.compatibility != SnapshotEntry.Compatibility.COMPATIBLE || manifest == null) throw InvalidSnapshotException("Backup cannot be restored")
        val part = File(target.parentFile, target.name + ".part")
        part.delete()
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        remote.openRead(RemotePaths.join(dir, SnapshotNames.db(entry.base))).use { input ->
            part.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    if (size > manifest.size) throw InvalidSnapshotException("Database backup is larger than its manifest")
                    digest.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                }
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (size != manifest.size || sha != manifest.sha256) {
            part.delete()
            throw InvalidSnapshotException("Database backup does not match its manifest")
        }
        target.delete()
        if (!part.renameTo(target)) throw IOException("Cannot store the downloaded backup")
    }

    private class FileSource(private val file: File, override val capturedAt: Instant) : LocalFile {
        override val id: String get() = file.name
        override val name: String get() = file.name
        override val size: Long get() = file.length()
        override fun open(): InputStream = file.inputStream()
    }

    private class BytesSource(override val name: String, private val bytes: ByteArray, override val capturedAt: Instant) : LocalFile {
        override val id: String get() = name
        override val size: Long get() = bytes.size.toLong()
        override fun open(): InputStream = ByteArrayInputStream(bytes)
    }

    private companion object {
        fun readAtMost(input: InputStream, max: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) return out.toByteArray()
                if (out.size() + n > max) throw InvalidSnapshotException("Manifest too large")
                out.write(buffer, 0, n)
            }
        }
    }
}
