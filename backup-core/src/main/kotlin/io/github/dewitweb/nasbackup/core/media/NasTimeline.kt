// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import java.time.ZoneId

/** Orders the media of a [NasMonth] newest first by capture date, like the Phone tab timeline. */
object NasTimeline {
    /**
     * The capture date of a file is [known] (by NAS path, e.g. from the backup database), else the date in its name.
     * Inside a month, files without such a date follow the dated ones (the folder only gives the month); in the group
     * without a month, the modification time is used instead. Ties go by modification time, then name, newest first.
     */
    fun order(group: NasMonth, known: Map<String, Long>, zone: ZoneId): NasMonth {
        val dated = group.media.associateWith { media ->
            known[media.path] ?: FileNameDates.parse(media.name, zone)
                ?: media.entry.modifiedAt?.toEpochMilli()?.takeIf { group.month == null }
        }
        val order = compareBy<NasMedia> { dated[it] == null }
            .thenByDescending { dated[it] }
            .thenByDescending { it.entry.modifiedAt }
            .thenByDescending { it.name }
        return group.copy(media = group.media.sortedWith(order))
    }
}
