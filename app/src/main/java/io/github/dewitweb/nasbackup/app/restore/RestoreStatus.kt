// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R

/** Progress of the running restore, or the result of the last one until it is dismissed. Shown in the NAS tab. */
@Composable
internal fun RestoreStatus(state: RestoreState, onDismissFinished: () -> Unit) {
    Column {
        state.running?.let { p ->
            Text(stringResource(R.string.restore_progress, p.done, p.total), Modifier.padding(horizontal = 16.dp).testTag("restoreProgress"))
            LinearProgressIndicator(
                progress = { if (p.total == 0) 0f else p.done.toFloat() / p.total },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (state.running == null) {
            state.finished?.let { summary ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp).testTag("restoreFinished"), verticalAlignment = Alignment.CenterVertically) {
                    Text(summary.text, Modifier.weight(1f))
                    TextButton(onClick = onDismissFinished) { Text(stringResource(R.string.restore_finished_dismiss)) }
                }
            }
        }
    }
}
