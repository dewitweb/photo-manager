// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** The exclusion rules: apps, folders and single photos or videos. Changes take effect at once; nothing is deleted. */
@Composable
fun ExclusionsScreen(
    state: ExclusionsState,
    onClose: () -> Unit,
    onApp: (name: String, excluded: Boolean) -> Unit,
    onFolder: (path: String, excluded: Boolean) -> Unit,
    onIncludePhoto: (key: String) -> Unit,
    onIncludeAll: () -> Unit,
    onRemoveDamaged: () -> Unit,
    modifier: Modifier = Modifier,
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
    notices: Flow<ExclusionsNotice> = emptyFlow(),
) {
    BackHandler(onBack = onClose)
    val failedText = stringResource(R.string.exclusions_change_failed)
    LaunchedEffect(notices) {
        notices.collect { snackbar.showSnackbar(failedText) }
    }
    var confirmRemoveDamaged by rememberSaveable { mutableStateOf(false) }
    var confirmIncludeAll by rememberSaveable { mutableStateOf(false) }
    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        LazyColumn(modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "header") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose, modifier = Modifier.testTag("exclusionsBack")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.gallery_nas_up))
                    }
                    Text(stringResource(R.string.exclusions_title), style = MaterialTheme.typography.titleLarge)
                }
                Text(stringResource(R.string.exclusions_explain), style = MaterialTheme.typography.bodyMedium)
            }
            if (state.unreadable) {
                item(key = "unreadable") {
                    Card(Modifier.fillMaxWidth().testTag("exclusionsUnreadable")) {
                        Text(stringResource(R.string.exclusions_unreadable), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                    }
                }
                return@LazyColumn
            }
            item(key = "scan") {
                when (state.scan) {
                    PhoneScanState.WAITING -> Text(stringResource(R.string.exclusions_no_scan), style = MaterialTheme.typography.bodySmall)
                    PhoneScanState.NO_PERMISSION -> Text(stringResource(R.string.exclusions_no_permission), style = MaterialTheme.typography.bodySmall)
                    PhoneScanState.READY -> Unit
                }
            }
            if (state.damaged > 0) {
                item(key = "damaged") {
                    Card(Modifier.fillMaxWidth().testTag("damagedExclusions")) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(pluralStringResource(R.plurals.exclusions_damaged, state.damaged, state.damaged), color = MaterialTheme.colorScheme.error)
                            Text(stringResource(R.string.exclusions_damaged_help), style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(onClick = { confirmRemoveDamaged = true }, modifier = Modifier.testTag("removeDamaged")) {
                                Text(stringResource(R.string.exclusions_remove_damaged))
                            }
                        }
                    }
                }
            }
            item(key = "apps-title") { SectionTitle(R.string.exclusions_apps) }
            if (state.apps.isEmpty()) item(key = "apps-none") { Text(stringResource(R.string.exclusions_none_apps)) }
            items(state.apps, key = { "app:${it.name}" }) { app ->
                RuleRow(
                    name = app.name,
                    detail = app.count?.let { pluralStringResource(R.plurals.exclusions_files, it, it) },
                    checked = app.excluded,
                    enabled = true,
                    switchTag = "app:${app.name}",
                    onChange = { onApp(app.name, it) },
                )
            }
            item(key = "folders-title") { SectionTitle(R.string.exclusions_folders) }
            if (state.folders.isEmpty()) item(key = "folders-none") { Text(stringResource(R.string.exclusions_none_folders)) }
            items(state.folders, key = { "folder:${it.path}" }) { folder ->
                val through = folder.through
                RuleRow(
                    name = folder.path,
                    detail = when {
                        through != null && folder.excluded -> stringResource(R.string.exclusions_through, through)
                        through != null -> stringResource(R.string.exclusions_partly_through, through)
                        else -> folder.count?.let { pluralStringResource(R.plurals.exclusions_files, it, it) }
                    },
                    checked = folder.excluded,
                    enabled = through == null || !folder.excluded,
                    switchTag = "folder:${folder.path}",
                    onChange = { onFolder(folder.path, it) },
                )
            }
            item(key = "photos-title") {
                Column {
                    SectionTitle(R.string.exclusions_photos)
                    if (state.photos.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(pluralStringResource(R.plurals.exclusions_photo_count, state.photos.size, state.photos.size), Modifier.weight(1f))
                            OutlinedButton(onClick = { confirmIncludeAll = true }, modifier = Modifier.testTag("includeAll")) {
                                Text(stringResource(R.string.exclusions_include_all))
                            }
                        }
                    }
                }
            }
            if (state.photos.isEmpty()) item(key = "photos-none") { Text(stringResource(R.string.exclusions_none_photos)) }
            items(state.photos, key = { "photo:${it.key}" }) { photo ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text(photo.name)
                        Text(photo.folder, style = MaterialTheme.typography.bodySmall)
                        photo.through?.let { Text(stringResource(R.string.exclusions_through, it), style = MaterialTheme.typography.bodySmall) }
                    }
                    val label = stringResource(R.string.exclusions_include_photo, photo.name)
                    TextButton(
                        onClick = { onIncludePhoto(photo.key) },
                        modifier = Modifier.testTag("include:${photo.key}").semantics { contentDescription = label },
                    ) {
                        Text(stringResource(R.string.exclusions_include))
                    }
                }
            }
        }
    }
    if (confirmRemoveDamaged) {
        AlertDialog(
            onDismissRequest = { confirmRemoveDamaged = false },
            title = { Text(stringResource(R.string.exclusions_remove_damaged_title)) },
            text = { Text(stringResource(R.string.exclusions_remove_damaged_text)) },
            confirmButton = {
                Button(onClick = { confirmRemoveDamaged = false; onRemoveDamaged() }, modifier = Modifier.testTag("confirmRemoveDamaged")) {
                    Text(stringResource(R.string.exclusions_confirm))
                }
            },
            dismissButton = { TextButton(onClick = { confirmRemoveDamaged = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (confirmIncludeAll) {
        AlertDialog(
            onDismissRequest = { confirmIncludeAll = false },
            title = { Text(stringResource(R.string.exclusions_include_all_title)) },
            text = { Text(stringResource(R.string.exclusions_include_all_text)) },
            confirmButton = {
                Button(onClick = { confirmIncludeAll = false; onIncludeAll() }, modifier = Modifier.testTag("confirmIncludeAll")) {
                    Text(stringResource(R.string.exclusions_confirm))
                }
            },
            dismissButton = { TextButton(onClick = { confirmIncludeAll = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun SectionTitle(text: Int) {
    Column {
        HorizontalDivider(Modifier.padding(top = 8.dp))
        Text(stringResource(text), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun RuleRow(name: String, detail: String?, checked: Boolean, enabled: Boolean, switchTag: String, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(switchTag)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 48.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(name)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
