// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import android.database.sqlite.SQLiteDatabase
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.core.backup.Sha256
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit

/** The database layouts this app can read: per Room version its identity, tables, columns and indexes (see `app/schemas`). */
object SnapshotSchema {
    const val VERSION = 6
    const val MAX_DB_BYTES = 256L * 1024 * 1024

    val IDENTITY = mapOf(
        1 to "0f4958cd1c39a7d4f4513f370e65ba10",
        2 to "7dd0d5189ab73b681998d2f31604f73c",
        3 to "efa660749475ef24b1f0fbfa7df85b3b",
        4 to "dad28d9f3b1c2154955daa106138475a",
        5 to "24cff570a9230155bd36ea0a3bac1b9b",
        6 to "1c49d02ffed2c26b80d8f3f740aeb921",
    )

    private val FILES = setOf(
        "key", "source", "uri", "name", "relative_path", "size", "modified_at", "captured_at", "status", "sha256",
        "remote_path", "attempts", "last_error", "backed_up_at",
    )
    private val INDEX = setOf("sha256", "remote_path", "size")
    private val INTENTS = setOf(
        "id", "install_id", "approval_id", "origin", "nas_path", "sha256", "size", "scope", "after_nas", "name", "captured_at",
        "state", "note", "owner", "sent_at", "pin_size", "pin_modified_at", "created_at", "updated_at",
    )
    private val MEMBERS = setOf("intent_id", "phone_key", "request_id", "uri", "phone_size", "phone_modified_at", "proven_at")
    private val SHARED = setOf(
        "id", "part_id", "source_key", "host", "shared_dir", "sha256", "size", "name", "captured_at", "year_folder", "folder",
        "final_path", "state", "error", "time_problem", "lost_runs", "part_bytes", "part_restarts", "created_at", "updated_at",
    )

    fun tables(version: Int): Map<String, Set<String>> = buildMap {
        put("backup_files", FILES)
        put("content_index", if (version >= 3) INDEX + "captured_at" else INDEX)
        if (version >= 2) put("locks", setOf("scope", "id"))
        if (version >= 4) {
            put("nas_delete_intents", if (version >= 5) INTENTS + "original_approved" else INTENTS)
            put("nas_delete_members", MEMBERS)
        }
        if (version >= 5) {
            put("nas_index_runs", setOf("id", "scope", "photoRoot", "selectedRoot", "generation", "state", "attempt", "problem", "completedFiles", "completedFolders"))
            put("nas_index_pending", setOf("runId", "path", "kind"))
            put("nas_index_files", setOf("scope", "photoRoot", "path", "size", "modifiedAt", "sha256", "seenRun"))
            put("nas_originals", setOf("host", "root", "path"))
            put("nas_managed_uploads", setOf("scope", "path", "sha256", "size", "modifiedAt"))
        }
        if (version >= 6) put("shared_copies", SHARED)
        put("room_master_table", setOf("id", "identity_hash"))
    }

    fun indexes(version: Int): Set<String> = buildSet {
        add("index_backup_files_status")
        add("index_backup_files_source")
        if (version >= 3) {
            add("index_backup_files_remote_path")
            add("index_content_index_remote_path")
        }
        if (version >= 4) {
            add("index_nas_delete_intents_approval_id")
            add("index_nas_delete_intents_nas_path")
            add("index_nas_delete_members_request_id")
        }
        if (version >= 5) {
            add("index_nas_index_runs_scope")
            add("index_nas_index_pending_runId")
            add("index_nas_index_files_sha256")
            add("index_nas_originals_path")
        }
        if (version >= 6) {
            add("index_shared_copies_state_created_at")
            add("index_shared_copies_sha256")
            add("index_shared_copies_part_id")
        }
        tables(version).keys.filter { it != "room_master_table" }.forEach { add("sqlite_autoindex_${it}_1") }
    }
}

/** What a valid snapshot holds. */
data class SnapshotInfo(val version: Int, val files: Int, val contentIndex: Int, val locks: Int)

/**
 * Checks a database file before anything reads its rows: a SQLite file of at most [SnapshotSchema.MAX_DB_BYTES], a known
 * version (a newer one gives [NewerSnapshotException]) with its exact identity, only the known tables, columns and indexes
 * (no triggers or views, which could run code on a later change) and an intact file.
 */
