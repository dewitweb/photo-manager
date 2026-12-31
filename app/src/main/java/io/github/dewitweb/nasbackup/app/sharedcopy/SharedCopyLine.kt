// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Icon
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
import io.github.dewitweb.nasbackup.app.data.SharedCopyState

/** How copying the shown photo [id] to the shared folder stands, on the dark header of the viewer. */
@Composable
fun SharedCopyLine(id: String, status: ShareStatus, onRetry: () -> Unit) {
    val (icon, text) = when (status.state) {
        SharedCopyState.PENDING -> Icons.Default.Schedule to R.string.shared_copy_photo_waiting
        SharedCopyState.DONE -> Icons.Default.FolderCopy to R.string.shared_copy_photo_copied
        SharedCopyState.FAILED -> Icons.Default.ErrorOutline to R.string.shared_copy_photo_failed
        SharedCopyState.SOURCE_GONE -> Icons.Default.ErrorOutline to R.string.shared_copy_photo_not_copied
    }
    val more = when (status.state) {
        SharedCopyState.PENDING -> null
        SharedCopyState.DONE -> R.string.shared_copy_photo_time.takeIf { status.timeProblem }
        SharedCopyState.FAILED, SharedCopyState.SOURCE_GONE -> status.problem?.text
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(icon, null, Modifier.size(20.dp), tint = Color.White)
            Text(
                listOfNotNull(text, more).map { stringResource(it) }.joinToString(" "),
                color = Color.White,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f, fill = false).testTag("viewerSharedCopy:$id"),
            )
        }
        if (status.state == SharedCopyState.FAILED) {
            TextButton(onClick = onRetry, modifier = Modifier.testTag("viewerSharedCopyRetry:$id")) {
                Text(stringResource(R.string.shared_copy_retry_photo))
            }
        }
    }
}
