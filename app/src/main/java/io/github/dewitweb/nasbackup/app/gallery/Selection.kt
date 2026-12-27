// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

/** Multi-select in a gallery grid: [active] while the user picks items, [keys] the picked ones. */
data class Selection(val active: Boolean = false, val keys: Set<String> = emptySet()) {
    val count: Int get() = keys.size

    /** Starts select mode with [key] picked (or adds it when already selecting). */
    fun start(key: String) = Selection(true, keys + key)

    fun toggle(key: String) = if (!active) this else copy(keys = if (key in keys) keys - key else keys + key)

    /** This selection limited to the items still shown, e.g. after a delete. */
    fun within(shown: Collection<String>): Selection = if (keys.isEmpty()) this else copy(keys = keys.filterTo(HashSet()) { it in shown })
}