object SnapshotValidator {
    private val HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    fun validate(file: File): SnapshotInfo {
        if (!file.isFile) throw InvalidSnapshotException("Database backup file missing")
        if (file.length() !in HEADER.size..SnapshotSchema.MAX_DB_BYTES) throw InvalidSnapshotException("Bad database backup size")
        val header = ByteArray(HEADER.size).also { buf -> DataInputStream(file.inputStream()).use { it.readFully(buf) } }
        if (!header.contentEquals(HEADER)) throw InvalidSnapshotException("Not a database")
        return openReadOnly(file).use { db ->
            val version = db.version
            if (version > SnapshotSchema.VERSION) throw NewerSnapshotException(version)
            val identity = SnapshotSchema.IDENTITY[version] ?: throw InvalidSnapshotException("Unknown version $version")
            checkObjects(db, version)
            val stored = db.rawQuery("SELECT identity_hash FROM room_master_table WHERE id = 42", null).use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            if (stored != identity) throw InvalidSnapshotException("Unknown database identity")
            val integrity = db.rawQuery("PRAGMA integrity_check", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            if (integrity != listOf("ok")) throw InvalidSnapshotException("Damaged database backup")
            // Queued NAS deletes belong to the installation that made them; a backup holding any is never taken over.
            if (version >= 4 && (count(db, "nas_delete_intents") != 0 || count(db, "nas_delete_members") != 0)) {
                throw InvalidSnapshotException("Database backup holds queued NAS deletes")
            }
            if (version >= 5) {
                if (count(db, "nas_index_runs") != 0 || count(db, "nas_index_pending") != 0 ||
                    count(db, "nas_index_files") != 0 || count(db, "nas_managed_uploads") != 0
                ) {
                    throw InvalidSnapshotException("Database backup holds local NAS index data")
                }
                val bound = db.rawQuery("SELECT COUNT(*) FROM nas_originals WHERE host != ''", null).use {
                    it.moveToFirst(); it.getLong(0)
                }
                if (bound != 0L) throw InvalidSnapshotException("Database backup holds local NAS identity")
            }
            // Approvals to share belong to the installation where the user gave them.
            if (version >= 6 && count(db, "shared_copies") != 0) throw InvalidSnapshotException("Database backup holds shared copies")
            SnapshotInfo(
                version,
                count(db, "backup_files"),
                count(db, "content_index"),
                if (version >= 2) count(db, "locks") else 0,
            )
        }
    }

    private fun checkObjects(db: SQLiteDatabase, version: Int) {
        val tables = SnapshotSchema.tables(version)
        val indexes = SnapshotSchema.indexes(version)
        val found = HashSet<String>()
        db.rawQuery("SELECT type, name FROM sqlite_master", null).use { c ->
            while (c.moveToNext()) {
                val type = c.getString(0)
                val name = c.getString(1)
                val allowed = when (type) {
                    "table" -> name in tables || name == ANDROID_METADATA
                    "index" -> name in indexes
                    else -> false
                }
                if (!allowed) throw InvalidSnapshotException("Unexpected $type in database backup")
                found += name
            }
        }
        if (!found.containsAll(tables.keys)) throw InvalidSnapshotException("Table missing in database backup")
        for ((table, columns) in tables) {
            val actual = db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("name"))) }
            }
            if (actual != columns) throw InvalidSnapshotException("Unexpected columns in database backup")
        }
    }

    private fun count(db: SQLiteDatabase, table: String) =
        db.rawQuery("SELECT COUNT(*) FROM `$table`", null).use { it.moveToFirst(); it.getInt(0) }

    private const val ANDROID_METADATA = "android_metadata"
}

/** Opens a database file without changing it and without the platform's compatibility WAL files. */
internal fun openReadOnly(file: File): SQLiteDatabase = SQLiteDatabase.openDatabase(
    file,
    SQLiteDatabase.OpenParams.Builder().setOpenFlags(SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).build(),
)

/** A checked snapshot in the app's private folder, ready to publish. */
data class LocalSnapshot(val base: String, val file: File, val manifest: SnapshotManifest)

