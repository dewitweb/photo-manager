// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import androidx.room.withTransaction
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.IMPORTED_PREFIX
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.Move
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.data.Settled
import io.github.dewitweb.nasbackup.app.data.UnmatchedExclusion
import io.github.dewitweb.nasbackup.app.data.settleMoves
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

data class ReconcileResult(
    /** Imported rows not compared yet: no media access, a type that is not scanned, or a file that could not be read. */
    val waiting: Int = 0,
    /** Need the user's choice; their phone files are not backed up until then. */
    val unmatchedExclusions: List<UnmatchedExclusion> = emptyList(),
    /** Waiting phone files compared with the imported exclusions in this run and found different. */
    val compared: Set<String> = emptySet(),
)

/**
 * Compares the rows of an imported database backup with the photos/videos on this phone, by content only:
 * - a phone file with the content of an imported backed-up row takes over its backup ([settleMoves]); with its NAS copy
 *   gone it becomes NAS_GONE, so backing it up again is offered, never done without consent;
 * - an imported row whose content is not on the phone shows as missing on the phone (restore offered) once compared;
 *   one gone from the NAS too is dropped, nothing is left to do;
 * - a phone file with the content of an imported exclusion stays excluded. An exclusion without content hash cannot be
 *   matched safely: the phone files with its name and size wait for the user's choice ([unmatched]).
 * Until a row is compared (no access yet, a storage volume not mounted, unreadable file) it stays hidden and holds back
 * uploads of the same size ([held]).
 * Runs under [mediaScanLock], like every scan.
 */
