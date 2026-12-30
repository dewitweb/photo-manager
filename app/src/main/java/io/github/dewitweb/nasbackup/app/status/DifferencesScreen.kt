// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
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
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.delete.ChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.DialogChoice
import io.github.dewitweb.nasbackup.app.delete.PendingNasDelete
import io.github.dewitweb.nasbackup.app.delete.WaitReason
import io.github.dewitweb.nasbackup.app.gallery.MediaViewer
import io.github.dewitweb.nasbackup.app.gallery.VideoPlayerContent
import io.github.dewitweb.nasbackup.app.gallery.ViewerItem
import io.github.dewitweb.nasbackup.app.gallery.viewerRequest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Ended requests shown under "last results", newest first. */
private const val MAX_ENDED = 20

/**
 * The differences between the phone and the NAS: counts per side that also filter the list, a manual refresh with the
 * time of the last check, the open NAS delete requests and their last results. A tap on a listed file opens its side as
 * a fixed group. [snackbar] shows the app's messages, such as the undo of a phone delete, above this screen.
 */
@Composable
fun DifferencesScreen(
    state: DifferencesUiState,
    onFilter: (DiffSide?) -> Unit,
    onRefresh: () -> Unit,
    onOpen: (DiffSide, String) -> Unit,
    onCancel: (String) -> Unit,
    onAcknowledge: (String) -> Unit,
    onCheckArm: (String) -> Unit,
    onDismissNote: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
    onCheckIndexed: (String) -> Unit = {},
    onCancelIndexed: () -> Unit = {},
) {
    BackHandler(onBack = onClose)
    val snapshot = state.snapshot
    val running = state.refresh?.running == true
    val open = state.intents.filterNot { it.state.terminal }
    val ended = state.intents.filter { it.state.terminal }.sortedByDescending { it.updatedAt }.take(MAX_ENDED)
    Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        LazyColumn(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(16.dp).testTag("differences"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.diff_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onClose, modifier = Modifier.testTag("diffClose")) { Text(stringResource(R.string.diff_close)) }
                }
            }
            item {
                Text(
                    stringResource(if (snapshot?.nasInventoryComplete == true) R.string.diff_scope_full else R.string.diff_scope_tracked),
                    Modifier.testTag("diffScope"),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            item {
                Column(Modifier.testTag("diffLastChecked")) {
                    if (snapshot?.cached == true) Text(stringResource(R.string.diff_saved), Modifier.testTag("diffSaved"))
                    Text(snapshot?.checkedAt?.let { stringResource(R.string.diff_last_checked, formatTime(it)) } ?: stringResource(R.string.diff_never_checked))
                    val scannedAt = snapshot?.scannedAt
                    if (scannedAt != null) {
                        Text(stringResource(R.string.diff_last_scanned, formatTime(scannedAt)))
                    } else if (snapshot == null || snapshot.count(DiffSide.NOT_BACKED_UP) == 0) {
                        // Files not backed up are only listed after a phone scan, also without a completed comparison.
                        Text(stringResource(R.string.diff_never_scanned), Modifier.testTag("diffNeverScanned"))
                    }
                }
            }
            snapshot?.cacheProblem?.let { problem ->
                item {
                    Text(
                        stringResource(when (problem) {
                            DiffCacheProblem.READ -> R.string.diff_cache_read_error
                            DiffCacheProblem.WRITE -> R.string.diff_cache_write_error
                            DiffCacheProblem.SCOPE_CHANGED -> R.string.diff_cache_scope_error
                        }),
                        Modifier.testTag("diffCacheError"), color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            item {
                OutlinedButton(onClick = onRefresh, enabled = !running, modifier = Modifier.testTag("diffRefresh")) {
                    Text(stringResource(if (running) R.string.diff_refreshing else R.string.diff_refresh))
                }
            }
            if (running) item { LinearProgressIndicator(Modifier.fillMaxWidth().testTag("diffProgress")) }
            state.refresh?.error?.let { error ->
                item { Text(verifyText(error), Modifier.testTag("diffError"), color = MaterialTheme.colorScheme.error) }
            }
            if (state.refresh?.phoneFailed == true) {
                item { Text(stringResource(R.string.diff_phone_scan_error), Modifier.testTag("diffPhoneError"), color = MaterialTheme.colorScheme.error) }
            }
            state.note?.let { note ->
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(note.text), Modifier.weight(1f).testTag("diffNote"), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = onDismissNote) { Text(stringResource(R.string.delete_ok)) }
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DiffSide.entries.forEach { side ->
                        val selected = state.filter == side
                        val label = "${stringResource(side.label)} (${snapshot?.count(side)?.toString() ?: "?"})"
                        val click = { onFilter(if (selected) null else side) }
                        val tag = Modifier.fillMaxWidth().testTag("diffFilter:$side")
                        if (selected) Button(onClick = click, modifier = tag) { Text(label) } else OutlinedButton(onClick = click, modifier = tag) { Text(label) }
                    }
                    snapshot?.intentionalNasOnly?.takeIf { it > 0 }?.let {
                        Text(stringResource(R.string.diff_intentional, it), Modifier.testTag("diffIntentional"), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            items(snapshot?.filtered(state.filter).orEmpty(), key = { "entry:" + it.id }) { entry ->
                EntryRow(entry, state.intentOf(entry), onOpen, state.checkingIndexed, onCheckIndexed, onCancelIndexed)
            }
            item { Text(stringResource(R.string.diff_queue_title), style = MaterialTheme.typography.titleMedium) }
            if (open.isEmpty()) item { Text(stringResource(R.string.diff_queue_empty), Modifier.testTag("diffQueueEmpty")) }
            items(open, key = { "intent:" + it.id }) { intent -> IntentRow(intent, state.wait, onCancel, onAcknowledge, onCheckArm) }
            if (ended.isNotEmpty()) {
                item { Text(stringResource(R.string.diff_history_title), style = MaterialTheme.typography.titleMedium) }
                items(ended, key = { "ended:" + it.id }) { intent -> IntentRow(intent, null, onCancel, onAcknowledge, onCheckArm) }
            }
            item { Text(stringResource(R.string.diff_queue_help), style = MaterialTheme.typography.bodySmall) }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
    }
}

@Composable
private fun EntryRow(
    entry: DiffEntry, intent: PendingNasDelete?, onOpen: (DiffSide, String) -> Unit, checking: String?,
    onCheckIndexed: (String) -> Unit, onCancelIndexed: () -> Unit,
) {
    val row = entry.row
    val base = Modifier.fillMaxWidth().testTag("diffEntry:${entry.id}")
    Column(if (row != null && !entry.viewOnly) base.clickable { onOpen(entry.side, entry.id) } else base) {
        Text(row?.relativePath ?: entry.nasPath ?: entry.id)
        val reason = entry.shownReason?.let { stringResource(it.text) }
        Text(listOfNotNull(stringResource(entry.side.label), reason).joinToString(": "), style = MaterialTheme.typography.bodySmall)
        if (entry.deletedInApp) Text(stringResource(R.string.diff_deleted_in_app), style = MaterialTheme.typography.bodySmall)
        if (entry.excluded) {
            Text(stringResource(R.string.excluded_from_backup), Modifier.testTag("diffExcluded:${entry.id}"), style = MaterialTheme.typography.bodySmall)
        }
        if (row == null || entry.viewOnly) {
            Text(stringResource(if (entry.viewOnly) R.string.diff_index_match_viewonly else R.string.diff_untracked), style = MaterialTheme.typography.bodySmall)
            if (entry.viewOnly) entry.nasPath?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (row == null) entry.nasPath?.let { path ->
                if (checking == path) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(onClick = onCancelIndexed) { Text(stringResource(R.string.cancel)) }
                } else {
                    TextButton(onClick = { onCheckIndexed(path) }, enabled = checking == null) {
                        Text(stringResource(R.string.diff_check_indexed_phone))
                    }
                }
            }
        }
        intent?.let {
            Text(
                stringResource(it.state.text),
                Modifier.testTag("diffIntent:${entry.id}"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** One request; [wait] is why the queue waits now, shown for a request that waits for the NAS. */
@Composable
private fun IntentRow(
    intent: PendingNasDelete,
    wait: WaitReason?,
    onCancel: (String) -> Unit,
    onAcknowledge: (String) -> Unit,
    onCheckArm: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth().testTag("diffQueue:${intent.id}")) {
        Text(intent.name)
        Text(stringResource(intent.state.text), Modifier.testTag("diffQueueState:${intent.id}"), style = MaterialTheme.typography.bodySmall)
        (intent.wait ?: wait?.takeIf { intent.state == IntentState.WAITING })?.let {
            Text(stringResource(it.text), Modifier.testTag("diffQueueWait:${intent.id}"), style = MaterialTheme.typography.bodySmall)
        }
        intent.note?.let { Text(stringResource(it.text), Modifier.testTag("diffQueueNote:${intent.id}"), style = MaterialTheme.typography.bodySmall) }
        if (intent.acknowledgeable) Text(stringResource(R.string.diff_review_help), style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (intent.staleArm) {
                OutlinedButton(onClick = { onCheckArm(intent.id) }, modifier = Modifier.testTag("diffArmCheck:${intent.id}")) {
                    Text(stringResource(R.string.diff_arm_check))
                }
            }
            if (intent.cancellable) {
                OutlinedButton(onClick = { onCancel(intent.id) }, modifier = Modifier.testTag("diffCancel:${intent.id}")) {
                    Text(stringResource(R.string.diff_queue_cancel))
                }
            }
            if (intent.acknowledgeable) {
                OutlinedButton(onClick = { onAcknowledge(intent.id) }, modifier = Modifier.testTag("diffReviewAck:${intent.id}")) {
                    Text(stringResource(R.string.diff_review_acknowledge))
                }
            }
        }
    }
}

/**
 * One side of the overview, one file at a time. A banner always tells which side this is, the position within it and
 * leads back to the overview, as Back does. The only actions are the buttons of the shown item.
 */
@Composable
fun DifferenceGroupViewer(
    state: DifferenceGroupState,
    intents: List<PendingNasDelete>,
    onSelect: (String) -> Unit,
    onAct: (String, DiffAction) -> Unit,
    onShowSource: (String, ViewSource) -> Unit,
    onConfirmQueue: () -> Unit,
    onDismissConfirm: () -> Unit,
    onClose: () -> Unit,
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
    lookupTakenAt: suspend (ViewerItem) -> LocalDateTime? = { null },
    videoPlayer: VideoPlayerContent = { _, _ -> },
) {
    val group = state.group
    val ids = group.items.map { it.id }
    key(ids) {
        val nas = group.items.filter { state.source(it) == ViewSource.NAS }.map { it.id }.toSet()
        val pins = ids.mapNotNull { id -> state.previews[id]?.pin?.let { id to it } }.toMap()
        val request = remember(nas, pins) { group.viewerRequest(nas, pins) }
        MediaViewer(
            request,
            onClose = onClose,
            lookupTakenAt = lookupTakenAt,
            snackbar = snackbar,
            videoPlayer = videoPlayer,
            onShown = { onSelect(it.id) },
            groupBanner = { Banner(state, intents, onShowSource, onClose) },
            groupActions = { item -> Actions(state, item.id, onAct, Modifier.align(Alignment.BottomCenter)) },
        )
    }
    state.confirm?.let { c ->
        ChoiceDialog(
            title = stringResource(R.string.diff_queue_confirm_title),
            message = stringResource(R.string.diff_queue_confirm) + "\n" + stringResource(R.string.nas_original_possible),
            choices = listOf(DialogChoice(stringResource(R.string.diff_action_queue), "diffConfirmQueue:${c.id}", onClick = onConfirmQueue)),
            onDismiss = onDismissConfirm,
        )
    }
}

@Composable
private fun Banner(state: DifferenceGroupState, intents: List<PendingNasDelete>, onShowSource: (String, ViewSource) -> Unit, onClose: () -> Unit) {
    val group = state.group
    val item = group.current
    val source = state.source(item)
    Column(
        Modifier.fillMaxWidth().background(Color.Black).statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("diffGroupBanner"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.diff_group_label, stringResource(group.side.label)),
                color = Color.White,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f).testTag("diffGroupLabel"),
            )
            Text(
                stringResource(R.string.missing_group_position, group.position, group.total),
                color = Color.White,
                modifier = Modifier.testTag("diffGroupPosition"),
            )
        }
        // Files not backed up are listed live, also next to a saved comparison.
        if (state.cached && group.side != DiffSide.NOT_BACKED_UP) {
            Text(stringResource(R.string.diff_saved_reopen), color = Color.White, modifier = Modifier.testTag("diffGroupSaved"))
            state.checkedAt?.let { Text(stringResource(R.string.diff_last_checked, formatTime(it)), color = Color.White) }
            state.scannedAt?.let { Text(stringResource(R.string.diff_last_scanned, formatTime(it)), color = Color.White) }
        }
        item.entry.shownReason?.let {
            Text(stringResource(it.text), color = Color.White, modifier = Modifier.testTag("diffGroupReason:${item.id}"))
        }
        if (item.entry.deletedInApp) Text(stringResource(R.string.diff_deleted_in_app), color = Color.White)
        if (item.entry.excluded) Text(stringResource(R.string.excluded_from_backup), color = Color.White, modifier = Modifier.testTag("diffGroupExcluded:${item.id}"))
        intents.firstOrNull { !it.state.terminal && it.nasPath == item.row.remotePath }?.let {
            Text(stringResource(it.state.text), color = Color.White, modifier = Modifier.testTag("diffGroupIntent:${item.id}"))
        }
        markText(state.marks[item.id])?.let { Text(it, color = Color.White, modifier = Modifier.testTag("diffGroupMark:${item.id}")) }
        if (state.canSwitch(item)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = { onShowSource(item.id, ViewSource.PHONE) },
                    enabled = source != ViewSource.PHONE,
                    modifier = Modifier.testTag("diffShowPhone:${item.id}"),
                ) { Text(stringResource(R.string.diff_show_phone)) }
                TextButton(
                    onClick = { onShowSource(item.id, ViewSource.NAS) },
                    enabled = source != ViewSource.NAS,
                    modifier = Modifier.testTag("diffShowNas:${item.id}"),
                ) { Text(stringResource(R.string.diff_show_nas)) }
            }
        }
        val preview = state.previews[item.id]
        if (source == ViewSource.NAS && preview?.pin == null) {
            Text(
                stringResource(if (!state.canPreview(item)) MissingBlock.CHANGED.text else preview?.block?.text ?: R.string.missing_group_preview_checking),
                color = Color.White,
                modifier = Modifier.testTag("diffGroupPreview:${item.id}"),
            )
        }
        if (DiffAction.DELETE_PHONE in state.actions(item)) {
            Text(stringResource(R.string.diff_delete_help), color = Color.White, modifier = Modifier.testTag("diffDeleteHelp:${item.id}"))
        }
        state.block?.takeIf { it.first == item.id }?.let { (id, block) ->
            Text(stringResource(block.text), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("diffGroupBlock:$id"))
        }
        TextButton(onClick = onClose, modifier = Modifier.testTag("diffGroupBack")) { Text(stringResource(R.string.diff_group_back)) }
    }
}

@Composable
private fun Actions(state: DifferenceGroupState, id: String, onAct: (String, DiffAction) -> Unit, modifier: Modifier) {
    val item = state.group.items.firstOrNull { it.id == id } ?: return
    Row(modifier.navigationBarsPadding().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        state.actions(item).forEach { action ->
            val tag = Modifier.testTag("diffAct:$action:$id")
            if (action == DiffAction.KEEP) {
                OutlinedButton(onClick = { onAct(id, action) }, enabled = state.enabled(item, action), modifier = tag.background(Color.Black.copy(alpha = 0.5f))) {
                    Text(stringResource(action.label), color = Color.White)
                }
            } else {
                Button(onClick = { onAct(id, action) }, enabled = state.enabled(item, action), modifier = tag) { Text(stringResource(action.label)) }
            }
        }
    }
}

@Composable
private fun markText(mark: DiffMark?): String? {
    val main = when {
        mark == null -> null
        mark.action == DiffAction.KEEP -> R.string.diff_mark_keep
        mark.action == DiffAction.QUEUE_NAS_DELETE -> if (mark.failed) R.string.diff_mark_queue_refused else R.string.diff_mark_queued
        mark.failed -> null
        mark.action == DiffAction.RESTORE -> R.string.diff_mark_restore
        mark.action == DiffAction.BACK_UP -> R.string.diff_mark_back_up
        mark.action == DiffAction.DELETE_PHONE -> R.string.diff_mark_delete_phone
        else -> null
    } ?: return null
    return listOfNotNull(stringResource(main), mark?.note?.let { stringResource(it.text) }).joinToString(" ")
}

private fun formatTime(millis: Long): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

private val DiffSide.label: Int
    get() = when (this) {
        DiffSide.NAS_ONLY -> R.string.diff_side_nas_only
        DiffSide.PHONE_ONLY -> R.string.diff_side_phone_only
        DiffSide.BOTH -> R.string.diff_side_both
        DiffSide.NOT_BACKED_UP -> R.string.diff_side_not_backed_up
        DiffSide.UNKNOWN -> R.string.diff_side_unknown
    }

private val DiffReason.text: Int
    get() = when (this) {
        DiffReason.NOT_BACKED_UP -> R.string.diff_reason_not_backed_up
        DiffReason.BACKUP_FAILED -> R.string.diff_reason_backup_failed
        DiffReason.EXCLUDED -> R.string.diff_reason_excluded
        DiffReason.NOT_VERIFIED -> R.string.diff_reason_not_verified
        DiffReason.PHONE_UNKNOWN -> R.string.diff_reason_phone_unknown
        DiffReason.IMPORT_UNSETTLED -> R.string.diff_reason_import_unsettled
        DiffReason.NO_PHONE_RECORD -> R.string.diff_reason_no_phone_record
        DiffReason.NAS_MISSING -> R.string.diff_reason_nas_missing
        DiffReason.PHONE_MISSING -> R.string.diff_reason_phone_missing
        DiffReason.BOTH_MISSING -> R.string.diff_reason_both_missing
    }

private val IntentState.text: Int
    get() = when (this) {
        IntentState.ARMED -> R.string.diff_intent_armed
        IntentState.WAITING -> R.string.diff_intent_waiting
        IntentState.CLAIMED -> R.string.diff_intent_claimed
        IntentState.SENT -> R.string.diff_intent_sent
        IntentState.BLOCKED -> R.string.diff_intent_blocked
        IntentState.NEEDS_REVIEW -> R.string.diff_intent_review
        IntentState.DONE -> R.string.diff_intent_done
        IntentState.CANCELLED -> R.string.diff_intent_cancelled
        IntentState.KEPT -> R.string.diff_intent_kept
        IntentState.ABSENT_NO_REMOVE -> R.string.diff_intent_absent
        IntentState.CLOSED -> R.string.diff_intent_closed
    }

private val IntentNote.text: Int
    get() = when (this) {
        IntentNote.DECLINED -> R.string.diff_note_declined
        IntentNote.PHONE_NOT_TRASHED -> R.string.diff_note_phone_not_trashed
        IntentNote.PHONE_RESTORED -> R.string.diff_note_phone_restored
        IntentNote.ARM_STALE -> R.string.diff_note_arm_stale
        IntentNote.ABSENT_NO_REMOVE -> R.string.diff_note_absent
        IntentNote.HASH_CHANGED -> R.string.diff_note_hash_changed
        IntentNote.NAS_CHANGED -> R.string.diff_note_nas_changed
        IntentNote.SCOPE_CHANGED -> R.string.diff_note_scope_changed
        IntentNote.REF_CHANGED -> R.string.diff_note_ref_changed
        IntentNote.SHARED -> R.string.diff_note_shared
        IntentNote.LOCKED -> R.string.diff_note_locked
        IntentNote.RESTORE_QUEUED -> R.string.diff_note_restore_queued
        IntentNote.ALREADY_QUEUED -> R.string.diff_note_already_queued
        IntentNote.NOT_CONFIGURED -> R.string.diff_note_not_configured
        IntentNote.NEEDS_USER -> R.string.diff_note_needs_user
        IntentNote.SENT_UNKNOWN -> R.string.diff_note_sent_unknown
        IntentNote.ACK_UNRECORDED -> R.string.diff_note_ack_unrecorded
        IntentNote.USER_CANCELLED -> R.string.diff_note_user_cancelled
        IntentNote.NOT_DURABLE -> R.string.diff_note_not_durable
    }

private val WaitReason.text: Int
    get() = when (this) {
        WaitReason.OFFLINE -> R.string.diff_wait_offline
        WaitReason.NEEDS_WIFI -> R.string.diff_wait_wifi
        WaitReason.BUSY -> R.string.diff_wait_busy
        WaitReason.BACKOFF -> R.string.diff_wait_backoff
        WaitReason.UPDATE_PENDING -> R.string.diff_wait_update
        WaitReason.ARM_PENDING -> R.string.diff_wait_arm
    }

private val DiffAction.label: Int
    get() = when (this) {
        DiffAction.KEEP -> R.string.diff_action_keep
        DiffAction.RESTORE -> R.string.missing_restore
        DiffAction.BACK_UP -> R.string.missing_back_up_again
        DiffAction.QUEUE_NAS_DELETE -> R.string.diff_action_queue
        DiffAction.DELETE_PHONE -> R.string.diff_action_delete
    }

private val QueueNote.text: Int
    get() = when (this) {
        QueueNote.TOO_LATE -> R.string.diff_queue_too_late
        QueueNote.NOT_FOUND -> R.string.diff_queue_not_found
        QueueNote.TOO_EARLY -> R.string.diff_review_too_early
        QueueNote.FAILED -> R.string.diff_queue_failed
    }
