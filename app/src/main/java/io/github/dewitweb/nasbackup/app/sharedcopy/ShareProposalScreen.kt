// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.gallery.LocalThumbnail
import io.github.dewitweb.nasbackup.app.gallery.NasThumbnail
import io.github.dewitweb.nasbackup.app.gallery.monthTitle
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import java.time.LocalDate

/** Thumbnails and names shown of a group; the rest is only counted. */
private const val MAX_THUMBNAILS = 4
private const val MAX_NAMES = 5

/**
 * The proposal for copies to the shared folder, over the whole screen: which folders they go to, what the user must still
 * decide, and the result of the approval. Nothing is copied before [onConfirm].
 */
@Composable
fun ShareProposalScreen(
    state: ShareScreenState,
    onEdit: ((ShareProposal) -> ShareProposal) -> Unit,
    onDialog: (ShareDialog?) -> Unit,
    onConfirm: () -> Unit,
    onRetry: () -> Unit,
    onRestart: () -> Unit,
    onBackup: () -> Unit,
    onClose: () -> Unit,
    onAcknowledge: () -> Unit,
    modifier: Modifier = Modifier,
    /** Opens the settings and keeps the proposal; offered when the app cannot log in. */
    onOpenSettings: (() -> Unit)? = null,
) {
    val editing = state as? ShareScreenState.Editing
    val dialog = editing?.dialog
    BackHandler { if (dialog != null) onDialog(null) else onClose() }
    // What a screen of a process that died remembered is of another id, so it never opens in a new proposal.
    key(state.id) {
        Surface(modifier.fillMaxSize().testTag("shareProposal"), color = MaterialTheme.colorScheme.background) {
            val page = dialog as? ShareDialog.Photos ?: (dialog as? ShareDialog.Day)?.from as? ShareDialog.Photos
            val group = page?.let { editing?.proposal?.group(it.date) }
            if (editing != null && page != null && group != null) {
                SharePhotosPage(editing.proposal, group, page, onEdit, onDialog)
            } else {
                Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.shared_copy_title), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = onClose, enabled = editing?.storing != true, modifier = Modifier.testTag("shareClose")) {
                            Text(stringResource(if (state is ShareScreenState.Done) R.string.shared_copy_close else R.string.cancel))
                        }
                    }
                    when (state) {
                        is ShareScreenState.Loading -> Loading(state)
                        is ShareScreenState.Stopped -> Stopped(state, onRestart)
                        is ShareScreenState.Editing -> Editing(state, onEdit, onDialog, onConfirm, onRetry, onRestart, onBackup, onAcknowledge, onOpenSettings)
                        is ShareScreenState.Done -> Done(state.result, onClose)
                    }
                }
            }
        }
        if (editing != null) when (dialog) {
            is ShareDialog.Folder -> editing.proposal.group(dialog.date)?.let { ShareFolderDialog(editing.proposal, it, onEdit, onDismiss = { onDialog(null) }) }
            is ShareDialog.Day -> ShareDayDialog(
                dialog.initial, dialog.month, editing.proposal.zone,
                onPick = { day -> onEdit { it.withDay(dialog.keys, day) } },
                onDismiss = { onDialog(dialog.from) },
            )
            is ShareDialog.Photos, null -> {}
        }
    }
}

private fun ShareProposal.group(date: LocalDate) = groups.firstOrNull { it.date == date }

