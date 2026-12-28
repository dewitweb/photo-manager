// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.util.Log
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

/** Why the viewer shows a phone presence. */
enum class PresenceReason {
    /** From the last phone scan and the backup records. */
    SCAN,

    /** Search: a phone file has the same content, and that was saved, so later scans know it too. */
    FOUND,

    /** Search: a phone file has the same content, but this was not saved (several copies, work running, record in use). */
    FOUND_NOT_SAVED,

    /** Search: the whole gallery was seen and no phone file has the same content. */
    NOT_FOUND,
    NO_ACCESS,
    VIDEOS_OFF,
    NO_ORIGINAL,
    NOT_MOUNTED,
    PENDING,
    SCAN_FAILED,
    UNREADABLE,
    PHONE_CHANGED,
    NAS_CHANGED,
    NAS_ERROR,
}

/** Phone presence with its reason; [presence] is null while the file is in a restore that is not finished. */
data class PresenceInfo(val presence: PhonePresence?, val reason: PresenceReason)

/** Bytes compared so far by a search, of [totalBytes]. */
data class SearchProgress(val doneBytes: Long, val totalBytes: Long)

/** What the phone lets a search see now. */
data class PhoneAccess(
    val canReadImages: Boolean,
    val canReadVideos: Boolean,
    val includeVideos: Boolean,
    /** ACCESS_MEDIA_LOCATION: originals can be read without redaction. */
    val canReadOriginals: Boolean,
    /** Every storage volume of the phone is mounted and known to MediaStore. */
    val storageMounted: Boolean,
)

/** One full MediaStore query: [files] the finished photos/videos; [skipped] rows it could not read; [pending] items still being written (null: not known). */
data class PhoneScan(val files: List<ScannedFile>, val skipped: Int, val pending: Int?)

/** The phone's photos/videos as a search needs them. Blocking; called on an I/O thread. */
interface PhoneMedia {
    /** Changes whenever MediaStore changes anything (version and generation of every volume). */
    fun epoch(): Any

    fun scan(includeVideos: Boolean): PhoneScan

    /** [file] as MediaStore reports it now; null when it is gone or pending. */
    fun current(file: ScannedFile): ScannedFile?

    /** The original bytes of [file], without redaction. */
    fun openOriginal(file: ScannedFile): InputStream
}

/**
 * The one phone file [file] whose content is the NAS file [remotePath], verified at [phoneEpoch] and [scanEpoch], while
 * the NAS file was [nasEntry].
 */
data class FoundMatch(
    val file: ScannedFile,
    val sha256: String,
    val remotePath: String,
    val phoneEpoch: Any,
    val scanEpoch: Long,
    val nasEntry: RemoteEntry,
)

/** CHANGED: the phone or the app's scans changed. NAS_CHANGED: the NAS file is not the one hashed. NAS_ERROR: not read. */
enum class SaveResult { SAVED, NOT_SAVED, CHANGED, NAS_CHANGED, NAS_ERROR }

/**
 * "Search on phone" for one NAS file whose phone presence is unknown. Read-only, except [save] of one verified match.
 *
 * A fresh NAS stat and a fresh full MediaStore scan are taken. A phone file of exactly the NAS size is only a candidate:
 * candidates are hashed from their original bytes and the NAS file is streamed once over its own connection ([connect])
 * and hashed. Without candidates nothing is streamed. ABSENT needs the whole gallery seen (full access, every volume
 * mounted, no known phone file on storage the scan could not see, nothing pending, no unreadable row), every candidate read completely, and the phone, the app's scans and the
 * NAS file unchanged after the check; PRESENT needs a fresh hash match under the same conditions. Anything else is
 * UNKNOWN with its reason, never ABSENT. Reads stalled for [stallMillis] end the search (the connection is closed);
 * a large file that keeps progressing has no time limit. Cancelling closes the connection and publishes nothing.
 */
