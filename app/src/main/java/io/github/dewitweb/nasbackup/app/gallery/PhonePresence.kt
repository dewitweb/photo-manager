// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IMPORTED_PREFIX
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED

/** Whether the original of a NAS file is on this phone now, as far as the last phone scan can prove. */
enum class PhonePresence { PRESENT, ABSENT, UNKNOWN }

/** Phone presence per NAS path, made from one phone scan and the backup records; see [of]. */
class PhonePresenceIndex(private val present: Set<String>, private val absent: Set<String>) {
    fun of(remotePath: String): PhonePresence = when (remotePath) {
        in present -> PhonePresence.PRESENT
        in absent -> PhonePresence.ABSENT
        else -> PhonePresence.UNKNOWN
    }

    companion object {
        /**
         * [rows]: the phone media records right after a scan was applied; [scanned]: the keys that scan found.
         * PRESENT: a record backed up to the path is in the scan and unchanged since its backup (a changed file has no
         * backup record any more). ABSENT: every record of the path is gone from the phone (deleted, trashed or pending)
         * where the scan could see it ([covers]), or an imported record compared with this phone and not found
         * ([readable]: the kind is fully readable now). Otherwise UNKNOWN: no record (e.g. uploaded before this database),
         * a file held while its content is compared, storage not mounted, no access, or an import not compared yet.
         */
        fun of(
            rows: List<BackupFileEntity>,
            scanned: Set<String>,
            covers: (BackupFileEntity) -> Boolean,
            readable: (BackupFileEntity) -> Boolean,
        ): PhonePresenceIndex {
            val present = HashSet<String>()
            val absent = HashSet<String>()
            rows.filter { it.remotePath != null }.groupBy { it.remotePath!! }.forEach { (path, records) ->
                when {
                    records.any { it.key in scanned && (it.status == BackupStatus.DONE || it.status == BackupStatus.NAS_GONE) } -> present += path
                    records.all { it.key !in scanned && it.isGoneFromPhone && it.provenGone(covers, readable) } -> absent += path
                }
            }
            return PhonePresenceIndex(present, absent)
        }

        private val BackupFileEntity.isGoneFromPhone: Boolean
            get() = status == BackupStatus.PHONE_GONE || status == BackupStatus.BOTH_GONE

        private fun BackupFileEntity.provenGone(covers: (BackupFileEntity) -> Boolean, readable: (BackupFileEntity) -> Boolean) =
            if (key.startsWith(IMPORTED_PREFIX)) lastError != IMPORT_UNSETTLED && readable(this) else covers(this)
    }
}