@Composable
private fun Loading(state: ShareScreenState.Loading) {
    val reading = state.done < state.total
    Text(
        if (reading) stringResource(R.string.shared_copy_loading_photos, state.done + 1, state.total) else stringResource(R.string.shared_copy_listing),
        Modifier.testTag("shareLoading"),
    )
    if (reading) {
        LinearProgressIndicator(progress = { state.done.toFloat() / state.total }, modifier = Modifier.fillMaxWidth())
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun Stopped(state: ShareScreenState.Stopped, onRestart: () -> Unit) {
    Text(
        stringResource(if (state.notSetUp) R.string.shared_copy_stopped_not_set_up else R.string.shared_copy_stopped_failed),
        Modifier.testTag("shareStopped"),
    )
    Button(onClick = onRestart, modifier = Modifier.testTag("shareRestart")) { Text(stringResource(R.string.shared_copy_retry)) }
}

@Composable
private fun ColumnScope.Editing(
    state: ShareScreenState.Editing,
    onEdit: ((ShareProposal) -> ShareProposal) -> Unit,
    onDialog: (ShareDialog?) -> Unit,
    onConfirm: () -> Unit,
    onRetry: () -> Unit,
    onRestart: () -> Unit,
    onBackup: () -> Unit,
    onAcknowledge: () -> Unit,
    onOpenSettings: (() -> Unit)?,
) {
    val proposal = state.proposal
    val enabled = !state.submitting
    val list = rememberLazyListState()
    val notice = noticeText(state)
    // The answer to a tap on the button below is brought into view.
    LaunchedEffect(notice, state.changed) { if (notice != null || state.changed != null) list.animateScrollToItem(0) }
    LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("shareList"), state = list, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        state.changed?.let { changed -> item(key = "changed") { ChangedFolders(proposal, changed, enabled, onAcknowledge) } }
        if (notice != null) item(key = "notice") { Notice(state, notice, onRetry, onRestart, onOpenSettings) }
        item(key = "intro") { Text(stringResource(R.string.shared_copy_intro, proposal.target.sharedDir)) }
        if (state.offersOneFolder) {
            item(key = "oneFolder") { OneFolder(proposal.oneFolder, enabled) { on -> onEdit { it.inOneFolder(on) } } }
        }
        undated(proposal, enabled, onEdit, onDialog)
        items(proposal.groups, key = { "group:${it.date}" }) { group -> GroupCard(proposal, group, group.date in state.changed.orEmpty(), enabled, onDialog) }
        notShareable(proposal.notShareable, state.backupStarted, enabled, onBackup)
        if (proposal.alreadyWaiting.isNotEmpty()) {
            item(key = "waiting") {
                Section(R.string.shared_copy_already_waiting, R.string.shared_copy_already_waiting_help, Modifier.testTag("shareAlreadyWaiting")) {
                    Thumbnails(proposal.alreadyWaiting)
                    Text(names(proposal.alreadyWaiting.map { it.name }), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        alreadyCopied(proposal.alreadyShared, enabled, onEdit)
    }
    val blocker = state.blocker
    val reason = if (state.submitting) stringResource(R.string.shared_copy_submitting) else blocker?.let { blockerText(it, proposal) }
    reason?.let { Text(it, Modifier.testTag("shareReason").semantics { liveRegion = LiveRegionMode.Polite }) }
    Button(onClick = onConfirm, enabled = state.canConfirm, modifier = Modifier.fillMaxWidth().testTag("shareConfirm")) {
        Text(pluralStringResource(R.plurals.shared_copy_confirm, proposal.photos.size, proposal.photos.size))
    }
}

/** What the NAS or the last approval said; null when there is nothing to tell. */
private fun noticeText(state: ShareScreenState.Editing): Int? = state.listProblem?.text ?: when (state.notice) {
    ShareNotice.Incomplete -> R.string.shared_copy_notice_incomplete
    ShareNotice.Failed -> R.string.shared_copy_notice_failed
    ShareNotice.Cancelled -> R.string.shared_copy_notice_cancelled
    is ShareNotice.NotListed, null -> null
}

/** Names the folders that are not those of the last approval; its button is another one than that of the approval. */
@Composable
private fun ChangedFolders(proposal: ShareProposal, changed: Set<LocalDate>, enabled: Boolean, onAcknowledge: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("shareChanged")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.shared_copy_notice_changed), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            proposal.groups.filter { it.date in changed }.forEach { group ->
                val folder = group.folder.name?.let { "${group.yearFolder}/$it" } ?: stringResource(R.string.shared_copy_choose_folder)
                Text("${proposal.dateTitle(group.date)}: $folder", Modifier.testTag("shareChanged:${group.date}"), style = MaterialTheme.typography.titleSmall)
            }
            OutlinedButton(onClick = onAcknowledge, enabled = enabled, modifier = Modifier.testTag("shareAcknowledge")) {
                Text(stringResource(R.string.shared_copy_changed_seen))
            }
        }
    }
}

/** The notice with what the user can do about it. */
@Composable
private fun Notice(state: ShareScreenState.Editing, text: Int, onRetry: () -> Unit, onRestart: () -> Unit, onOpenSettings: (() -> Unit)?) {
    val problem = state.listProblem
    Card(Modifier.fillMaxWidth().testTag("shareNotice")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(text), Modifier.testTag("shareNoticeText").semantics { liveRegion = LiveRegionMode.Polite })
            if (problem == ShareListProblem.NEEDS_USER && onOpenSettings != null) Action(R.string.status_go_to_settings, "shareOpenSettings", onClick = onOpenSettings)
            if (problem == ShareListProblem.TARGET_CHANGED) {
                TextButton(onClick = onRestart, modifier = Modifier.testTag("shareRestart")) { Text(stringResource(R.string.shared_copy_restart)) }
            } else if (problem != null && (state.canConfirm || state.proposal.yearsToList.isNotEmpty())) {
                TextButton(onClick = onRetry, modifier = Modifier.testTag("shareRetry")) { Text(stringResource(R.string.shared_copy_retry)) }
            }
        }
    }
}

