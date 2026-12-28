// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException

/** Raise when the warning text changes materially, so every user accepts the new text once. */
const val RISK_CONSENT_VERSION = 1

/** Thrown instead of connecting to the NAS while the risk warning is not accepted. */
class RiskNotAcceptedException : RemoteFsException("The risk warning is not accepted")

/**
 * Shows [content] only after the risk warning was accepted ([accepted] true). While it is loading (null) only a
 * progress indicator is shown, so no screen (and nothing that connects to the NAS) starts before the choice is known.
 */
@Composable
fun RiskConsentGate(accepted: Boolean?, onAccept: () -> Unit, onDecline: () -> Unit, content: @Composable () -> Unit) {
    when (accepted) {
        true -> content()
        false -> RiskConsentScreen(onAccept, onDecline)
        null -> Box(Modifier.fillMaxSize().testTag("riskConsentLoading"), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
    }
}

/** The warning at start. Only the accept button accepts; back declines, like the decline button. */
@Composable
fun RiskConsentScreen(onAccept: () -> Unit, onDecline: () -> Unit) {
    BackHandler(onBack = onDecline)
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp).testTag("riskConsent"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.risk_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.risk_liability), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(R.string.risk_explanation))
            Button(onClick = onAccept, modifier = Modifier.fillMaxWidth().testTag("riskAccept")) {
                Text(stringResource(R.string.risk_accept))
            }
            OutlinedButton(onClick = onDecline, modifier = Modifier.fillMaxWidth().testTag("riskDecline")) {
                Text(stringResource(R.string.risk_decline))
            }
        }
    }
}
