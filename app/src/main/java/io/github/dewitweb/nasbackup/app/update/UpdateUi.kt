// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R

private const val HOW_TO_URL = "https://github.com/${UpdateSource.OWNER}/${UpdateSource.REPO}/blob/main/docs/how-to.md"
private const val FEATURES_URL = "https://github.com/${UpdateSource.OWNER}/${UpdateSource.REPO}/blob/main/docs/features.md"

/** Whether the popup offers [stored]'s release: newer than installed, not dismissed, and no update step is shown. */
fun shouldOffer(stored: StoredUpdate, installedCode: Long, phase: UpdatePhase): Boolean {
    val latest = stored.latest ?: return false
    return phase == UpdatePhase.Idle && latest.versionCode > installedCode && latest.versionCode != stored.dismissedCode
}

/** Newer release from the last check, or null. */
fun StoredUpdate.newer(installedCode: Long): ReleaseInfo? = latest?.takeIf { it.versionCode > installedCode }

/**
 * The update popup: the offer (download and install only with "Install"), the steps after agreeing, and problems.
 * Shows nothing when there is nothing to tell.
 */
@Composable
fun UpdateDialog(
    stored: StoredUpdate,
    installedCode: Long,
    phase: UpdatePhase,
    debugBuild: Boolean,
    onInstall: () -> Unit,
    onLater: (Long) -> Unit,
    onOpenPermission: () -> Unit,
    onCancel: () -> Unit,
    onAcknowledge: () -> Unit,
) {
    val release = stored.newer(installedCode)
    when {
        shouldOffer(stored, installedCode, phase) && release != null && !debugBuild -> AlertDialog(
            onDismissRequest = { onLater(release.versionCode) },
            title = { Text(stringResource(R.string.update_available_title)) },
            text = { Text(stringResource(R.string.update_available_text, release.versionName)) },
            confirmButton = {
                TextButton(onClick = onInstall, modifier = Modifier.testTag("updateInstall")) { Text(stringResource(R.string.update_install)) }
            },
            dismissButton = {
                TextButton(onClick = { onLater(release.versionCode) }, modifier = Modifier.testTag("updateLater")) { Text(stringResource(R.string.update_later)) }
            },
            modifier = Modifier.testTag("updateDialog"),
        )
        phase == UpdatePhase.Idle || phase == UpdatePhase.Checking -> Unit
        else -> AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.update_title)) },
            text = { PhaseView(phase) },
            confirmButton = {
                when (phase) {
                    UpdatePhase.NeedsPermission -> TextButton(onClick = onOpenPermission, modifier = Modifier.testTag("updateOpenPermission")) {
                        Text(stringResource(R.string.update_open_permission))
                    }
                    UpdatePhase.Busy -> TextButton(onClick = onInstall, modifier = Modifier.testTag("updateRetry")) { Text(stringResource(R.string.update_retry)) }
                    is UpdatePhase.Failed -> TextButton(onClick = onAcknowledge, modifier = Modifier.testTag("updateOk")) { Text(stringResource(R.string.update_ok)) }
                    else -> Unit
                }
            },
            dismissButton = {
                if (phase !is UpdatePhase.Failed || phase.problem == UpdateProblem.INSTALL_PENDING) {
                    TextButton(onClick = onCancel, modifier = Modifier.testTag("updateCancel")) { Text(stringResource(R.string.update_cancel)) }
                }
            },
            modifier = Modifier.testTag("updateDialog"),
        )
    }
}

