// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R

/**
 * On the settings, while the proposal for shared copies waits: its button and Back both return to it. Place it before the
 * settings, also while it does not wait: a Back handler that comes later goes first.
 */
@Composable
fun ProposalWaits(waits: Boolean, onReturn: () -> Unit) {
    BackHandler(enabled = waits, onBack = onReturn)
    if (!waits) return
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("proposalWaits")) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.shared_copy_proposal_waits), Modifier.weight(1f))
            TextButton(onClick = onReturn) { Text(stringResource(R.string.shared_copy_proposal_return)) }
        }
    }
}
