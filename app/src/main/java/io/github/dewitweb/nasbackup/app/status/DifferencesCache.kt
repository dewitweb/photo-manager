// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import android.util.AtomicFile
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

enum class DiffCacheProblem { READ, WRITE, SCOPE_CHANGED }

data class SavedDiffRow(val fingerprint: RowFingerprint, val side: DiffSide, val reason: DiffReason?)

data class SavedComparison(
    val scope: String,
    val checkedAt: Long,
    val scannedAt: Long,
    val rows: Map<String, SavedDiffRow>,
) {
    companion object {
        fun of(snapshot: DiffSnapshot): SavedComparison = SavedComparison(
            requireNotNull(snapshot.scope), requireNotNull(snapshot.checkedAt), requireNotNull(snapshot.scannedAt),
            snapshot.entries.mapNotNull { entry ->
                entry.row?.let { it.key to SavedDiffRow(RowFingerprint.of(it), entry.side, entry.reason) }
            }.toMap(),
        )
    }
}

data class SavedDiffState(val saved: SavedComparison? = null, val problem: DiffCacheProblem? = null)

/** Loads before saving, so a late startup read cannot replace a completed refresh. */
class DifferencesCacheState(
    scope: CoroutineScope,
    read: () -> SavedComparison?,
    private val write: (SavedComparison) -> Unit,
) {
    private val mutable = MutableStateFlow(SavedDiffState())
    val state = mutable.asStateFlow()
    private val loaded = scope.async(Dispatchers.IO) {
        mutable.value = try {
            SavedDiffState(saved = read())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SavedDiffState(problem = DiffCacheProblem.READ)
        }
    }

    suspend fun ready() = loaded.await()

    suspend fun save(comparison: SavedComparison) {
        ready()
        try {
            write(comparison)
            mutable.value = SavedDiffState(saved = comparison)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            mutable.value = mutable.value.copy(problem = DiffCacheProblem.WRITE)
        }
    }

    suspend fun saveIfComplete(
        rows: List<BackupFileEntity>, index: List<ContentIndexEntity>, phone: PhoneEvidence, nas: NasEvidence, scope: String?,
    ): Boolean {
        val comparison = DifferencesIndex.comparison(rows, index, phone, nas, scope) ?: return false
        save(comparison)
        return true
    }
}

/** Private display data only. It never supplies evidence for an operation. */
class DifferencesCache(file: File) {
    private val atomic = AtomicFile(file)

    fun read(): SavedComparison? {
        try {
            if (!atomic.baseFile.exists() && !File(atomic.baseFile.path + ".bak").exists()) return null
            val bytes = atomic.openRead().use { input ->
                if (input.channel.size() > MAX_BYTES) throw IOException("Comparison cache too large")
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (out.size().toLong() + count > MAX_BYTES) throw IOException("Comparison cache too large")
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            val parser = JSONTokener(text)
            val json = parser.nextValue() as? JSONObject ?: throw IOException("Bad comparison cache")
            if (parser.nextClean() != '\u0000') throw IOException("Extra comparison data")
            if (json.long("version") != VERSION) throw IOException("Unknown comparison cache version")
            val scope = json.string("scope").takeIf { it.isNotEmpty() } ?: throw IOException("Missing scope")
            val checkedAt = json.long("checkedAt").takeIf { it > 0 } ?: throw IOException("Bad check time")
            val scannedAt = json.long("scannedAt").takeIf { it > 0 } ?: throw IOException("Bad scan time")
            val array = json.get("rows") as? JSONArray ?: throw IOException("Bad rows")
            if (array.length() > MAX_ROWS) throw IOException("Too many comparison rows")
            val rows = LinkedHashMap<String, SavedDiffRow>()
            for (i in 0 until array.length()) {
                val row = array.get(i) as? JSONObject ?: throw IOException("Bad comparison row")
                val key = row.string("key").takeIf { it.isNotEmpty() } ?: throw IOException("Bad key")
                val fingerprint = RowFingerprint(
                    row.string("source"), row.string("uri"), row.string("relativePath"), row.long("size"),
                    row.long("modifiedAt"), row.long("capturedAt"),
                    BackupStatus.valueOf(row.string("status")), row.nullableString("path"), row.nullableString("sha"),
                    row.nullableString("marker"),
                )
                val side = DiffSide.valueOf(row.string("side"))
                val reason = row.nullableString("reason")?.let(DiffReason::valueOf)
                val valid = when (side) {
                    DiffSide.BOTH -> fingerprint.status == BackupStatus.DONE && reason == null
                    DiffSide.PHONE_ONLY -> fingerprint.status == BackupStatus.NAS_GONE && reason == DiffReason.NAS_MISSING
                    DiffSide.NAS_ONLY -> fingerprint.status == BackupStatus.PHONE_GONE && reason == DiffReason.PHONE_MISSING
                    // Only derived live, never saved.
                    DiffSide.NOT_BACKED_UP -> false
                    DiffSide.UNKNOWN -> reason != null
                }
                if (!valid || fingerprint.marker !in setOf(null, DELETED_IN_APP, IMPORT_UNSETTLED) ||
                    (side != DiffSide.UNKNOWN && (fingerprint.remotePath == null || fingerprint.marker == IMPORT_UNSETTLED))
                ) {
                    throw IOException("Invalid comparison result")
                }
                if (rows.put(key, SavedDiffRow(fingerprint, side, reason)) != null) throw IOException("Duplicate comparison row")
            }
            return SavedComparison(scope, checkedAt, scannedAt, rows)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Cannot read comparison cache", e)
        }
    }

    fun write(saved: SavedComparison) {
        if (saved.rows.size > MAX_ROWS) throw IOException("Too many comparison rows")
        val rows = JSONArray()
        saved.rows.forEach { (key, value) ->
            val f = value.fingerprint
            rows.put(
                JSONObject().put("key", key).put("source", f.source).put("uri", f.uri).put("size", f.size)
                    .put("relativePath", f.relativePath).put("modifiedAt", f.modifiedAt).put("capturedAt", f.capturedAt)
                    .put("status", f.status.name).put("path", f.remotePath ?: JSONObject.NULL)
                    .put("sha", f.sha256 ?: JSONObject.NULL).put("marker", f.marker ?: JSONObject.NULL)
                    .put("side", value.side.name).put("reason", value.reason?.name ?: JSONObject.NULL),
            )
        }
        val bytes = JSONObject().put("version", VERSION).put("scope", saved.scope).put("checkedAt", saved.checkedAt)
            .put("scannedAt", saved.scannedAt).put("rows", rows).toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) throw IOException("Comparison cache too large")
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (e: Exception) {
            atomic.failWrite(stream)
            throw IOException("Cannot save comparison cache", e)
        }
    }

    private fun JSONObject.string(name: String): String = get(name) as? String ?: throw IOException("Bad $name")
    private fun JSONObject.nullableString(name: String): String? =
        if (isNull(name) && has(name)) null else string(name)
    private fun JSONObject.long(name: String): Long =
        (get(name) as? Number)?.toString()?.toLongOrNull() ?: throw IOException("Bad $name")

    companion object {
        private const val VERSION = 1L
        const val MAX_ROWS = 250_000
        const val MAX_BYTES = 64 * 1024 * 1024
    }
}
