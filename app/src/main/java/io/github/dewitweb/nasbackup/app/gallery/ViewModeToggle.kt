// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R

/** The view switch and, in the per-folder view, the folder order button; at the top of the gallery tabs. [trailing] adds a button at the end. */
@Composable
fun ViewModeBar(
    byFolder: Boolean,
    onChange: (byFolder: Boolean) -> Unit,
    folderSortDescending: Boolean,
    onToggleSort: () -> Unit,
    trailing: @Composable () -> Unit = {},
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        ViewModeToggle(byFolder, onChange, Modifier.weight(1f))
        if (byFolder) FolderSortButton(folderSortDescending, onToggleSort, Modifier.padding(end = 12.dp))
        trailing()
    }
}

/** "Timeline | Per folder" switch at the top of the gallery tabs. */
@Composable
fun ViewModeToggle(byFolder: Boolean, onChange: (byFolder: Boolean) -> Unit, modifier: Modifier = Modifier) {
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        SegmentedButton(
            selected = !byFolder,
            onClick = { onChange(false) },
            shape = SegmentedButtonDefaults.itemShape(0, 2),
            modifier = Modifier.testTag("viewTimeline"),
        ) { Text(stringResource(R.string.gallery_view_timeline)) }
        SegmentedButton(
            selected = byFolder,
            onClick = { onChange(true) },
            shape = SegmentedButtonDefaults.itemShape(1, 2),
            modifier = Modifier.testTag("viewFolders"),
        ) { Text(stringResource(R.string.gallery_view_folders)) }
    }
}

/** Switches the folder order between 0-9, a-z (arrow up) and z-a (arrow down). */
@Composable
fun FolderSortButton(descending: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = onToggle, modifier = modifier.testTag("folderSort")) {
        Icon(
            if (descending) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward,
            stringResource(if (descending) R.string.gallery_sort_descending else R.string.gallery_sort_ascending),
        )
    }
}