class PhoneSearch(
    private val access: suspend () -> PhoneAccess,
    private val phone: PhoneMedia,
    private val connect: suspend () -> RemoteFs,
    /** Changes with every phone scan the app applies. */
    private val scanEpoch: () -> Long,
    /** Saves a unique match (under the scan lock, compare-and-set); see [SaveResult]. */
    private val save: suspend (FoundMatch) -> SaveResult,
    /**
     * Whether a known phone file outside the scan ([seen] keys) is on storage the scan could not see, e.g. a removed
     * memory card; then no file can be proven absent.
     */
    private val unseenStorage: suspend (seen: Set<String>) -> Boolean,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val stallMillis: Long = STALL_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onMatches: (List<ScannedFile>) -> Unit = {},
) {
    suspend fun search(media: NasMedia, onProgress: (SearchProgress) -> Unit = {}): PhoneSearchResult {
        val access = access()
        scopeProblem(media.kind, access)?.let { return unknown(it) }
        val epoch = scanEpoch()
        val remote = try {
            connect()
        } catch (_: IOException) {
            return unknown(PresenceReason.NAS_ERROR)
        } catch (_: NasNotConfiguredException) {
            return unknown(PresenceReason.NAS_ERROR)
        }
        val outcome = try {
            watched(remote) { watch -> check(remote, media, access, epoch, watch, onProgress) }
        } finally {
            runCatching { remote.close() }.onFailure { Log.w(TAG, "NAS connection not closed: ${it.javaClass.simpleName}") }
        }
        return when (outcome) {
            is Outcome.Done -> outcome.result
            // A removed memory card is not in the scan and may not be listed as a storage volume either.
            is Outcome.NotFound -> if (unseenStorage(outcome.seen)) {
                unknown(PresenceReason.NOT_MOUNTED)
            } else {
                PhoneSearchResult(PhonePresence.ABSENT, PresenceReason.NOT_FOUND)
            }
            is Outcome.Unique -> when (save(outcome.match)) {
                SaveResult.SAVED -> PhoneSearchResult(PhonePresence.PRESENT, PresenceReason.FOUND)
                SaveResult.NOT_SAVED -> PhoneSearchResult(PhonePresence.PRESENT, PresenceReason.FOUND_NOT_SAVED)
                SaveResult.CHANGED -> unknown(PresenceReason.PHONE_CHANGED)
                SaveResult.NAS_CHANGED -> unknown(PresenceReason.NAS_CHANGED)
                SaveResult.NAS_ERROR -> unknown(PresenceReason.NAS_ERROR)
            }
        }
    }

    private sealed interface Outcome {
        data class Done(val result: PhoneSearchResult) : Outcome
        data class Unique(val match: FoundMatch) : Outcome

        /** No phone file has the content; [seen] are the keys of the scan. */
        data class NotFound(val seen: Set<String>) : Outcome
    }

    /** Last progress of a search; a stalled one is ended by closing its connection. */
    private inner class Watch {
        private val last = AtomicLong(clock())

        @Volatile
        var isActive: () -> Boolean = { true }

        @Volatile
        var stalled = false

        /** The phone file being read; closed with the connection, so a blocked phone read ends too. */
        @Volatile
        var reading: java.io.Closeable? = null

        fun closeReading() {
            runCatching { reading?.close() }.onFailure { Log.w(TAG, "Phone file not closed: ${it.javaClass.simpleName}") }
        }

        fun touch() = last.set(clock())

        fun idleMillis() = clock() - last.get()
    }

    /** Runs [block] on [io]; a stall or a cancel closes [remote], so a blocked read ends at once. */
    private suspend fun <T> watched(remote: RemoteFs, block: (Watch) -> T): T = coroutineScope {
        val watch = Watch()
        val work = async(io) {
            val job = coroutineContext.job
            watch.isActive = { job.isActive }
            block(watch)
        }
        val dog = launch {
            val every = (stallMillis / 4).coerceIn(1, 1_000)
            while (isActive) {
                delay(every)
                if (watch.idleMillis() > stallMillis) {
                    watch.stalled = true
                    runCatching { remote.close() }.onFailure { Log.w(TAG, "NAS connection not closed: ${it.javaClass.simpleName}") }
                    watch.closeReading()
                    break
                }
            }
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            runCatching { remote.close() }.onFailure { Log.w(TAG, "NAS connection not closed: ${it.javaClass.simpleName}") }
            watch.closeReading()
            throw e
        } finally {
            dog.cancel()
        }
    }

    private fun check(
        remote: RemoteFs,
        media: NasMedia,
        access: PhoneAccess,
        epoch: Long,
        watch: Watch,
        onProgress: (SearchProgress) -> Unit,
    ): Outcome {
        val before = try {
            remote.stat(media.path)
        } catch (_: IOException) {
            return done(PresenceReason.NAS_ERROR)
        }
        if (before == null || before.isDirectory || !before.sameAs(media.entry)) return done(PresenceReason.NAS_CHANGED)
        val phoneEpoch = phone.epoch()
        val scan = try {
            phone.scan(access.includeVideos)
        } catch (_: SecurityException) {
            return done(PresenceReason.NO_ACCESS)
        } catch (_: IOException) {
            return done(PresenceReason.SCAN_FAILED)
        }
        if (scan.skipped > 0 || scan.pending == null) return done(PresenceReason.SCAN_FAILED)
        if (scan.pending > 0) return done(PresenceReason.PENDING)
        val candidates = scan.files.filter { it.size == before.size }
        watch.touch()
        if (candidates.isEmpty()) return verified(remote, before, phoneEpoch, epoch, emptyList()) ?: absent(scan)
        if (!access.canReadOriginals) return done(PresenceReason.NO_ORIGINAL)

        val total = before.size + candidates.sumOf { it.size }
        var base = 0L
        var reported = 0L
        val count = { bytes: Long ->
            if (!watch.isActive()) throw CancellationException("Search cancelled")
            watch.touch()
            if (base + bytes - reported >= REPORT_BYTES) {
                reported = base + bytes
                onProgress(SearchProgress(reported, total))
            }
        }
        val phoneHashes = candidates.associateWith { file ->
            val hashed = try {
                phone.openOriginal(file).use { input ->
                    watch.reading = input
                    try {
                        Sha256.of(input, count)
                    } finally {
                        watch.reading = null
                    }
                }
            } catch (_: IOException) {
                return done(PresenceReason.UNREADABLE)
            } catch (_: SecurityException) {
                return done(PresenceReason.UNREADABLE)
            } catch (_: UnsupportedOperationException) {
                return done(PresenceReason.UNREADABLE)
            }
            // A shorter or longer read is not the original (truncated, transcoded): it proves nothing.
            if (hashed.bytes != file.size) return done(PresenceReason.UNREADABLE)
            base += file.size
            hashed.hex
        }
        val nas = try {
            remote.openRead(media.path).use { Sha256.of(it, count) }
        } catch (_: IOException) {
            return done(PresenceReason.NAS_ERROR)
        }
        if (nas.bytes != before.size) return done(PresenceReason.NAS_CHANGED)
        verified(remote, before, phoneEpoch, epoch, candidates)?.let { return it }
        val matches = candidates.filter { phoneHashes.getValue(it) == nas.hex }
        onMatches(matches)
        return when (matches.size) {
            0 -> absent(scan)
            1 -> Outcome.Unique(FoundMatch(matches.single(), nas.hex, media.path, phoneEpoch, epoch, before))
            else -> done(PresenceReason.FOUND_NOT_SAVED, PhonePresence.PRESENT)
        }
    }

    /** Null when the phone, the app's scans, [candidates] and the NAS file are unchanged since the check started. */
    private fun verified(remote: RemoteFs, before: RemoteEntry, phoneEpoch: Any, epoch: Long, candidates: List<ScannedFile>): Outcome? {
        try {
            if (candidates.any { phone.current(it) != it } || phone.epoch() != phoneEpoch || scanEpoch() != epoch) {
                return done(PresenceReason.PHONE_CHANGED)
            }
        } catch (_: SecurityException) {
            return done(PresenceReason.PHONE_CHANGED)
        }
        val after = try {
            remote.stat(before.path)
        } catch (_: IOException) {
            return done(PresenceReason.NAS_ERROR)
        }
        return if (after == null || !after.sameAs(before)) done(PresenceReason.NAS_CHANGED) else null
    }

    private fun done(reason: PresenceReason, presence: PhonePresence = PhonePresence.UNKNOWN) = Outcome.Done(PhoneSearchResult(presence, reason))

    private fun absent(scan: PhoneScan) = Outcome.NotFound(scan.files.mapTo(HashSet()) { it.key })

    private fun unknown(reason: PresenceReason) = PhoneSearchResult(PhonePresence.UNKNOWN, reason)

    private fun RemoteEntry.sameAs(other: RemoteEntry) = size == other.size && modifiedAt == other.modifiedAt && isDirectory == other.isDirectory

    companion object {
        const val STALL_MS = 60_000L
        private const val TAG = "NasBackupMissing"
        private const val REPORT_BYTES = 256L * 1024

        /** Why a search cannot see every phone file that could be this NAS file; null when it can. */
        fun scopeProblem(kind: MediaKind, access: PhoneAccess): PresenceReason? = when {
            kind == MediaKind.IMAGE && !access.canReadImages -> PresenceReason.NO_ACCESS
            kind == MediaKind.VIDEO && !access.canReadVideos -> PresenceReason.NO_ACCESS
            kind == MediaKind.VIDEO && !access.includeVideos -> PresenceReason.VIDEOS_OFF
            !access.storageMounted -> PresenceReason.NOT_MOUNTED
            else -> null
        }
    }
}

/** Result of one search; see [PhoneSearch]. */
data class PhoneSearchResult(val presence: PhonePresence, val reason: PresenceReason)
