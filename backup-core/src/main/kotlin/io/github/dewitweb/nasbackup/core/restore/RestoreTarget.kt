// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.restore

import java.io.InputStream
import java.io.OutputStream

/**
 * Local destination of a restore. Data is written to a temporary/pending location first and only becomes
 * visible after [commit], so an interrupted restore never leaves a half file in the user's gallery.
 */
interface RestoreTarget {
    /** Bytes already written by an earlier, interrupted restore (0 if none). */
    fun partialSize(): Long

    /** Opens the pending data for writing at [offset]; 0 truncates. */
    fun openWrite(offset: Long): OutputStream

    /** Reads the pending data from the start (used to check resume consistency and verify the result). */
    fun openRead(): InputStream

    /** Makes the pending data the final file. */
    fun commit()

    /** Removes the pending data. */
    fun discard()
}
