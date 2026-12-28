// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "nas_index_runs", indices = [Index("scope")])
data class NasIndexRun(
    @PrimaryKey val id: String,
    val scope: String,
    val photoRoot: String,
    val selectedRoot: String,
    val generation: Long,
    val state: String = "QUEUED",
    val attempt: String? = null,
    val problem: String? = null,
    val completedFiles: Long = 0,
    val completedFolders: Long = 0,
) {
    fun binding() = NasIndexBinding(scope, photoRoot, selectedRoot, generation)
}

@Entity(tableName = "nas_index_pending", primaryKeys = ["runId", "path"], indices = [Index("runId")])
data class NasIndexPending(val runId: String, val path: String, val kind: String)

/** Cached discovery, not current proof that the file exists or still has this hash. */
@Entity(tableName = "nas_index_files", primaryKeys = ["scope", "photoRoot", "path"], indices = [Index("sha256")])
data class NasIndexPhysicalFile(
    val scope: String,
    val photoRoot: String,
    val path: String,
    val size: Long,
    val modifiedAt: Long,
    val sha256: String,
    val seenRun: String,
)

@Dao
abstract class NasIndexDao {
    @Query("SELECT * FROM nas_index_runs WHERE id = :id")
    abstract fun run(id: String): NasIndexRun?

    @Query("SELECT * FROM nas_index_runs WHERE id = :id")
    abstract fun observeRun(id: String): Flow<NasIndexRun?>

    @Query("SELECT * FROM nas_index_runs WHERE scope = :scope AND photoRoot = :root ORDER BY rowid DESC LIMIT 1")
    abstract fun observeLatest(scope: String, root: String): Flow<NasIndexRun?>

    @Query("SELECT * FROM nas_index_files WHERE scope = :scope AND photoRoot = :root")
    abstract fun observeFiles(scope: String, root: String): Flow<List<NasIndexPhysicalFile>>

    @Query("SELECT * FROM nas_index_files WHERE scope = :scope AND photoRoot = :root AND sha256 = :sha256 ORDER BY path")
    abstract fun candidates(scope: String, root: String, sha256: String): List<NasIndexPhysicalFile>

    @Query("SELECT COUNT(*) FROM nas_index_files WHERE scope = :scope AND photoRoot = :root")
    abstract fun count(scope: String, root: String): Long

    @Query("SELECT COUNT(*) FROM nas_index_files WHERE scope = :scope AND photoRoot = :root")
    abstract fun observeCount(scope: String, root: String): Flow<Long>

