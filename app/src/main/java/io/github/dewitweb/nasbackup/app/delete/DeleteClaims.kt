// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

/**
 * Keeps a phone delete that relies on a NAS copy and a delete of that NAS copy apart, by backup key and by NAS path.
 * Claims of the same side may hold the same ids. A claim never waits: what the other side holds is refused. In memory
 * only: a claim lives as long as the delete that took it.
 */
class DeleteClaims {
    private val open = HashSet<Claim>()

    val isEmpty: Boolean get() = synchronized(open) { open.isEmpty() }

    /** For phone files whose delete needs their NAS copy. */
    fun phone() = Claim(ofNas = false)

    /** For the delete of a NAS file only. */
    fun nas() = Claim(ofNas = true)

    inner class Claim internal constructor(private val ofNas: Boolean) : AutoCloseable {
        private val keys = HashSet<String>()
        private val paths = HashSet<String>()

        /** False, with nothing claimed, when the other side holds [key]. */
        fun key(key: String): Boolean = add(key) { it.keys }

        /** False, with nothing claimed, when the other side holds [path]. */
        fun path(path: String): Boolean = add(path) { it.paths }

        private fun add(id: String, of: (Claim) -> MutableSet<String>): Boolean = synchronized(open) {
            if (open.any { it.ofNas != ofNas && id in of(it) }) return false
            of(this) += id
            open += this
            true
        }

        /** Frees everything it holds; may be called more than once. */
        override fun close() = synchronized(open) {
            open -= this
            keys.clear()
            paths.clear()
        }
    }
}
