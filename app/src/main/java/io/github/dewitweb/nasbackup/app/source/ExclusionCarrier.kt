// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.Move
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.settings.ExclusionStore
import kotlinx.coroutines.flow.first
import java.io.IOException

/**
 * What each of these excluded photos is in this scan (old to new), only for those that changed:
 * - still the same photo under its key ([ExcludedPhoto.isStill]): its new size, dates or folder;
 * - gone from its key: the one new file with the same name, size and dates. When its key is gone too and its content is
 *   known it is compared by hash instead ([ExclusionCarrier.beforeMove]); when its key was given to another file, the
 *   scan overwrites its record, so this is the last moment to follow it. So it is for a photo whose NAS copy the user
 *   deleted to keep it on the phone only ([BackupStatus.EXCLUDED]): the scan drops that record, with its hash.
 * [known] are the rows from before this scan and [covers] tells which of them it could see. When more than one file could
 * be the photo nothing moves: backing up an excluded photo is better than leaving out one the user did not exclude.
 */
fun Set<ExcludedPhoto>.carried(
    scanned: List<ScannedFile>,
    known: List<BackupFileEntity>,
    covers: (BackupFileEntity) -> Boolean,
): Map<ExcludedPhoto, ExcludedPhoto> {
    val found = scanned.map(ExcludedPhoto::of)
    val foundByKey = found.associateBy { it.key }
    val rows = known.associateBy { it.key }
    val foundByLook by lazy { found.groupBy { it.look } }
    val knownByLook by lazy { known.groupingBy { ExcludedPhoto.of(it).look }.eachCount() }
    val changes = LinkedHashMap<ExcludedPhoto, ExcludedPhoto>()
    for (photo in this) {
        val now = foundByKey[photo.key]
        if (now != null && photo.isStill(now)) {
            if (now != photo) changes[photo] = now
            continue
        }
        val row = rows[photo.key] ?: continue
        val last = ExcludedPhoto.of(row)
        val comparedByHash = row.sha256 != null && row.status != BackupStatus.EXCLUDED
        if (!photo.isStill(last) || now == null && (comparedByHash || !covers(row))) continue
        if (knownByLook[last.look] != 1) continue
        val moved = foundByLook[last.look]?.singleOrNull() ?: continue
        changes[photo] = moved
    }
    return changes
}

private val ExcludedPhoto.look get() = copy(key = "", relativePath = name)

/** Lets the exclusions of single photos follow their files. Call with the scan lock held. */
class ExclusionCarrier(
    private val store: ExclusionStore,
    /** The recorded phone photos and videos. */
    private val known: suspend () -> List<BackupFileEntity>,
    private val warn: (String) -> Unit = {},
) {
    /**
     * Call before the scan is applied, so a stop in between cannot lose an exclusion. False when the exclusions could not
     * be read or written; then no photo may be uploaded, as an excluded photo may look like a new one, and the scan must not
     * be applied: the next one needs the rows as they are to follow the photos.
     */
    suspend fun beforeScan(scanned: List<ScannedFile>, covers: (BackupFileEntity) -> Boolean): Boolean = safely {
        val photos = store.exclusions.first().photos
        if (photos.isNotEmpty()) store.replacePhotos(photos.carried(scanned, known(), covers))
    }

    /**
     * The exclusion of a photo found by its content under a new key goes to that key. Call before the backup record moves:
     * afterwards a stop in between would leave the exclusion on a key without a record, and the photo would be backed up.
     * False when the exclusions could not be read or written; then the record must not move and no photo may be uploaded.
     */
    suspend fun beforeMove(moves: List<Move>): Boolean = safely {
        val photos = store.exclusions.first().photos.groupBy { it.key }
        store.replacePhotos(
            moves.flatMap { (old, found) ->
                photos[old.key].orEmpty().filter { it.isStill(ExcludedPhoto.of(old)) }.map { it to ExcludedPhoto.of(found) }
            }.toMap(),
        )
    }

    private suspend fun safely(work: suspend () -> Unit): Boolean = try {
        work()
        true
    } catch (e: IOException) {
        warn("Photo exclusions not updated: ${e.javaClass.simpleName}")
        false
    }
}