@Composable
private fun PhaseView(phase: UpdatePhase) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(phaseText(phase), modifier = Modifier.testTag("updatePhase"))
        if (phase is UpdatePhase.Downloading && phase.total > 0) {
            LinearProgressIndicator(progress = { (phase.done.toFloat() / phase.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
fun phaseText(phase: UpdatePhase): String = when (phase) {
    UpdatePhase.Idle -> ""
    UpdatePhase.Checking -> stringResource(R.string.update_checking)
    UpdatePhase.NeedsPermission -> stringResource(R.string.update_needs_permission)
    is UpdatePhase.Downloading -> stringResource(R.string.update_downloading)
    UpdatePhase.Verifying -> stringResource(R.string.update_verifying)
    UpdatePhase.Busy -> stringResource(R.string.update_pending_blocked_install)
    UpdatePhase.Installing -> stringResource(R.string.update_installing)
    is UpdatePhase.Failed -> problemText(phase.problem)
}

@Composable
fun problemText(problem: UpdateProblem): String = stringResource(
    when (problem) {
        UpdateProblem.OFFLINE -> R.string.update_problem_offline
        UpdateProblem.TIMEOUT -> R.string.update_problem_timeout
        UpdateProblem.RATE_LIMITED -> R.string.update_problem_rate_limited
        UpdateProblem.UNAVAILABLE -> R.string.update_problem_unavailable
        UpdateProblem.NO_RELEASE -> R.string.update_problem_no_release
        UpdateProblem.MALFORMED, UpdateProblem.NO_APK, UpdateProblem.AMBIGUOUS_APK -> R.string.update_problem_bad_release
        UpdateProblem.UNTRUSTED_REDIRECT -> R.string.update_problem_untrusted
        UpdateProblem.TOO_LARGE, UpdateProblem.SIZE_MISMATCH, UpdateProblem.HASH_MISMATCH -> R.string.update_problem_download_damaged
        UpdateProblem.STORAGE, UpdateProblem.INSTALL_STORAGE -> R.string.update_problem_storage
        UpdateProblem.UNREADABLE_APK, UpdateProblem.WRONG_PACKAGE, UpdateProblem.VERSION_MISMATCH -> R.string.update_problem_bad_apk
        UpdateProblem.NOT_NEWER -> R.string.update_problem_not_newer
        UpdateProblem.INCOMPATIBLE -> R.string.update_problem_incompatible
        UpdateProblem.SIGNER_MISMATCH -> R.string.update_problem_signer
        UpdateProblem.DEBUG_BUILD -> R.string.update_problem_debug_build
        UpdateProblem.INSTALL_ABORTED -> R.string.update_problem_install_aborted
        UpdateProblem.INSTALL_BLOCKED -> R.string.update_problem_install_blocked
        UpdateProblem.INSTALL_FAILED -> R.string.update_problem_install_failed
        UpdateProblem.INSTALL_PENDING -> R.string.update_problem_install_pending
    },
)

/** The updates page in the settings: daily check switch with its privacy note, manual check and install. */
@Composable
fun UpdateSettings(
    stored: StoredUpdate,
    installedName: String,
    installedCode: Long,
    phase: UpdatePhase,
    debugBuild: Boolean,
    onAutoCheck: (Boolean) -> Unit,
    onCheckNow: () -> Unit,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
) {
    if (!debugBuild) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.update_auto_check), modifier = Modifier.weight(1f))
        Switch(checked = stored.autoCheck, onCheckedChange = onAutoCheck, modifier = Modifier.testTag("updateAutoCheck"))
    }
    if (!debugBuild) Text(stringResource(R.string.update_privacy), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.update_installed_version, installedName))
    val last = stored.lastCheckAt
    Text(
        if (last == null) stringResource(R.string.update_never_checked)
        else stringResource(R.string.update_last_checked, DateUtils.getRelativeTimeSpanString(last).toString()),
        style = MaterialTheme.typography.bodySmall,
    )
    val release = stored.newer(installedCode)
    val status = when {
        debugBuild -> problemText(UpdateProblem.DEBUG_BUILD)
        phase != UpdatePhase.Idle -> phaseText(phase)
        stored.lastProblem != null -> problemText(stored.lastProblem)
        release != null -> stringResource(R.string.update_available_text_short, release.versionName)
        last != null -> stringResource(R.string.update_up_to_date)
        else -> ""
    }
    if (status.isNotEmpty()) Text(status, modifier = Modifier.testTag("updateStatus"))
    if (phase is UpdatePhase.Downloading && phase.total > 0) {
        LinearProgressIndicator(progress = { (phase.done.toFloat() / phase.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
    }
    val running = phase == UpdatePhase.Checking || phase is UpdatePhase.Downloading || phase == UpdatePhase.Verifying || phase == UpdatePhase.Installing
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
        OutlinedButton(onClick = onCheckNow, enabled = !running, modifier = Modifier.testTag("updateCheckNow")) {
            Text(stringResource(R.string.update_check_now))
        }
        if (release != null && !running && !debugBuild) {
            Button(onClick = onInstall, modifier = Modifier.testTag("updateInstallSettings")) { Text(stringResource(R.string.update_install)) }
        }
        if (phase is UpdatePhase.Downloading || phase == UpdatePhase.Installing || phase == UpdatePhase.Failed(UpdateProblem.INSTALL_PENDING)) {
            OutlinedButton(onClick = onCancel, modifier = Modifier.testTag("updateCancelSettings")) { Text(stringResource(R.string.update_cancel)) }
        }
    }
    UpdateHelpLinks()
}

@Composable
private fun UpdateHelpLinks() {
    val uriHandler = LocalUriHandler.current
    var linkFailed by rememberSaveable { mutableStateOf(false) }
    val open = { url: String ->
        linkFailed = try {
            uriHandler.openUri(url)
            false
        } catch (e: IllegalArgumentException) {
            true
        } catch (e: SecurityException) {
            true
        }
    }
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(stringResource(R.string.update_links_title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.update_links_note), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { open(HOW_TO_URL) }, modifier = Modifier.testTag("updateLinkHowTo")) {
            Text(stringResource(R.string.update_link_how_to))
        }
        TextButton(onClick = { open(FEATURES_URL) }, modifier = Modifier.testTag("updateLinkFeatures")) {
            Text(stringResource(R.string.update_link_features))
        }
        TextButton(onClick = { open(UpdateSource.RELEASES_PAGE) }, modifier = Modifier.testTag("updateLinkReleases")) {
            Text(stringResource(R.string.update_link_releases))
        }
        if (linkFailed) {
            Text(
                stringResource(R.string.update_link_failed),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("updateLinkError").semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}
