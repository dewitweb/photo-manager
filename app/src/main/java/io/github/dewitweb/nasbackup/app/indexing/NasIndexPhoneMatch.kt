// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import io.github.dewitweb.nasbackup.app.gallery.PhonePresence
import io.github.dewitweb.nasbackup.app.gallery.PhoneSearchResult
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import java.io.IOException

data class IndexedPhoneCheck(val presence: PhonePresence, val matches: List<ScannedFile> = emptyList())

/**
 * Uses PhoneSearch with its save callback set to NOT_SAVED. The result is display evidence only.
 * Both NAS reads are fresh; indexed hashes are never used as proof. Caller closes the NAS on cancel or stall.
 */
class NasIndexPhoneMatch(
    private val scan: NasIndexScan,
    /** Full original access to every kind and mounted volume; PhoneSearch also checks pending and unseen storage. */
    private val completeAccess: () -> Boolean,
    /** Combined phone MediaStore and applied-scan epochs; null if they cannot be obtained. */
    private val phoneEpoch: () -> Any?,
    private val search: suspend (NasMedia) -> PhoneSearchResult,
) {
    suspend fun check(path: String): PhonePresence {
        return try {
            if (!completeAccess()) return PhonePresence.UNKNOWN
            val epoch = phoneEpoch() ?: return PhonePresence.UNKNOWN
            val before = (scan.hashFile(path) as? NasIndexResult.Done<NasIndexFile>)?.value ?: return PhonePresence.UNKNOWN
            val kind = MediaTypes.kindOf(path.substringAfterLast('/')) ?: return PhonePresence.UNKNOWN
            val entry = RemoteEntry(path, path.substringAfterLast('/'), before.node.size ?: return PhonePresence.UNKNOWN, false, before.node.modifiedAt)
            val found = search(NasMedia(entry, kind))
            val after = (scan.hashFile(path) as? NasIndexResult.Done<NasIndexFile>)?.value ?: return PhonePresence.UNKNOWN
            if (completeAccess() && epoch == phoneEpoch() && before == after) found.presence else PhonePresence.UNKNOWN
        } catch (_: IOException) {
            PhonePresence.UNKNOWN
        } catch (_: SecurityException) {
            PhonePresence.UNKNOWN
        } catch (_: UnsupportedOperationException) {
            PhonePresence.UNKNOWN
        }
    }
}
