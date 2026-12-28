// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** A database backup that cannot be used: damaged, changed, too large or with an unexpected content. */
open class InvalidSnapshotException(message: String) : IOException(message)

/** A database backup made by a newer app version; this version cannot read it. */
class NewerSnapshotException(val version: Int) : InvalidSnapshotException("Database backup version $version is newer than this app")

/**
 * Small JSON file published next to a database backup on the NAS. It is written last, so a backup without one is
 * incomplete and ignored. It holds no names or paths: file names come from [SnapshotNames].
 */
data class SnapshotManifest(
    /** UTC, whole seconds; also part of the file names. */
    val createdAt: Instant,
    val schemaVersion: Int,
    val identityHash: String,
    val size: Long,
    val sha256: String,
    val files: Int,
    val contentIndex: Int,
    val locks: Int,
    /**
     * Random ID of the app installation that made the backup ([io.github.dewitweb.nasbackup.app.settings.SettingsRepository.installId]),
     * so its own backups can be told apart from another phone's. Says nothing about the device.
     */
    val origin: String,
) {
    fun toJson(): String = JSONObject()
        .put("format", FORMAT)
        .put("createdAt", createdAt.toString())
        .put("schemaVersion", schemaVersion)
        .put("identityHash", identityHash)
        .put("size", size)
        .put("sha256", sha256)
        .put("counts", JSONObject().put("files", files).put("contentIndex", contentIndex).put("locks", locks))
        .put("origin", origin)
        .toString(2)

    companion object {
        const val FORMAT = 1
        const val MAX_JSON_BYTES = 16 * 1024
        private val HASH = Regex("[0-9a-f]{32}")
        private val SHA256 = Regex("[0-9a-f]{64}")

        /** Strict: an unknown format, a missing field or a value out of range makes the backup unusable. */
        fun parse(json: String): SnapshotManifest = try {
            val o = JSONObject(json)
            if (o.getInt("format") != FORMAT) throw InvalidSnapshotException("Unknown manifest format")
            val counts = o.getJSONObject("counts")
            SnapshotManifest(
                createdAt = Instant.parse(o.getString("createdAt")),
                schemaVersion = o.getInt("schemaVersion").also { if (it < 1) throw InvalidSnapshotException("Bad schema version") },
                identityHash = o.getString("identityHash").also { if (!HASH.matches(it)) throw InvalidSnapshotException("Bad identity") },
                size = o.getLong("size").also { if (it !in 1..SnapshotSchema.MAX_DB_BYTES) throw InvalidSnapshotException("Bad size") },
                sha256 = o.getString("sha256").also { if (!SHA256.matches(it)) throw InvalidSnapshotException("Bad SHA-256") },
                files = counts.getInt("files").also { if (it < 0) throw InvalidSnapshotException("Bad count") },
                contentIndex = counts.getInt("contentIndex").also { if (it < 0) throw InvalidSnapshotException("Bad count") },
                locks = counts.getInt("locks").also { if (it < 0) throw InvalidSnapshotException("Bad count") },
                origin = o.getString("origin").also { if (!HASH.matches(it)) throw InvalidSnapshotException("Bad origin") },
            )
        } catch (e: JSONException) {
            throw InvalidSnapshotException("Unreadable manifest: ${e.message}")
        } catch (_: DateTimeParseException) {
            throw InvalidSnapshotException("Bad date in manifest")
        }
    }
}

/** File names of database backups: `photomanager-<UTC time>-<random>.db` and `.json` with the same base name. */
object SnapshotNames {
    private val TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private const val BASE = """photomanager-(\d{8}T\d{6}Z)-[0-9a-f]{8}"""
    private val BASE_NAME = Regex(BASE)
    private val MANIFEST = Regex("""($BASE)\.json""")

    /** Local working files only (snapshot, download, journal); nothing else in a folder is ever deleted. */
    val LOCAL_FILE = Regex("""$BASE\.(db|json)(\.part)?(-journal|-wal|-shm)?""")

    fun base(createdAt: Instant, random: String): String = "photomanager-${TIME.format(createdAt)}-$random"

    fun db(base: String) = "$base.db"

    fun manifest(base: String) = "$base.json"

    /** The base name of a manifest file name, or null when [name] is not one. */
    fun baseOfManifest(name: String): String? = MANIFEST.matchEntire(name)?.groupValues?.get(1)

    /** The time in [base]; null when it is not a valid time. */
    fun timeOf(base: String): Instant? = BASE_NAME.matchEntire(base)?.groupValues?.get(1)?.let {
        try {
            Instant.from(TIME.parse(it))
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
