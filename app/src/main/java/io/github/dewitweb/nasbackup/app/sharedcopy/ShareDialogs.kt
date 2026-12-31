// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset

/** Picks one of the folders that fit [group], or describes a new one; the name it gets is shown while typing. */
@Composable
internal fun ShareFolderDialog(proposal: ShareProposal, group: ShareGroup, onEdit: ((ShareProposal) -> ShareProposal) -> Unit, onDismiss: () -> Unit) {
    val now = group.folder
    var existing by rememberSaveable { mutableStateOf((now as? ShareFolder.Existing)?.name) }
    var new by rememberSaveable { mutableStateOf(now is ShareFolder.New || group.options.isEmpty()) }
    var description by rememberSaveable { mutableStateOf((now as? ShareFolder.New)?.description.orEmpty()) }
    // The proposal itself tells what the description leads to.
    val result = if (new) proposal.withNewFolder(group.date, description).groups.firstOrNull { it.date == group.date }?.folder else null
    val usable = if (new) result?.name != null else existing in group.options
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.shared_copy_folder_title, dayTitle(group.date))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                group.options.forEach { name ->
                    Option(name, folderText(group.existingFolder(name), group.links), selected = !new && existing == name, tag = "shareOption:$name") {
                        existing = name
                        new = false
                    }
                }
                Option(stringResource(R.string.shared_copy_folder_new), null, selected = new, tag = "shareOptionNew") { new = true }
                if (new) {
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = { Text(stringResource(R.string.shared_copy_description)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("shareDescription"),
                    )
                    val text = when (result) {
                        is ShareFolder.New -> stringResource(R.string.shared_copy_name_new, result.name)
                        is ShareFolder.Existing -> stringResource(R.string.shared_copy_name_exists, result.name)
                        ShareFolder.Linked -> stringResource(R.string.shared_copy_name_linked)
                        else -> null
                    }
                    text?.let { Text(it, Modifier.testTag("shareNewName").semantics { liveRegion = LiveRegionMode.Polite }) }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val name = existing
                    onEdit { if (new || name == null) it.withNewFolder(group.date, description) else it.withExistingFolder(group.date, name) }
                },
                enabled = usable,
                modifier = Modifier.testTag("shareUseFolder"),
            ) { Text(stringResource(R.string.shared_copy_use_folder)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("shareFolderCancel")) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun Option(name: String, about: String?, selected: Boolean, tag: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onClick).padding(vertical = 8.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(name)
            about?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** Picks a day that a photo can have: not before digital photos and not in the future. [month] is shown first when there is no [initial] day. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShareDayDialog(initial: LocalDate?, month: YearMonth?, zone: ZoneId, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val latest = remember { LocalDate.now(zone).plusDays(1) }
    // The picker counts in UTC days.
    fun LocalDate.millis() = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val picker = rememberDatePickerState(
        initialSelectedDateMillis = initial?.takeIf { it in ShareDates.EARLIEST..latest }?.millis(),
        initialDisplayedMonthMillis = (initial ?: month?.atDay(1))?.takeIf { it in ShareDates.EARLIEST..latest }?.millis(),
        yearRange = ShareDates.EARLIEST.year..latest.year,
        selectableDates = remember {
            object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= latest.millis()

                override fun isSelectableYear(year: Int) = year <= latest.year
            }
        },
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            val picked = picker.selectedDateMillis
            TextButton(
                onClick = { if (picked != null) onPick(Instant.ofEpochMilli(picked).atZone(ZoneOffset.UTC).toLocalDate()) },
                enabled = picked != null,
                modifier = Modifier.testTag("shareUseDay"),
            ) { Text(stringResource(R.string.shared_copy_day_use)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("shareDayCancel")) { Text(stringResource(R.string.cancel)) } },
    ) {
        DatePicker(picker, Modifier.verticalScroll(rememberScrollState()))
    }
}

/** The photos of [group] with their day and where it comes from, to change the day of some or leave them out. */
@Composable
internal fun SharePhotosPage(
    proposal: ShareProposal,
    group: ShareGroup,
    page: ShareDialog.Photos,
    onEdit: ((ShareProposal) -> ShareProposal) -> Unit,
    onDialog: (ShareDialog?) -> Unit,
) {
    // One photo needs no selection.
    val selected = if (group.photos.size == 1) setOf(group.photos.single().key) else page.selected
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.shared_copy_photos_title), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            Action(R.string.shared_copy_back, "sharePhotosBack") { onDialog(null) }
        }
        if (group.photos.size > 1) {
            Text(stringResource(R.string.shared_copy_photos_help))
            Action(R.string.shared_copy_select_all, "shareSelectAll") { onDialog(page.copy(selected = group.photos.mapTo(HashSet()) { it.key })) }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("sharePhotosList"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(group.photos, key = { it.key }) { photo ->
                val on = photo.key in selected
                Row(
                    Modifier.fillMaxWidth().toggleable(value = on, enabled = group.photos.size > 1, role = Role.Checkbox) {
                        onDialog(page.copy(selected = if (it) selected + photo.key else selected - photo.key))
                    }.padding(vertical = 4.dp).testTag("sharePhoto:${photo.key}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (group.photos.size > 1) Checkbox(checked = on, onCheckedChange = null)
                    Thumbnail(photo)
                    Column(Modifier.weight(1f)) {
                        Text(photo.name)
                        photo.date?.let { Text(dayText(it), style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action(R.string.shared_copy_pick_day, "shareSelectedDay", enabled = selected.isNotEmpty()) {
                val day = group.photos.firstOrNull { it.key in selected }?.date?.day
                onDialog(ShareDialog.Day(selected, day, from = page))
            }
            Action(R.string.shared_copy_leave_out, "shareSelectedWithout", enabled = selected.isNotEmpty()) { onEdit { it.without(selected) } }
        }
    }
}

@Composable
private fun dayText(date: ShareDate): String = stringResource(
    when (date.origin) {
        ShareDateOrigin.FILE -> R.string.shared_copy_origin_file
        ShareDateOrigin.FILE_NAME -> R.string.shared_copy_origin_name
        ShareDateOrigin.USER -> R.string.shared_copy_origin_user
    },
    dayTitle(date.day),
)