/**
 * Makes a consistent copy of the live database with `VACUUM INTO` (never by copying the live file, which may have
 * changes in its WAL). The copy is made outside a transaction into a new, unique file in [dir], its phone content URIs
 * are cleared (they only work on this phone and can name storage volumes), then it is checked like an import.
 * Passwords, host keys and other settings are not in the database at all.
 */
class SnapshotCreator(
    private val database: BackupDatabase,
    private val dir: File,
    private val clock: () -> Instant = Instant::now,
    private val random: () -> String = ::randomSuffix,
) {
    /** [origin]: this installation's ID, see [SnapshotManifest.origin]. */
    fun create(origin: String): LocalSnapshot {
        check(!database.inTransaction()) { "VACUUM INTO cannot run inside a transaction" }
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create ${dir.name}")
        cleanup(dir)
        val createdAt = clock().truncatedTo(ChronoUnit.SECONDS)
        val base = SnapshotNames.base(createdAt, random())
        val file = File(dir, SnapshotNames.db(base))
        if (file.exists()) throw IOException("Snapshot name already in use")
        try {
            database.openHelper.writableDatabase.execSQL("VACUUM INTO ?", arrayOf<Any>(file.path))
            scrub(file)
            val info = SnapshotValidator.validate(file)
            if (info.version != SnapshotSchema.VERSION) throw InvalidSnapshotException("Snapshot has version ${info.version}")
            val sha = file.inputStream().use { Sha256.of(it) }
            val manifest = SnapshotManifest(
                createdAt, info.version, SnapshotSchema.IDENTITY.getValue(info.version), sha.bytes, sha.hex,
                info.files, info.contentIndex, info.locks, origin,
            )
            return LocalSnapshot(base, file, manifest)
        } catch (e: Exception) {
            cleanup(dir)
            throw e
        }
    }

    /** Removes the local working files once the snapshot is published or failed. */
    fun cleanupFiles() = cleanup(dir)

    private fun scrub(file: File) {
        val params = SQLiteDatabase.OpenParams.Builder()
            .setOpenFlags(SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            .setJournalMode("DELETE")
            .build()
        SQLiteDatabase.openDatabase(file, params).use { db ->
            // Keeps only the kind of storage of each photo/video, see [ImportedStorage].
            db.execSQL(
                "UPDATE backup_files SET uri = CASE " +
                    "WHEN uri LIKE 'content://media/external_primary/%' THEN '${ImportedStorage.PRIMARY}' " +
                    "WHEN uri LIKE 'content://media/%' AND uri NOT LIKE 'content://media/external/%' THEN '${ImportedStorage.REMOVABLE}' " +
                    "ELSE '' END",
            )
            // Queued NAS deletes belong to this installation only.
            db.execSQL("DELETE FROM nas_delete_members")
            db.execSQL("DELETE FROM nas_delete_intents")
            // Cache and work are local. Only conservative root/path restrictions are portable.
            db.execSQL(
                "INSERT OR IGNORE INTO nas_originals(host, root, path) " +
                    "SELECT '', r.photoRoot, p.path FROM nas_index_pending p JOIN nas_index_runs r ON r.id = p.runId WHERE p.kind = 'FILE'",
            )
            db.execSQL("DELETE FROM nas_index_pending")
            db.execSQL("DELETE FROM nas_index_runs")
            db.execSQL("DELETE FROM nas_index_files")
            db.execSQL("DELETE FROM nas_managed_uploads")
            db.execSQL("INSERT OR IGNORE INTO nas_originals(host, root, path) SELECT '', root, path FROM nas_originals")
            db.execSQL("DELETE FROM nas_originals WHERE host != ''")
            // Approvals to share belong to this installation only.
            db.execSQL("DELETE FROM shared_copies")
            // Rewrites the file so the cleared values are not left in free pages.
            db.execSQL("VACUUM")
        }
    }

    companion object {
        /** Removes the app's own working files from [dir]; other files are left alone. */
        fun cleanup(dir: File) {
            dir.listFiles()?.filter { it.isFile && SnapshotNames.LOCAL_FILE.matches(it.name) }?.forEach { it.delete() }
        }

        private val randomSource = SecureRandom()

        fun randomSuffix(): String = ByteArray(4).also(randomSource::nextBytes).joinToString("") { "%02x".format(it) }
    }
}