@Composable
private fun OneFolder(on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = on, enabled = enabled, role = Role.Switch, onValueChange = onChange).testTag("shareOneFolder"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.shared_copy_one_folder))
            Text(stringResource(R.string.shared_copy_one_folder_help), style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
}

private fun LazyListScope.undated(
    proposal: ShareProposal,
    enabled: Boolean,
    onEdit: ((ShareProposal) -> ShareProposal) -> Unit,
    onDialog: (ShareDialog?) -> Unit,
) {
    val photos = proposal.undated
    if (photos.isEmpty()) return
    fun suggested(photo: SharePhoto) = photo.suggestion?.atZone(proposal.zone)?.toLocalDate()
    item(key = "undated") {
        Section(R.string.shared_copy_undated, R.string.shared_copy_undated_help, Modifier.testTag("shareUndated")) {
            if (photos.size > 1) {
                val all = photos.mapTo(LinkedHashSet()) { it.key }
                FlowRow {
                    if (photos.any { it.suggestion != null }) {
                        Action(R.string.shared_copy_suggestion_ok_all, "shareSuggestionAll", enabled) { onEdit { it.withSuggestion(all) } }
                    }
                    Action(R.string.shared_copy_pick_day_all, "shareDayAll", enabled) { onDialog(ShareDialog.Day(all, photos.firstNotNullOfOrNull(::suggested), month = photos.firstNotNullOfOrNull { it.month })) }
                    Action(R.string.shared_copy_leave_out_all, "shareWithoutAll", enabled) { onEdit { it.without(all) } }
                }
            }
        }
    }
    items(photos, key = { "undated:${it.key}" }) { photo ->
        val day = suggested(photo)
        val about = when {
            day != null -> stringResource(R.string.shared_copy_suggestion, dayTitle(day))
            photo.month != null -> stringResource(R.string.shared_copy_month_hint, monthTitle(photo.month))
            else -> stringResource(R.string.shared_copy_no_suggestion)
        }
        PhotoRow(photo, about) {
            FlowRow {
                if (day != null) Action(R.string.shared_copy_suggestion_ok, "shareSuggestion:${photo.key}", enabled) { onEdit { it.withSuggestion(setOf(photo.key)) } }
                Action(R.string.shared_copy_pick_day, "shareDay:${photo.key}", enabled) { onDialog(ShareDialog.Day(setOf(photo.key), day, month = photo.month)) }
                Action(R.string.shared_copy_leave_out, "shareWithout:${photo.key}", enabled) { onEdit { it.without(setOf(photo.key)) } }
            }
        }
    }
}

@Composable
private fun GroupCard(proposal: ShareProposal, group: ShareGroup, changed: Boolean, enabled: Boolean, onDialog: (ShareDialog?) -> Unit) {
    val folder = group.folder
    Card(Modifier.fillMaxWidth().testTag("shareGroup:${group.date}")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(proposal.dateTitle(group.date), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            if (changed) {
                Text(stringResource(R.string.shared_copy_group_changed), Modifier.testTag("shareGroupChanged:${group.date}"), color = MaterialTheme.colorScheme.error)
            }
            Text(photoCount(group.photos.size), Modifier.testTag("shareGroupCount:${group.date}"))
            Thumbnails(group.photos)
            folder.name?.let { Text("${group.yearFolder}/$it", Modifier.testTag("shareGroupFolder:${group.date}"), style = MaterialTheme.typography.titleSmall) }
            Text(folderText(folder, group.links), Modifier.testTag("shareGroupState:${group.date}"), style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (folder !is ShareFolder.Month && folder !is ShareFolder.Unknown) {
                    OutlinedButton(onClick = { onDialog(ShareDialog.Folder(group.date)) }, enabled = enabled, modifier = Modifier.testTag("shareFolder:${group.date}")) {
                        Text(stringResource(if (folder.name == null) R.string.shared_copy_choose_folder else R.string.shared_copy_change_folder))
                    }
                }
                Action(R.string.shared_copy_change_photos, "sharePhotos:${group.date}", enabled) { onDialog(ShareDialog.Photos(group.date)) }
            }
        }
    }
}

