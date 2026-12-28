// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity

/** One shown item of a differences group: the listed entry with the backup row it was listed with. */
data class DifferenceItem(val entry: DiffEntry, val row: BackupFileEntity) {
    val id: String get() = entry.id
}

/** The entries of [side], or all entries when [side] is null, in their listed order. */
fun DiffSnapshot.filtered(side: DiffSide?): List<DiffEntry> = if (side == null) entries else entries.filter { it.side == side }

/**
 * Immutable, ordered snapshot of the entries of one side, paged through one at a time. Entries listed later never join
 * it. Only entries with a backup row are part of it; NAS files without a row are only listed, never acted on.
 */
class DifferenceGroup private constructor(
    val side: DiffSide,
    val items: List<DifferenceItem>,
    private val currentId: String,
) {
    init {
        require(items.isNotEmpty()) { "A group needs at least one item" }
        require(items.map { it.id }.toSet().size == items.size) { "Group ids must be unique" }
        require(items.any { it.id == currentId }) { "The current id must be part of the group" }
    }

    val current: DifferenceItem get() = items[currentIndex]

    val total: Int get() = items.size

    /** 1-based position of [current] within this group. */
    val position: Int get() = currentIndex + 1

    private val currentIndex: Int get() = items.indexOfFirst { it.id == currentId }

    /** Moves to the next item of this group, staying on the last item at the end. */
    fun moveNext(): DifferenceGroup = select(items[minOf(currentIndex + 1, items.lastIndex)].id)

    /** Selects an item of this group. An id outside the group leaves the selection unchanged. */
    fun select(id: String): DifferenceGroup =
        if (id == currentId || items.none { it.id == id }) this else DifferenceGroup(side, items, id)

    companion object {
        /** Snapshot of the entries of [side] with a backup row, starting at [startId] when it is one of them. */
        fun of(side: DiffSide, entries: List<DiffEntry>, startId: String? = null): DifferenceGroup? {
            val items = entries.filter { it.side == side && !it.viewOnly }.distinctBy { it.id }.mapNotNull { e -> e.row?.let { DifferenceItem(e, it) } }
            val start = items.firstOrNull { it.id == startId } ?: items.firstOrNull() ?: return null
            return DifferenceGroup(side, items, start.id)
        }
    }
}