    @Query("SELECT COUNT(*) FROM nas_index_runs WHERE scope = :scope AND photoRoot = :root AND state IN ('QUEUED', 'RUNNING', 'PAUSED')")
    protected abstract fun unfinished(scope: String, root: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract fun insertRun(run: NasIndexRun)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract fun insertPending(items: List<NasIndexPending>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun putFile(file: NasIndexPhysicalFile)

    @Query("SELECT * FROM nas_index_pending WHERE runId = :id ORDER BY CASE kind WHEN 'DIR' THEN 0 ELSE 1 END, path LIMIT 1")
    abstract fun next(id: String): NasIndexPending?

    @Query("SELECT COUNT(*) FROM nas_index_pending WHERE runId = :id AND path = :path AND kind = :kind")
    protected abstract fun hasPending(id: String, path: String, kind: String): Int

    @Query("SELECT COUNT(*) FROM nas_index_pending WHERE runId = :id")
    protected abstract fun pendingCount(id: String): Int

    @Query("SELECT path FROM nas_index_pending WHERE runId = :id AND kind = 'FILE'")
    protected abstract fun pendingFiles(id: String): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract fun insertRestrictions(rows: List<NasOriginal>)

    @Query("DELETE FROM nas_index_pending WHERE runId = :id")
    protected abstract fun clearPending(id: String)

    @Query("DELETE FROM nas_index_runs WHERE id = :id AND generation = :generation AND state IN ('QUEUED', 'RUNNING', 'PAUSED')")
    protected abstract fun removeRun(id: String, generation: Long): Int

    @Query("DELETE FROM nas_index_pending WHERE runId = :id AND path = :path AND kind = :kind")
    protected abstract fun removePending(id: String, path: String, kind: String): Int

    @Query("UPDATE nas_index_files SET seenRun = :id WHERE scope = :scope AND photoRoot = :root AND path = :path")
    protected abstract fun markListed(scope: String, root: String, path: String, id: String)

    @Query(
        "DELETE FROM nas_index_files WHERE scope = :scope AND photoRoot = :root AND " +
            "substr(path, 1, length(:prefix)) = :prefix AND NOT EXISTS (" +
            "SELECT 1 FROM nas_index_pending p WHERE p.runId = :id AND " +
            "p.path = CASE WHEN instr(substr(nas_index_files.path, length(:prefix) + 1), '/') = 0 " +
            "THEN nas_index_files.path ELSE :prefix || substr(nas_index_files.path, length(:prefix) + 1, " +
            "instr(substr(nas_index_files.path, length(:prefix) + 1), '/') - 1) END AND " +
            "p.kind = CASE WHEN instr(substr(nas_index_files.path, length(:prefix) + 1), '/') = 0 THEN 'FILE' ELSE 'DIR' END)",
    )
    protected abstract fun retireUnlisted(scope: String, root: String, prefix: String, id: String)

    @Query("UPDATE nas_index_runs SET state = 'RUNNING', attempt = :attempt, problem = NULL WHERE id = :id AND generation = :generation AND state IN ('QUEUED', 'RUNNING')")
    abstract fun claim(id: String, generation: Long, attempt: String): Int

    @Query("UPDATE nas_index_runs SET state = 'QUEUED', attempt = NULL, problem = NULL WHERE id = :id AND generation = :generation AND state = 'PAUSED'")
    abstract fun resume(id: String, generation: Long): Int

    /** Pause before cancelling WorkManager so a late worker cannot publish. */
    @Query("UPDATE nas_index_runs SET state = 'PAUSED', attempt = NULL, problem = :problem WHERE id = :id AND generation = :generation AND state IN ('QUEUED', 'RUNNING')")
    abstract fun pause(id: String, generation: Long, problem: String): Int

    @Query("UPDATE nas_index_runs SET state = 'PAUSED', attempt = NULL, problem = :problem WHERE id = :id AND generation = :generation AND state = 'RUNNING' AND attempt = :attempt")
    abstract fun pauseAttempt(id: String, generation: Long, attempt: String, problem: String): Int

    @Query("UPDATE nas_index_runs SET completedFolders = completedFolders + 1 WHERE id = :id")
    protected abstract fun folderDone(id: String)

    @Query("UPDATE nas_index_runs SET completedFiles = completedFiles + 1 WHERE id = :id")
    protected abstract fun fileDone(id: String)

    @Query("UPDATE nas_index_runs SET state = 'FINISHED', attempt = NULL WHERE id = :id AND generation = :generation AND state = 'RUNNING' AND attempt = :attempt")
    protected abstract fun setFinished(id: String, generation: Long, attempt: String): Int

    @Transaction
    open fun start(run: NasIndexRun): Boolean {
        require(run.id.isNotBlank() && run.scope.isNotBlank() && run.state == "QUEUED" && run.attempt == null)
        require(validPath(run.photoRoot) && validPath(run.selectedRoot) && under(run.selectedRoot, run.photoRoot))
        if (unfinished(run.scope, run.photoRoot) != 0) return false
        insertRun(run)
        insertPending(listOf(NasIndexPending(run.id, run.selectedRoot, "DIR")))
        return true
    }

    /** Preserve pending file restrictions before forgetting the unfinished run and invalidating its workers. */
    @Transaction
    open fun discard(id: String, generation: Long): Boolean {
        val saved = run(id) ?: return false
        if (saved.generation != generation || saved.state !in setOf("QUEUED", "RUNNING", "PAUSED")) return false
        val paths = pendingFiles(id)
        require(validPath(saved.photoRoot) && validPath(saved.selectedRoot) && under(saved.selectedRoot, saved.photoRoot))
        require(paths.all { validPath(it) && it != saved.photoRoot && under(it, saved.selectedRoot) })
        val host = saved.scope.split('\n').getOrNull(2).orEmpty()
        insertRestrictions(paths.map { NasOriginal(host, saved.photoRoot, it) })
        clearPending(id)
        check(removeRun(id, generation) == 1)
        return true
    }

    fun active(id: String, binding: NasIndexBinding, attempt: String): Boolean =
        run(id)?.let { it.binding() == binding && it.state == "RUNNING" && it.attempt == attempt } == true

    /** Children and removal of the completed directory are one checkpoint. */
    @Transaction
    open fun saveFolder(id: String, binding: NasIndexBinding, attempt: String, folder: NasIndexFolder): Boolean {
        if (!active(id, binding, attempt) || hasPending(id, folder.path, "DIR") != 1) return false
        val paths = folder.folders + folder.files
        require(paths.distinct().size == paths.size && paths.all { directChild(folder.path, it) })
        folder.files.forEach { markListed(binding.scope, binding.photoRoot, it, id) }
        insertPending(folder.folders.map { NasIndexPending(id, it, "DIR") } + folder.files.map { NasIndexPending(id, it, "FILE") })
        val prefix = if (folder.path == "/") "/" else "${folder.path}/"
        retireUnlisted(binding.scope, binding.photoRoot, prefix, id)
        check(removePending(id, folder.path, "DIR") == 1)
        folderDone(id)
        return true
    }

    /** The physical path and removal of its pending item are one checkpoint. */
    @Transaction
    open fun saveFile(id: String, binding: NasIndexBinding, attempt: String, file: NasIndexFile): Boolean {
        if (!active(id, binding, attempt) || hasPending(id, file.path, "FILE") != 1) return false
        val size = requireNotNull(file.node.size)
        val modified = requireNotNull(file.node.modifiedAt).toEpochMilli()
        putFile(NasIndexPhysicalFile(binding.scope, binding.photoRoot, file.path, size, modified, file.sha256, id))
        check(removePending(id, file.path, "FILE") == 1)
        fileDone(id)
        return true
    }

    /** This marks traversal finished, not a current or complete inventory. Unvisited subtrees remain historical. */
    @Transaction
    open fun finish(id: String, binding: NasIndexBinding, attempt: String): Boolean =
        active(id, binding, attempt) && pendingCount(id) == 0 && setFinished(id, binding.generation, attempt) == 1

    private fun validPath(path: String): Boolean = path == "/" || path.startsWith("/") &&
        path.substring(1).split('/').all { it.isNotEmpty() && it != "." && it != ".." && '\\' !in it && '\u0000' !in it }

    private fun under(path: String, root: String): Boolean =
        path == root || if (root == "/") path.startsWith("/") else path.startsWith("$root/")

    private fun directChild(parent: String, path: String): Boolean {
        if (!validPath(path)) return false
        val prefix = if (parent == "/") "/" else "$parent/"
        return path.startsWith(prefix) && '/' !in path.removePrefix(prefix)
    }
}
