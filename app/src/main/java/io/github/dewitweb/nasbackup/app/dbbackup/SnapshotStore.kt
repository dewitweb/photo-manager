// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import io.github.dewitweb.nasbackup.core.backup.ConflictPolicy
import io.github.dewitweb.nasbackup.core.backup.LocalFile
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.backup.TargetPlan
import io.github.dewitweb.nasbackup.core.backup.UploadEngine
import io.github.dewitweb.nasbackup.core.media.DB_BACKUP_DIR
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit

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
 * App settings found on the NAS: the settings of a complete database backup ([Kind.PAIRED]) or settings saved alone
 * while database backup is off ([Kind.STANDALONE]). Only a [usable] entry can be read with [SnapshotStore.readConfig].
 */
data class ConfigBackupEntry(
    val base: String,
    val createdAt: Instant,
    val kind: Kind,
    /** Size and SHA-256 from the database backup's manifest; null for [Kind.STANDALONE]. */
    val expected: SnapshotConfigRef?,
    /** False when the file is missing or has a wrong size; such an entry is listed so its loss is not hidden. */
    val usable: Boolean,
) {
    enum class Kind { PAIRED, STANDALONE }
}

/**
 * The database backups in `<photo folder>/photomanager backup` on the NAS. Backups are only added: a new one never
 * replaces or removes another. Blocking; run on an I/O thread.
 */
class SnapshotStore(photoBaseDir: String) {
    val dir: String = RemotePaths.join(RemotePaths.normalizeBaseDir(photoBaseDir), DB_BACKUP_DIR)

    /**
     * Uploads the snapshot, then its [config] (when given), then its manifest, each through the verified upload
     * (temporary file, size and SHA-256 check, rename). The manifest comes last and holds the settings' size and SHA-256,
     * so a backup and its settings are only listed once both are complete. Fails when a name is taken.
     */
    fun publish(remote: RemoteFs, snapshot: LocalSnapshot, config: ConfigSnapshot? = null) {
        val base = snapshot.base
        require(SnapshotNames.isBase(base)) { "Bad backup name" }
        require(snapshot.manifest.config == null) { "Only publish adds the settings to a manifest" }
        val configJson = config?.toJson()?.toByteArray(Charsets.UTF_8)
        val manifest = if (configJson == null) {
            snapshot.manifest
        } else {
            snapshot.manifest.copy(config = SnapshotConfigRef(configJson.size.toLong(), Sha256.of(configJson)))
        }
        remote.mkdirs(dir)
        requireFree(remote, base, "Database backup name already in use")
        val engine = UploadEngine()
        upload(engine, remote, FileSource(snapshot.file, manifest.createdAt), path(SnapshotNames.db(base)))
        if (configJson != null) {
            upload(engine, remote, BytesSource(SnapshotNames.config(base), configJson, manifest.createdAt), path(SnapshotNames.config(base)))
        }
        val json = manifest.toJson().toByteArray(Charsets.UTF_8)
        upload(engine, remote, BytesSource(SnapshotNames.manifest(base), json, manifest.createdAt), path(SnapshotNames.manifest(base)))
    }

    /**
     * Saves [config] alone, for when database backup is off, as one file through the verified upload, so it is only
     * listed once complete. Never writes a database file or manifest. Fails when the name is taken.
     */
    fun publishConfig(
        remote: RemoteFs,
        config: ConfigSnapshot,
        createdAt: Instant = Instant.now(),
        random: String = SnapshotCreator.randomSuffix(),
    ): ConfigBackupEntry {
        val time = createdAt.truncatedTo(ChronoUnit.SECONDS)
        val base = SnapshotNames.base(time, random)
        require(SnapshotNames.isBase(base)) { "Bad backup name" }
        val json = config.toJson().toByteArray(Charsets.UTF_8)
        remote.mkdirs(dir)
        requireFree(remote, base, "Settings backup name already in use")
        upload(UploadEngine(), remote, BytesSource(SnapshotNames.configOnly(base), json, time), path(SnapshotNames.configOnly(base)))
        return ConfigBackupEntry(base, time, ConfigBackupEntry.Kind.STANDALONE, expected = null, usable = true)
    }

    private fun path(name: String) = RemotePaths.join(dir, name)

