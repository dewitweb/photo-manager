// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R

/**
 * Box that runs [onClick] on tap and offers "Lock"/"Unlock" on long press,
 * plus "Select" when [onSelect] is set and "Restore" when [onRestore] is set. A long press while [allowMenu] is false does nothing.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LockMenuBox(
    locked: Boolean,
    onToggleLock: () -> Unit,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
    onSelect: (() -> Unit)? = null,
    onRestore: (() -> Unit)? = null,
    allowMenu: () -> Boolean = { true },
    content: @Composable BoxScope.() -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Box(modifier.combinedClickable(onClick = onClick, onLongClick = { if (allowMenu()) menu = true })) {
        content()
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(if (locked) R.string.gallery_unlock else R.string.gallery_lock)) },
                leadingIcon = { Icon(if (locked) Icons.Default.LockOpen else Icons.Default.Lock, null) },
                onClick = {
                    menu = false
                    onToggleLock()
                },
                modifier = Modifier.testTag("lockMenuItem"),
            )
            if (onSelect != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.gallery_select)) },
                    leadingIcon = { Icon(Icons.Default.CheckCircle, null) },
                    onClick = {
                        menu = false
                        onSelect()
                    },
                    modifier = Modifier.testTag("selectMenuItem"),
                )
            }
            if (onRestore != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.gallery_restore)) },
                    leadingIcon = { Icon(Icons.Default.CloudDownload, null) },
                    onClick = {
                        menu = false
                        onRestore()
                    },
                    modifier = Modifier.testTag("restoreMenuItem"),
                )
            }
        }
    }
}

/** Small lock shown on locked thumbnails. */
@Composable
fun LockBadge(modifier: Modifier = Modifier) {
    Icon(
        Icons.Default.Lock,
        contentDescription = stringResource(R.string.gallery_locked),
        tint = Color.White,
        modifier = modifier.size(20.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(3.dp),
    )
}
