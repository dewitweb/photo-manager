// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tells the NAS gallery that a backup changed the photo folder on the NAS. Only in memory: backups run in the process of
 * the app, and a gallery made in a new process reads the NAS anyway.
 */
class NasPhotoChanges {
    private val changed = AtomicBoolean()
    private val _runs = MutableStateFlow(0L)

    /** How many backup runs ended after they put or moved at least one photo or video on the NAS. */
    val runs: StateFlow<Long> = _runs.asStateFlow()

    /** The running backup put or moved a file in the photo folder. */
    fun onFile() = changed.set(true)

    /** A backup run ended, also when it failed or was stopped. */
    fun onRunEnded() {
        if (changed.getAndSet(false)) _runs.update { it + 1 }
    }
}