    private fun requireFree(remote: RemoteFs, base: String, message: String) {
        if (SnapshotNames.all(base).any { remote.stat(path(it)) != null }) throw IOException(message)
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
        val entries = files(remote) ?: return emptyList()
        return entries.values.mapNotNull { e ->
            val base = SnapshotNames.baseOfManifest(e.name) ?: return@mapNotNull null
            val createdAt = SnapshotNames.timeOf(base) ?: return@mapNotNull null
            val manifest = readManifest(remote, e)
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
     * The saved settings, newest first: those named in a readable manifest and those saved alone. Settings of a backup
     * without a manifest (an interrupted backup) are ignored; settings a manifest names but that are missing or have
     * another size are listed as not [ConfigBackupEntry.usable]. A backup without settings is not listed here.
     */
    fun listConfigs(remote: RemoteFs): List<ConfigBackupEntry> {
        val entries = files(remote) ?: return emptyList()
        return entries.values.mapNotNull { pairedConfig(remote, it, entries) ?: standaloneConfig(it) }.sortedByDescending { it.createdAt }
    }

    private fun pairedConfig(remote: RemoteFs, e: RemoteEntry, entries: Map<String, RemoteEntry>): ConfigBackupEntry? {
        val base = SnapshotNames.baseOfManifest(e.name) ?: return null
        val createdAt = SnapshotNames.timeOf(base) ?: return null
        val ref = readManifest(remote, e)?.takeIf { it.createdAt == createdAt }?.config ?: return null
        val file = entries[SnapshotNames.config(base)]
        return ConfigBackupEntry(base, createdAt, ConfigBackupEntry.Kind.PAIRED, ref, usable = file?.size == ref.size)
    }

    private fun standaloneConfig(e: RemoteEntry): ConfigBackupEntry? {
        val base = SnapshotNames.baseOfConfigOnly(e.name) ?: return null
        val createdAt = SnapshotNames.timeOf(base) ?: return null
        return ConfigBackupEntry(base, createdAt, ConfigBackupEntry.Kind.STANDALONE, expected = null, usable = e.size in 1L..ConfigSnapshot.MAX_JSON_BYTES)
    }

    /**
     * Reads and strictly parses the settings of [entry]. The file name comes from [ConfigBackupEntry.base], never from
     * file content. The size is checked before reading at most [ConfigSnapshot.MAX_JSON_BYTES]; settings of a database
     * backup must also match the size and SHA-256 in its manifest. Fails with [InvalidConfigSnapshotException].
     */
    fun readConfig(remote: RemoteFs, entry: ConfigBackupEntry): ParsedConfigSnapshot {
        if (!SnapshotNames.isBase(entry.base)) throw InvalidConfigSnapshotException("Bad settings backup name")
        val expected = when (entry.kind) {
            ConfigBackupEntry.Kind.PAIRED -> entry.expected ?: throw InvalidConfigSnapshotException("Settings without manifest")
            ConfigBackupEntry.Kind.STANDALONE -> null
        }
        val name = if (expected != null) SnapshotNames.config(entry.base) else SnapshotNames.configOnly(entry.base)
        val stat = remote.stat(path(name)) ?: throw InvalidConfigSnapshotException("Settings backup is missing")
        if (stat.isDirectory || stat.size !in 1L..ConfigSnapshot.MAX_JSON_BYTES) throw InvalidConfigSnapshotException("Settings backup has a bad size")
        if (expected != null && stat.size != expected.size) throw InvalidConfigSnapshotException("Settings backup does not match its manifest")
        val bytes = remote.openRead(path(name)).use {
            readAtMost(it, ConfigSnapshot.MAX_JSON_BYTES) { InvalidConfigSnapshotException("Settings backup too large") }
        }
        if (bytes.size.toLong() != stat.size) throw InvalidConfigSnapshotException("Settings backup changed while reading")
        if (expected != null && Sha256.of(bytes) != expected.sha256) throw InvalidConfigSnapshotException("Settings backup does not match its manifest")
        return ConfigSnapshot.parse(bytes)
    }

    /** The files in the backup folder by name; null when the folder does not exist. */
    private fun files(remote: RemoteFs): Map<String, RemoteEntry>? {
        val folder = remote.stat(dir) ?: return null
        if (!folder.isDirectory) throw IOException("$DB_BACKUP_DIR is not a folder")
        return remote.list(dir).filterNot { it.isDirectory }.associateBy { it.name }
    }

    /** The parsed manifest, or null when it is damaged, too large or unknown. */
    private fun readManifest(remote: RemoteFs, e: RemoteEntry): SnapshotManifest? = try {
        if (e.size > SnapshotManifest.MAX_JSON_BYTES) throw InvalidSnapshotException("Manifest too large")
        val bytes = remote.openRead(e.path).use { readAtMost(it, SnapshotManifest.MAX_JSON_BYTES) { InvalidSnapshotException("Manifest too large") } }
        SnapshotManifest.parse(bytes.toString(Charsets.UTF_8))
    } catch (_: InvalidSnapshotException) {
        null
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
        fun readAtMost(input: InputStream, max: Int, tooLarge: () -> IOException): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) return out.toByteArray()
                if (out.size() + n > max) throw tooLarge()
                out.write(buffer, 0, n)
            }
        }
    }
}
