// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.delete.ChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.DialogChoice
import io.github.dewitweb.nasbackup.app.gallery.MediaViewer
import io.github.dewitweb.nasbackup.app.gallery.VideoPlayerContent
import io.github.dewitweb.nasbackup.app.gallery.ViewerItem
import io.github.dewitweb.nasbackup.app.gallery.viewerRequest
import java.time.LocalDateTime

/**
 * The surviving copies of one group of the missing-file warning, one at a time. A banner always tells which group this
 * is and leads back to the warning, as Back does. The only actions are the buttons of the shown item.
 */
@Composable
fun MissingGroupViewer(
    state: MissingGroupState,
    onSelect: (String) -> Unit,
    onAct: (String, MissingAction) -> Unit,
    onConfirmDelete: () -> Unit,
    onDismissConfirm: () -> Unit,
    onClose: () -> Unit,
    /** The user saw these items of a group that only informs. */
    onAcknowledge: (Set<String>) -> Unit = {},
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
    lookupTakenAt: suspend (ViewerItem) -> LocalDateTime? = { null },
    videoPlayer: VideoPlayerContent = { _, _ -> },
) {
    val group = state.group
    val keys = group.items.map { it.key }
    // A new set of items restarts the pages at the current item; paging itself only moves the selection.
    key(keys) {
        val pins = keys.mapNotNull { k -> state.previews[k]?.pin?.let { k to it } }.toMap()
        // A new pin only changes that item's picture; the pager stays on the shown item.
        val request = remember(pins) { group.viewerRequest(pins) }
        MediaViewer(
            request,
            onClose = onClose,
            lookupTakenAt = lookupTakenAt,
            snackbar = snackbar,
            videoPlayer = videoPlayer,
            onShown = { onSelect(it.id) },
            groupBanner = { Banner(state, onClose) },
            groupActions = { item -> Actions(state, item.id, onAct, onAcknowledge, Modifier.align(Alignment.BottomCenter)) },
        )
    }
    state.confirm?.let { (key, plan) ->
        val nas = plan.nasPath != null
        ChoiceDialog(
            title = stringResource(R.string.missing_group_confirm_title),
            message = stringResource(if (nas) R.string.missing_group_confirm_nas else R.string.missing_group_confirm_phone) +
                if (nas) "\n" + stringResource(R.string.nas_original_possible) else "",
            choices = listOf(
                DialogChoice(
                    stringResource(if (nas) R.string.missing_group_delete_nas else R.string.missing_group_delete_phone),
                    "missingGroupConfirmDelete:$key",
                    onClick = onConfirmDelete,
                ),
            ),
            onDismiss = onDismissConfirm,
        )
    }
}

@Composable
private fun Banner(state: MissingGroupState, onClose: () -> Unit) {
    val group = state.group
    val current = group.current
    Column(
        Modifier.fillMaxWidth().background(Color.Black).statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("missingGroupBanner"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(
                    when (group.kind) {
                        MissingPhotoGroupKind.PHONE_GONE -> R.string.missing_group_phone
                        MissingPhotoGroupKind.NAS_GONE -> R.string.missing_group_nas
                        MissingPhotoGroupKind.EXCLUDED_NAS_GONE -> R.string.missing_group_excluded_nas
                    },
                ),
                color = Color.White,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f).testTag("missingGroupLabel"),
            )
            Text(
                stringResource(R.string.missing_group_position, group.position, group.total),
                color = Color.White,
                modifier = Modifier.testTag("missingGroupPosition"),
            )
        }
        statusText(state, current.key)?.let {
            Text(it, color = Color.White, modifier = Modifier.testTag("missingGroupStatus:${current.key}"))
        }
        if (group.kind == MissingPhotoGroupKind.EXCLUDED_NAS_GONE && !state.changed(current.key)) {
            Text(excludedNasExplanation(), color = Color.White, modifier = Modifier.testTag("missingGroupExcluded:${current.key}"))
        }
        val preview = state.previews[current.key]
        if (group.kind == MissingPhotoGroupKind.PHONE_GONE && preview?.pin == null) {
            Text(
                stringResource(preview?.block?.text ?: R.string.missing_group_preview_checking),
                color = Color.White,
                modifier = Modifier.testTag("missingGroupPreview:${current.key}"),
            )
        }
        state.block?.takeIf { it.first == current.key }?.let { (key, block) ->
            Text(stringResource(block.text), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("missingGroupBlock:$key"))
        }
        TextButton(onClick = onClose, modifier = Modifier.testTag("missingGroupBack")) {
            Text(stringResource(R.string.missing_group_back))
        }
    }
}