class ImportReconciler(
    private val database: BackupDatabase,
    private val scan: (includeVideos: Boolean) -> List<ScannedFile>,
    private val covers: (includeVideos: Boolean) -> (BackupFileEntity) -> Boolean,
    /** Whether a scan can see files of this type at all (permission and setting), wherever they are stored. */
    private val readable: (includeVideos: Boolean) -> (BackupFileEntity) -> Boolean,
    private val hash: (BackupFileEntity) -> String,
    /** The storage volumes mounted now ([android.provider.MediaStore.getExternalVolumeNames]). */
    private val mountedVolumes: () -> Set<String> = { setOf(PRIMARY_VOLUME) },
    /** For logging: a stop may skip it, so change no data here; [settleMoves] moves the locks itself. */
    private val onSettled: suspend (Settled) -> Unit = {},
    private val mediaScanLock: Mutex = Mutex(),
    /** Called with a scan before it is applied, so the exclusions of single photos can follow their files; false: do not apply it. */
    private val beforeScan: suspend (List<ScannedFile>, (BackupFileEntity) -> Boolean) -> Boolean = { _, _ -> true },
    /** See [settleMoves]. */
    private val beforeMove: suspend (List<Move>) -> Boolean = { true },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val imports get() = database.imports()

    /**
     * [anyStorage]: the user's choice to compare also the files that were on storage this phone does not show now (an SD
     * card that is not inserted); they show as missing when not found.
     * [inNasRoot]: whether the NAS copy of a row is in the NAS folder set up now.
     * Scanning and hashing block, for minutes with many files, so this runs on [io] whatever thread the caller is on.
     */
    suspend fun reconcile(
        includeVideos: Boolean, anyStorage: Boolean = false, inNasRoot: (BackupFileEntity) -> Boolean,
    ): ReconcileResult = withContext(io) { compare(includeVideos, anyStorage, inNasRoot) }

    private suspend fun compare(includeVideos: Boolean, anyStorage: Boolean, inNasRoot: (BackupFileEntity) -> Boolean): ReconcileResult {
        if (imports.unsettled().isEmpty() && imports.importedExclusions().isEmpty()) return ReconcileResult()
        val compared = HashSet<String>()
        mediaScanLock.withLock {
            val scanned = try {
                scan(includeVideos)
            } catch (_: SecurityException) {
                return result(compared)
            } catch (_: IOException) {
                return result(compared)
            }
            val dao = database.files()
            val present = scanned.mapTo(HashSet()) { it.key }
            // Imported rows have no phone URI: a scan never covers them, so it never forgets or changes them.
            val scope = covers(includeVideos)
            val covers = { e: BackupFileEntity -> !e.key.startsWith(IMPORTED_PREFIX) && scope(e) }
            if (!beforeScan(scanned, covers)) return result(compared)
            dao.applyScan(MediaStoreScanner.SOURCE, scanned, covers, inNasRoot)
            val settled = dao.settleMoves(MediaStoreScanner.SOURCE, present, covers, inNasRoot, beforeMove, hash)
            if (settled != Settled()) onSettled(settled)
            if (settled.blocked) return result(compared)
            val unreadable = settled.unreadable + applyExclusions(present, compared)
            if (unreadable == 0) {
                val visible = if (anyStorage) ({ _: BackupFileEntity -> true }) else storageVisible()
                val keys = imports.unsettled().filter { readable(includeVideos)(it) && visible(it) }.map { it.key }
                database.withTransaction {
                    keys.chunked(MAX_KEYS).forEach {
                        imports.settle(it)
                        imports.deleteGoneFromBoth(it)
                    }
                }
            }
        }
        return result(compared)
    }

    /**
     * Whether a scan could see an imported file where it was stored, so not finding it means it is not on this phone:
     * every volume this phone's known files are on is mounted, and for a file from another volume (an SD card) at least
     * one such volume is mounted. A file of unknown storage needs only the first.
     */
    private suspend fun storageVisible(): (BackupFileEntity) -> Boolean {
        val mounted = mountedVolumes()
        val known = imports.liveVolumes().toSet() - LEGACY_VOLUME
        val allKnown = mounted.containsAll(known)
        val removable = allKnown && mounted.any { it != PRIMARY_VOLUME && it != LEGACY_VOLUME }
        return { row ->
            when (row.uri) {
                ImportedStorage.PRIMARY -> true
                ImportedStorage.REMOVABLE -> removable
                else -> allKnown
            }
        }
    }

    /** Returns how many phone files could not be read. */
    private suspend fun applyExclusions(present: Set<String>, compared: MutableSet<String>): Int {
        val bySize = imports.importedExclusions().filter { it.sha256 != null }.groupBy { it.size }
        if (bySize.isEmpty()) return 0
        var unreadable = 0
        val matched = mutableListOf<Triple<BackupFileEntity, String, String>>()
        for (phone in imports.waitingWithoutHash().filter { it.key in present && it.size in bySize }) {
            currentCoroutineContext().ensureActive()
            val sha = try {
                hash(phone)
            } catch (_: IOException) {
                unreadable++
                continue
            } catch (_: SecurityException) {
                unreadable++
                continue
            }
            val exclusion = bySize.getValue(phone.size).firstOrNull { it.sha256 == sha }
            if (exclusion == null) compared += phone.key else matched += Triple(phone, sha, exclusion.key)
        }
        if (matched.isNotEmpty()) database.withTransaction {
            val applied = matched.filter { (phone, sha, _) -> imports.exclude(phone.key, sha, phone.size, phone.modifiedAt) > 0 }
            applied.forEach { (phone, _, importedKey) -> database.locks().move(LockScope.PHONE, importedKey, phone.key) }
            applied.map { it.third }.distinct().chunked(MAX_KEYS).forEach { imports.deleteImported(it) }
        }
        return unreadable
    }

    /** Waiting phone files with the name and size of an imported exclusion without content hash. */
    suspend fun unmatched(): List<UnmatchedExclusion> = imports.unmatched()

    /** The user's choice for [unmatched]: keep them excluded (true) or back them up (false). */
    suspend fun resolve(unmatched: List<UnmatchedExclusion>, exclude: Boolean) = database.withTransaction {
        val done = if (exclude) {
            unmatched.filter { imports.exclude(it.phone.key, null, it.phone.size, it.phone.modifiedAt) > 0 }
                .onEach { database.locks().move(LockScope.PHONE, it.importedKey, it.phone.key) }
        } else {
            unmatched
        }
        done.map { it.importedKey }.distinct().chunked(MAX_KEYS).forEach { imports.deleteImported(it) }
    }

    /**
     * Waiting phone files that must not be uploaded yet: same size as an imported row not compared yet, or as an imported
     * exclusion this run did not compare them with ([compared]), or same name and size as an unmatched exclusion.
     */
    suspend fun held(compared: Set<String>): (BackupFileEntity) -> Boolean {
        val waitingSizes = imports.unsettled().mapTo(HashSet()) { it.size }
        val exclusions = imports.importedExclusions()
        val hashedSizes = exclusions.filter { it.sha256 != null }.mapTo(HashSet()) { it.size }
        val unhashed = exclusions.filter { it.sha256 == null }.mapTo(HashSet()) { it.name to it.size }
        if (waitingSizes.isEmpty() && hashedSizes.isEmpty() && unhashed.isEmpty()) return { false }
        return { row ->
            row.source == MediaStoreScanner.SOURCE && row.sha256 == null &&
                (row.size in waitingSizes || row.size in hashedSizes && row.key !in compared || (row.name to row.size) in unhashed)
        }
    }

    private suspend fun result(compared: Set<String>) = ReconcileResult(imports.unsettled().size, unmatched(), compared)

    private companion object {
        const val MAX_KEYS = 500
        const val PRIMARY_VOLUME = "external_primary"
        const val LEGACY_VOLUME = "external"
    }
}
