// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The full-screen viewer of the Phone and NAS tabs, so that a recreated screen shows the same item again. Only in memory:
 * the list can hold thousands of items, too many for the saved state of the screen. After process death it is closed.
 */
class OpenViewerViewModel : ViewModel() {
    private val _request = MutableStateFlow<ViewerRequest?>(null)

    /** Starts at the item shown last; null while the viewer is closed. */
    val request: StateFlow<ViewerRequest?> = _request.asStateFlow()

    fun open(request: ViewerRequest) {
        _request.value = request
    }

    /** The viewer shows the item with [id] now. */
    fun shown(id: String) = _request.update { open ->
        val index = open?.items?.indexOfFirst { it.id == id } ?: -1
        if (index >= 0) open?.copy(startIndex = index) else open
    }

    fun close() {
        _request.value = null
    }
}
