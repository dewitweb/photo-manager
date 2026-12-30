// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner

/** The missing-copy groups a user can page through one item at a time. EXCLUDED_NAS_GONE: gone from the NAS, and excluded by the user. */
enum class MissingPhotoGroupKind { PHONE_GONE, NAS_GONE, EXCLUDED_NAS_GONE }

/**
 * Immutable, ordered snapshot of one missing-copy group. Rows that change after [of] never alter it, and navigation
 * stays inside its own items. Every transition returns a new value. A null result means the group is empty, so the
 * caller returns to the notification.
 */
class MissingPhotoGroup private constructor(
    val kind: MissingPhotoGroupKind,
    val items: List<BackupFileEntity>,
    private val currentKey: String,
) {
    init {
        require(items.isNotEmpty()) { "A group needs at least one item" }
        require(items.map { it.key }.toSet().size == items.size) { "Group keys must be unique" }
        require(items.any { it.key == currentKey }) { "The current key must be part of the group" }
    }

    val current: BackupFileEntity get() = items[currentIndex]

    val total: Int get() = items.size

    /** 1-based position of [current] within this group. */
    val position: Int get() = currentIndex + 1

    private val currentIndex: Int get() = items.indexOfFirst { it.key == currentKey }

    /** Moves to the next item of this group, staying on the last item at the end. */
    fun moveNext(): MissingPhotoGroup = withIndex(minOf(currentIndex + 1, items.lastIndex))

    /** Moves to the previous item of this group, staying on the first item at the start. */
    fun movePrevious(): MissingPhotoGroup = withIndex(maxOf(currentIndex - 1, 0))

    /** Selects an item of this group. A key outside the group leaves the selection unchanged. */
    fun select(key: String): MissingPhotoGroup =
        if (items.any { it.key == key }) MissingPhotoGroup(kind, items, key) else this

    /**
     * Removes only the items whose keys are explicitly confirmed as resolved. Keys outside the group are ignored, so
     * repeated confirmations are idempotent. When the current item is confirmed, the next remaining item in the original
     * order becomes current, or else the previous one. Returns null when no item remains.
     */
    fun confirmResolved(keys: Set<String>): MissingPhotoGroup? {
        val remaining = items.filterNot { it.key in keys }
        if (remaining.isEmpty()) return null
        if (remaining.size == items.size) return this
        if (currentKey !in keys) return MissingPhotoGroup(kind, remaining, currentKey)
        val next = items.drop(currentIndex + 1).firstOrNull { it.key !in keys }
        val newCurrent = next ?: items.take(currentIndex).last { it.key !in keys }
        return MissingPhotoGroup(kind, remaining, newCurrent.key)
    }

    private fun withIndex(index: Int): MissingPhotoGroup =
        if (index == currentIndex) this else MissingPhotoGroup(kind, items, items[index].key)

    companion object {
        /**
         * Snapshot of the [rows] that belong to [kind], in their given order. Returns null when none match. A repeated
         * key keeps its first row.
         */
        fun of(kind: MissingPhotoGroupKind, rows: List<BackupFileEntity>): MissingPhotoGroup? {
            val items = rows.distinctBy { it.key }.filter { it.belongsTo(kind) }
            return items.firstOrNull()?.let { MissingPhotoGroup(kind, items, it.key) }
        }

        private fun BackupFileEntity.belongsTo(kind: MissingPhotoGroupKind): Boolean = when (kind) {
            MissingPhotoGroupKind.PHONE_GONE ->
                status == BackupStatus.PHONE_GONE && source == MediaStoreScanner.SOURCE && remotePath != null
            MissingPhotoGroupKind.NAS_GONE, MissingPhotoGroupKind.EXCLUDED_NAS_GONE -> status == BackupStatus.NAS_GONE
        }
    }
}