private fun LazyListScope.notShareable(leftOut: List<ShareLeftOut>, backupStarted: Boolean?, enabled: Boolean, onBackup: () -> Unit) {
    if (leftOut.isEmpty()) return
    item(key = "notShareable") { Section(R.string.shared_copy_not_shareable, null, Modifier.testTag("shareNotShareable")) {} }
    items(leftOut.byObstacle(), key = { "obstacle:${it.first.name}" }) { (obstacle, photos) ->
        Card(Modifier.fillMaxWidth().testTag("shareObstacle:${obstacle.name}")) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ObstacleText(obstacle, photos)
                if (obstacle == ShareObstacle.NOT_BACKED_UP) {
                    if (backupStarted != true) Action(R.string.shared_copy_back_up, "shareBackup", enabled, onBackup)
                    if (backupStarted != null) {
                        Text(
                            stringResource(if (backupStarted) R.string.shared_copy_backup_started else R.string.shared_copy_backup_not_started),
                            Modifier.testTag("shareBackupResult").semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
        }
    }
}

private fun List<ShareLeftOut>.byObstacle() = groupBy { it.obstacle }.toList().sortedBy { it.first }

@Composable
private fun ObstacleText(obstacle: ShareObstacle, photos: List<ShareLeftOut>) {
    Text(photoCount(photos.size), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(obstacle.text))
    photos.mapNotNull { it.name }.takeIf { it.isNotEmpty() }?.let { Text(names(it), style = MaterialTheme.typography.bodySmall) }
}

private fun LazyListScope.alreadyCopied(photos: List<SharePhoto>, enabled: Boolean, onEdit: ((ShareProposal) -> ShareProposal) -> Unit) {
    if (photos.isEmpty()) return
    item(key = "copied") {
        Section(R.string.shared_copy_already_copied, R.string.shared_copy_already_copied_help, Modifier.testTag("shareAlreadyCopied")) {
            if (photos.size > 1) {
                Action(R.string.shared_copy_again_all, "shareAgainAll", enabled) { onEdit { p -> p.shareAgain(photos.mapTo(HashSet()) { it.key }) } }
            }
        }
    }
    items(photos, key = { "copied:${it.key}" }) { photo ->
        PhotoRow(photo, null) { Action(R.string.shared_copy_again, "shareAgain:${photo.key}", enabled) { onEdit { it.shareAgain(setOf(photo.key)) } } }
    }
}

@Composable
private fun ColumnScope.Done(result: ShareSubmitResult, onClose: () -> Unit) {
    Column(
        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).testTag("shareDone"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            if (result.queued == 0) {
                stringResource(R.string.shared_copy_done_none)
            } else {
                pluralStringResource(R.plurals.shared_copy_done_queued, result.queued, result.queued)
            },
            Modifier.testTag("shareDoneQueued").semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.titleMedium,
        )
        if (result.queued > 0) Text(stringResource(R.string.shared_copy_done_help))
        if (result.alreadyWaiting > 0) Text(pluralStringResource(R.plurals.shared_copy_done_waiting, result.alreadyWaiting, result.alreadyWaiting))
        if (result.alreadyShared > 0) Text(pluralStringResource(R.plurals.shared_copy_done_copied, result.alreadyShared, result.alreadyShared))
        if (result.refused.isNotEmpty()) {
            Text(stringResource(R.string.shared_copy_done_refused), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            result.refused.byObstacle().forEach { (obstacle, photos) -> Column(Modifier.testTag("shareRefused:${obstacle.name}")) { ObstacleText(obstacle, photos) } }
        }
    }
    Button(onClick = onClose, modifier = Modifier.fillMaxWidth().testTag("shareDoneClose")) { Text(stringResource(R.string.shared_copy_close)) }
}

@Composable
private fun Section(title: Int, help: Int?, modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        help?.let { Text(stringResource(it)) }
        content()
    }
}

@Composable
internal fun Action(text: Int, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.testTag(tag)) { Text(stringResource(text)) }
}

@Composable
private fun PhotoRow(photo: SharePhoto, about: String?, actions: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Thumbnail(photo)
        Column(Modifier.weight(1f)) {
            Text(photo.name)
            about?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            actions()
        }
    }
}

/** The names, or the first ones and how many more there are. */
@Composable
private fun names(all: List<String>): String {
    val shown = all.take(MAX_NAMES).joinToString(", ")
    return if (all.size > MAX_NAMES) stringResource(R.string.shared_copy_names_more, shown, all.size - MAX_NAMES) else shown
}

/** The first photos, only to recognize the group; the number of photos is told in text. */
@Composable
private fun Thumbnails(photos: List<SharePhoto>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        photos.take(MAX_THUMBNAILS).forEach { Thumbnail(it) }
        if (photos.size > MAX_THUMBNAILS) Text(stringResource(R.string.shared_copy_more_photos, photos.size - MAX_THUMBNAILS))
    }
}

/** Without a description: the name or the number of photos is next to it. */
@Composable
internal fun Thumbnail(photo: SharePhoto) {
    AsyncImage(
        model = photo.nasPath?.let { NasThumbnail(it, photo.size, photo.modifiedAt, MediaTypes.kindOf(photo.name) ?: MediaKind.IMAGE) } ?: LocalThumbnail(photo.uri),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.size(48.dp).background(MaterialTheme.colorScheme.surfaceVariant),
    )
}
