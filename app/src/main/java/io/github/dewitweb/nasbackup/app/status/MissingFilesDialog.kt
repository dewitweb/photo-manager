// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner

/** Files removed by another app, grouped by what the user can do about them. */
data class MissingGroups(
    /** Photos/videos gone from the phone with a NAS copy: can be restored. */
    val restorable: List<BackupFileEntity>,
    /** Files from a backed-up folder gone from the phone: their NAS copy is kept, the app does not restore folders. */
    val phoneOnly: List<BackupFileEntity>,
    /** Gone from the NAS, still on the phone: can be backed up again. */
    val nas: List<BackupFileEntity>,
    /** Gone from both: only to inform. */
    val both: List<BackupFileEntity>,
) {
    val isEmpty: Boolean get() = restorable.isEmpty() && phoneOnly.isEmpty() && nas.isEmpty() && both.isEmpty()

    companion object {
        fun of(rows: List<BackupFileEntity>): MissingGroups {
            val phone = rows.filter { it.status == BackupStatus.PHONE_GONE }
            return MissingGroups(
                restorable = phone.filter { it.source == MediaStoreScanner.SOURCE && it.remotePath != null },
                phoneOnly = phone.filterNot { it.source == MediaStoreScanner.SOURCE && it.remotePath != null },
                nas = rows.filter { it.status == BackupStatus.NAS_GONE },
                both = rows.filter { it.status == BackupStatus.BOTH_GONE },
            )
        }
    }
}

/**
 * One warning for all files removed by another app. OK only confirms that the user saw it: the files stay listed in the
 * status screen. Restoring or backing up again happens only through the buttons.
 */
@Composable
fun MissingFilesDialog(
    groups: MissingGroups,
    onRestore: (List<BackupFileEntity>) -> Unit,
    onBackUpAgain: (List<BackupFileEntity>) -> Unit,
    onOk: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.missing_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Group(R.string.missing_phone, groups.restorable, "missingPhone") {
                    OutlinedButton(onClick = { onRestore(groups.restorable) }, modifier = Modifier.testTag("missingRestore")) {
                        Text(stringResource(R.string.missing_restore))
                    }
                }
                Group(R.string.missing_phone_folder, groups.phoneOnly, "missingPhoneFolder")
                Group(R.string.missing_nas, groups.nas, "missingNas") {
                    OutlinedButton(onClick = { onBackUpAgain(groups.nas) }, modifier = Modifier.testTag("missingBackUpAgain")) {
                        Text(stringResource(R.string.missing_back_up_again))
                    }
                }
                Group(R.string.missing_both, groups.both, "missingBoth")
            }
        },
        confirmButton = { TextButton(onClick = onOk, modifier = Modifier.testTag("missingOk")) { Text(stringResource(R.string.delete_ok)) } },
    )
}

@Composable
private fun Group(title: Int, files: List<BackupFileEntity>, tag: String, action: @Composable () -> Unit = {}) {
    if (files.isEmpty()) return
    Column(Modifier.testTag(tag), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(title))
        files.take(MAX_NAMES).forEach { Text(it.name) }
        if (files.size > MAX_NAMES) Text(pluralStringResource(R.plurals.missing_more, files.size - MAX_NAMES, files.size - MAX_NAMES))
        action()
    }
}

private const val MAX_NAMES = 3