@Composable
private fun statusText(state: MissingGroupState, key: String): String? {
    val mark = state.marks[key]
    return when {
        mark?.action == MissingAction.BACK_UP && mark.failed ->
            stringResource(R.string.missing_mark_back_up_failed, stringResource(R.string.tab_status), stringResource(R.string.status_retry_failed))
        mark != null -> stringResource(
            when (mark.action) {
                MissingAction.RESTORE -> if (mark.failed) R.string.missing_mark_restore_failed else R.string.missing_mark_restore
                MissingAction.BACK_UP -> R.string.missing_mark_back_up
                MissingAction.DELETE -> when {
                    mark.unrecorded -> if (state.group.kind == MissingPhotoGroupKind.NAS_GONE) {
                        R.string.missing_mark_trash_unrecorded
                    } else {
                        R.string.missing_mark_delete_unrecorded
                    }
                    mark.failed -> R.string.missing_mark_delete_failed
                    else -> R.string.missing_mark_delete
                }
            },
        )
        state.changed(key) -> stringResource(R.string.missing_mark_changed)
        else -> null
    }
}

@Composable
private fun Actions(
    state: MissingGroupState, key: String, onAct: (String, MissingAction) -> Unit, onAcknowledge: (Set<String>) -> Unit, modifier: Modifier,
) {
    val mark = state.marks[key]
    val enabled = state.working == null && state.confirm == null && (mark == null || mark.failed) && !state.changed(key)
    val phoneGone = state.group.kind == MissingPhotoGroupKind.PHONE_GONE
    Row(
        modifier.navigationBarsPadding().padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.group.kind == MissingPhotoGroupKind.EXCLUDED_NAS_GONE) {
            Button(
                onClick = { onAcknowledge(setOf(key)) }, enabled = state.working == null, modifier = Modifier.testTag("missingGroupAcknowledge:$key"),
            ) {
                Text(stringResource(R.string.missing_acknowledge))
            }
            if (state.group.total > 1) {
                OutlinedButton(
                    onClick = { onAcknowledge(state.group.items.mapTo(HashSet()) { it.key }) },
                    enabled = state.working == null,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.5f)).testTag("missingGroupAcknowledgeAll"),
                ) {
                    Text(stringResource(R.string.missing_acknowledge_all), color = Color.White)
                }
            }
            return@Row
        }
        if (phoneGone) {
            Button(onClick = { onAct(key, MissingAction.RESTORE) }, enabled = enabled, modifier = Modifier.testTag("missingGroupRestore:$key")) {
                Text(stringResource(R.string.missing_restore))
            }
        } else {
            Button(onClick = { onAct(key, MissingAction.BACK_UP) }, enabled = enabled, modifier = Modifier.testTag("missingGroupBackUp:$key")) {
                Text(stringResource(R.string.missing_back_up_again))
            }
        }
        OutlinedButton(
            onClick = { onAct(key, MissingAction.DELETE) },
            enabled = enabled,
            modifier = Modifier.background(Color.Black.copy(alpha = 0.5f)).testTag("missingGroupDelete:$key"),
        ) {
            Text(stringResource(if (phoneGone) R.string.missing_group_delete_nas else R.string.missing_group_delete_phone), color = Color.White)
        }
    }
}

internal val MissingBlock.text: Int
    get() = when (this) {
        MissingBlock.BUSY -> R.string.missing_block_busy
        MissingBlock.CHANGED -> R.string.missing_block_changed
        MissingBlock.REAPPEARED -> R.string.missing_block_reappeared
        MissingBlock.SURVIVOR_GONE -> R.string.missing_block_survivor_gone
        MissingBlock.UNKNOWN -> R.string.missing_block_unknown
        MissingBlock.LOCKED -> R.string.missing_block_locked
        MissingBlock.SHARED -> R.string.missing_block_shared
        MissingBlock.NOT_ON_NAS -> R.string.missing_block_not_on_nas
        MissingBlock.UNSUPPORTED -> R.string.missing_block_unsupported
        MissingBlock.FAILED -> R.string.missing_block_failed
        MissingBlock.EXCLUDED -> R.string.missing_block_excluded
        MissingBlock.FOLDER_REMOVED -> R.string.missing_block_folder_removed
        MissingBlock.VIDEOS_OFF -> R.string.missing_block_videos_off
        MissingBlock.NO_ACCESS -> R.string.missing_block_no_access
    }
