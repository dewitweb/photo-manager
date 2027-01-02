// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.EXCLUDED_GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner

/**
 * Missing files. [excluded]: the keys of those gone from the NAS only that the user excluded; no backup of
 * them follows. [unseen]: the rows to warn about now.
 */
data class GoneFiles(
    val rows: List<BackupFileEntity> = emptyList(),
    val excluded: Set<String> = emptySet(),
    val unseen: List<BackupFileEntity> = emptyList(),
) {
    companion object {
        /**
         * [rules] is null while the exclusions cannot be read: then nothing is told as excluded, and a row seen as excluded
         * ([EXCLUDED_GONE_ACKNOWLEDGED]) is not warned about, as it can still be that.
         */
        fun of(rows: List<BackupFileEntity>, rules: MediaExclusions?): GoneFiles {
            val excluded = rows.filter { it.status == BackupStatus.NAS_GONE && rules?.excludes(it) == true }.mapTo(HashSet()) { it.key }
            return GoneFiles(
                rows, excluded,
                unseen = rows.filter {
                    it.lastError == null || it.lastError == EXCLUDED_GONE_ACKNOWLEDGED && rules != null && it.key !in excluded
                },
            )
        }
    }
}

/** Missing files, grouped by what the user can do about them. */
data class MissingGroups(
    /** Photos/videos gone from the phone with a NAS copy: can be restored. */
    val restorable: List<BackupFileEntity>,
    /** Files from a backed-up folder gone from the phone: their NAS copy is kept, the app does not restore folders. */
    val phoneOnly: List<BackupFileEntity>,
    /** Gone from the phone, copy in an earlier NAS folder: not checked now, so not listed as on the NAS. */
    val phoneOutside: List<BackupFileEntity>,
    /** Gone from the NAS, still on the phone: can be backed up again. */
    val nas: List<BackupFileEntity>,
    /** Gone from both: only to inform. */
    val both: List<BackupFileEntity>,
    /** Gone from the NAS, still on the phone, but excluded by the user: only to inform. */
    val excludedNas: List<BackupFileEntity> = emptyList(),
) {
    val isEmpty: Boolean get() = restorable.isEmpty() && phoneOnly.isEmpty() && phoneOutside.isEmpty() && nas.isEmpty() && both.isEmpty() &&
        excludedNas.isEmpty()

    companion object {
        fun of(rows: List<BackupFileEntity>, settings: NasSettings, excluded: Set<String> = emptySet()): MissingGroups {
            val phone = rows.filter { it.status == BackupStatus.PHONE_GONE }
            val (outside, inRoot) = phone.partition { !it.isInNasRoot(settings) }
            val (excludedNas, nas) = rows.filter { it.status == BackupStatus.NAS_GONE }.partition { it.key in excluded }
            return MissingGroups(
                restorable = inRoot.filter { it.isRestorable() },
                phoneOnly = inRoot.filterNot { it.isRestorable() },
                phoneOutside = outside,
                nas = nas,
                both = rows.filter { it.status == BackupStatus.BOTH_GONE },
                excludedNas = excludedNas,
            )
        }
    }
}

/**
 * One warning for all missing files. OK only confirms that the user saw the files shown: they stay listed in the status
 * screen, except those gone from both, as nothing can be done about them. Restoring or backing up again happens only through the buttons. View opens the copies left of
 * one group ([onView]); that changes nothing and does not confirm the warning. [backUpBlocked]: backing up again was asked but
 * nothing was queued, as the exclusions cannot be read. [backUpSkipped]: why some files were not queued ([backupBlock]).
 */
@Composable
fun MissingFilesDialog(
    groups: MissingGroups,
    onRestore: (List<BackupFileEntity>) -> Unit,
    onBackUpAgain: (List<BackupFileEntity>) -> Unit,
    onView: (MissingPhotoGroupKind) -> Unit,
    onOk: () -> Unit,
    onDismiss: () -> Unit,
    backUpBlocked: Boolean = false,
    backUpSkipped: Set<MissingBlock> = emptySet(),
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.missing_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Group(R.string.missing_phone, groups.restorable, "missingPhone") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onRestore(groups.restorable) }, modifier = Modifier.testTag("missingRestore")) {
                            Text(stringResource(R.string.missing_restore))
                        }
                        OutlinedButton(onClick = { onView(MissingPhotoGroupKind.PHONE_GONE) }, modifier = Modifier.testTag("missingViewNas")) {
                            Text(stringResource(R.string.missing_view_nas))
                        }
                    }
                }
                Group(R.string.missing_phone_folder, groups.phoneOnly, "missingPhoneFolder") {
                    Text(stringResource(R.string.missing_no_preview_folder), modifier = Modifier.testTag("missingNoPreviewFolder"))
                }
                Group(R.string.missing_phone_outside, groups.phoneOutside, "missingPhoneOutside") {
                    val restorable = groups.phoneOutside.filter { it.isRestorable() }
                    if (restorable.isNotEmpty()) {
                        OutlinedButton(onClick = { onRestore(restorable) }, modifier = Modifier.testTag("missingPhoneOutsideRestore")) {
                            Text(stringResource(R.string.missing_restore))
                        }
                    }
                }
                Group(R.string.missing_nas, groups.nas, "missingNas") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onBackUpAgain(groups.nas) }, modifier = Modifier.testTag("missingBackUpAgain")) {
                            Text(stringResource(R.string.missing_back_up_again))
                        }
                        OutlinedButton(onClick = { onView(MissingPhotoGroupKind.NAS_GONE) }, modifier = Modifier.testTag("missingViewPhone")) {
                            Text(stringResource(R.string.missing_view_phone))
                        }
                    }
                    if (backUpBlocked) {
                        Text(
                            stringResource(R.string.missing_exclusions_unreadable), color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("missingBackUpBlocked").semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    backUpSkipped.sorted().mapNotNull { it.skippedText }.forEach {
                        Text(
                            stringResource(it), color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("missingBackUpSkipped").semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
                Group(R.string.missing_excluded_nas, groups.excludedNas, "missingExcludedNas") {
                    Text(excludedNasExplanation())
                    OutlinedButton(
                        onClick = { onView(MissingPhotoGroupKind.EXCLUDED_NAS_GONE) }, modifier = Modifier.testTag("missingViewExcluded"),
                    ) {
                        Text(stringResource(R.string.missing_view_phone))
                    }
                }
                Group(R.string.missing_both, groups.both, "missingBoth") {
                    Text(stringResource(R.string.missing_no_preview_both), modifier = Modifier.testTag("missingNoPreviewBoth"))
                }
            }
        },
        confirmButton = { TextButton(onClick = onOk, modifier = Modifier.testTag("missingOk")) { Text(stringResource(R.string.delete_ok)) } },
    )
}

private val MissingBlock.skippedText: Int?
    get() = when (this) {
        MissingBlock.FOLDER_REMOVED -> R.string.missing_skipped_folder_removed
        MissingBlock.VIDEOS_OFF -> R.string.missing_skipped_videos_off
        MissingBlock.NO_ACCESS -> R.string.missing_skipped_no_access
        else -> null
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

@Composable
internal fun excludedNasExplanation(): String = stringResource(
    R.string.missing_excluded_nas_explanation, stringResource(R.string.tab_settings), stringResource(R.string.settings_exclusions),
)

private const val MAX_NAMES = 3

private fun BackupFileEntity.isRestorable(): Boolean = source == MediaStoreScanner.SOURCE && remotePath != null
