// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs

/**
 * A restriction, not evidence that a file exists or is safe. Blank [host] denotes a portable restriction whose
 * original NAS identity is unknown. Restrictions are additive and survive cache retirement and settings changes.
 */
@Entity(tableName = "nas_originals", primaryKeys = ["host", "root", "path"], indices = [Index("path")])
data class NasOriginal(val host: String, val root: String, val path: String)

/** Locally committed evidence of an actual app upload, never imported from a snapshot. */
@Entity(tableName = "nas_managed_uploads", primaryKeys = ["scope", "path"])
data class NasManagedUpload(val scope: String, val path: String, val sha256: String, val size: Long, val modifiedAt: Long)

@Dao
abstract class NasOriginalLedger {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract fun insertAll(rows: List<NasOriginal>)

    @Query("SELECT * FROM nas_originals")
    abstract fun all(): List<NasOriginal>

    @Query("SELECT EXISTS(SELECT 1 FROM nas_originals) OR EXISTS(SELECT 1 FROM nas_index_pending WHERE kind = 'FILE')")
    abstract fun hasRestrictions(): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM nas_originals WHERE (" +
            "path = :path OR substr(:path, 1, length(path) + 1) = path || '/' OR " +
            "(:descendants AND (:path = '/' OR substr(path, 1, length(:path) + 1) = :path || '/'))))",
    )
    protected abstract fun matches(path: String, descendants: Boolean): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM nas_index_pending WHERE kind = 'FILE' AND (" +
            "path = :path OR substr(:path, 1, length(path) + 1) = path || '/' OR " +
            "(:descendants AND (:path = '/' OR substr(path, 1, length(:path) + 1) = :path || '/'))))",
    )
    protected abstract fun pendingMatches(path: String, descendants: Boolean): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract fun recordManaged(row: NasManagedUpload)

    @Query("SELECT * FROM nas_managed_uploads WHERE scope = :scope AND path = :path")
    abstract fun managed(scope: String, path: String): NasManagedUpload?

    @Query("DELETE FROM nas_managed_uploads WHERE scope = :scope AND path = :path")
    abstract fun forgetManaged(scope: String, path: String)

    /** Local discoveries require a pinned host. Caller holds the NAS mutation mutex and a durable transaction. */
    fun protect(host: String, root: String, paths: List<String>) {
        require(host.isNotBlank())
        insertValidated(paths.map { NasOriginal(host, root, it) })
    }

    /**
     * Imports only restrictions; never imports a host binding or trusts a path from another installation.
     * Call in the same transaction as the rest of the additive import.
     */
    fun importRestrictions(rows: List<NasOriginal>) {
        insertValidated(rows.map { NasOriginal("", it.root, it.path) })
    }

    fun blocks(path: String, descendants: Boolean): Boolean {
        if (!ProtectedRemoteFs.plainAbsolutePath(path)) return true
        // A changed or portable host identity can still name the same NAS. Restrict matching paths on every host.
        return matches(path, descendants) || pendingMatches(path, descendants)
    }

    private fun insertValidated(rows: List<NasOriginal>) {
        require(rows.all {
            ProtectedRemoteFs.plainAbsolutePath(it.root) && ProtectedRemoteFs.plainAbsolutePath(it.path) &&
                it.path != it.root && ProtectedRemoteFs.atOrUnder(it.path, it.root)
        }) { "Invalid original restriction" }
        insertAll(rows)
    }
}
