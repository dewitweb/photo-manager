// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R

/**
 * Top bar of a gallery tab in select mode: the count, "Annuleren", "Terugzetten" when [onRestore] is set, a trash can when
 * [onDelete] is set, "Uitsluiten van de app" when [onExclude] is set, and "Delen".
 */
@Composable
fun SelectionBar(
    count: Int,
    onShare: () -> Unit,
    onCancel: () -> Unit,
    onRestore: (() -> Unit)? = null,
    restoreEnabled: Boolean = true,
    onDelete: (() -> Unit)? = null,
    onExclude: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).testTag("selectionBar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.gallery_selected_count, count), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        TextButton(onClick = onCancel, modifier = Modifier.testTag("selectionCancel")) { Text(stringResource(R.string.cancel)) }
        if (onRestore != null) {
            IconButton(onClick = onRestore, enabled = count > 0 && restoreEnabled, modifier = Modifier.testTag("selectionRestore")) {
                Icon(Icons.Default.InstallMobile, stringResource(R.string.gallery_restore))
            }
        }
        if (onDelete != null) {
            IconButton(onClick = onDelete, enabled = count > 0, modifier = Modifier.testTag("selectionDelete")) {
                Icon(Icons.Default.Delete, stringResource(R.string.gallery_delete))
            }
        }
        if (onExclude != null) {
            IconButton(onClick = onExclude, enabled = count > 0, modifier = Modifier.testTag("selectionExclude")) {
                Icon(Icons.Default.VisibilityOff, stringResource(R.string.gallery_exclude))
            }
        }
        Button(onClick = onShare, enabled = count > 0, modifier = Modifier.testTag("selectionShare")) {
            Icon(Icons.Default.Share, null, Modifier.padding(end = 6.dp).size(18.dp))
            Text(stringResource(R.string.gallery_share))
        }
    }
}

/** Check mark on a tile in select mode. */
@Composable
fun BoxScope.SelectionMark(selected: Boolean) {
    Icon(
        if (selected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
        contentDescription = if (selected) stringResource(R.string.gallery_selected) else null,
        tint = if (selected) MaterialTheme.colorScheme.primary else Color.White,
        modifier = Modifier.align(Alignment.TopStart).padding(4.dp).size(24.dp)
            .background(if (selected) Color.White else Color.Black.copy(alpha = 0.3f), CircleShape),
    )
}
