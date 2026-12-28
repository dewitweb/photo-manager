// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity

/**
 * The explicit actions on one missing or different file, for the missing-file viewer and the differences list. Each one
 * checks the file again first and acts only on that file.
 */
interface MissingGroupActions {
    /** Fresh check of both copies, the operation gate and running work; null when an action may start. */
    suspend fun check(row: BackupFileEntity): MissingBlock?

    /** Queues the restore of the NAS copy alone, as its own restore; a queued NAS delete of it is paused first. */
    suspend fun restore(row: BackupFileEntity): MissingRestore

    /** Queues the phone file for a new backup and starts the backup; null when queued. */
    suspend fun backUpAgain(row: BackupFileEntity): MissingBlock?

    /** A fresh look at the NAS copy, as the user approves a NAS delete of it. */
    suspend fun previewNas(row: BackupFileEntity): NasPreview
}
