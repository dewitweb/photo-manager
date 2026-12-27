// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

/**
 * Order of folder names as `0-9, a-z`: digits before letters, letters case-insensitive, and numbers compared by
 * value (`9` before `2024`). [comparator] with `descending` is the exact reverse.
 */
object FolderOrder {
    private val CHUNK = Regex("[0-9]+|[^0-9]+")

    val ASCENDING: Comparator<String> = Comparator(::compareNatural)

    fun comparator(descending: Boolean): Comparator<String> = if (descending) ASCENDING.reversed() else ASCENDING

    private fun compareNatural(a: String, b: String): Int {
        val x = CHUNK.findAll(a).map { it.value }.toList()
        val y = CHUNK.findAll(b).map { it.value }.toList()
        for (i in 0 until minOf(x.size, y.size)) {
            val c = compareChunk(x[i], y[i])
            if (c != 0) return c
        }
        return x.size.compareTo(y.size).takeIf { it != 0 } ?: a.compareTo(b)
    }

    private fun compareChunk(a: String, b: String): Int {
        val aNumber = a[0] in '0'..'9'
        val bNumber = b[0] in '0'..'9'
        return when {
            aNumber && bNumber -> {
                val an = a.trimStart('0')
                val bn = b.trimStart('0')
                an.length.compareTo(bn.length).takeIf { it != 0 } ?: an.compareTo(bn)
            }
            aNumber != bNumber -> if (aNumber) -1 else 1
            else -> a.compareTo(b, ignoreCase = true)
        }
    }
}
