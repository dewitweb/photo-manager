// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import java.io.IOException

/** What the Settings row shows about the exclusions. Before the first value there is no summary at all (null). */
sealed interface ExclusionsSummary {
    /** The stored exclusions cannot be read; nothing is known about them. */
    data object Unreadable : ExclusionsSummary

    /** [rules] are the readable folder, app and single-photo rules; [damaged] are the entries that cannot be read. */
    data class Counts(val rules: Int, val damaged: Int) : ExclusionsSummary
}

/** Summarises the stored exclusions. Only an [IOException] from the store means unreadable; other errors pass on. */
fun exclusionsSummary(rules: Flow<MediaExclusions>, damaged: Flow<Int>): Flow<ExclusionsSummary> =
    combine<MediaExclusions, Int, ExclusionsSummary>(rules, damaged) { stored, broken ->
        ExclusionsSummary.Counts(rules = stored.folders.size + stored.apps.size + stored.photos.size, damaged = broken)
    }.catch { e ->
        if (e !is IOException) throw e
        emit(ExclusionsSummary.Unreadable)
    }
