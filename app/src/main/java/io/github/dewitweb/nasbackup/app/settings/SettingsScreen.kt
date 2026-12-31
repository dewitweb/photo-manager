// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.core.share.ShareLayout

enum class SettingsPage { MAIN, CONNECTION, BACKUP, CONDITIONS, APP_DATA, GALLERY, UPDATES, PRIVACY }

private val CONNECTION_PROBLEMS = setOf(NasSettings.Problem.NO_ADDRESS, NasSettings.Problem.NO_USERNAME, NasSettings.Problem.NO_PASSWORD)

/** Shown in the error state of their folder field, so they are not repeated below the fields. */
private val FIELD_PROBLEMS = setOf(NasSettings.Problem.INVALID_PHOTO_DIR, NasSettings.Problem.INVALID_FOLDER_DIR) + NasSettings.SHARED_DIR_PROBLEMS

private fun NasSettings.Problem.page() = if (this in CONNECTION_PROBLEMS) SettingsPage.CONNECTION else SettingsPage.BACKUP

/** Settings as a main menu with one page per topic; back returns to the menu. */
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    onEdit: ((SettingsForm) -> SettingsForm) -> Unit,
    onAddFolder: () -> Unit,
    onRemoveFolder: (BackupFolder) -> Unit,
    onSave: () -> Unit,
    onTest: () -> Unit,
    onConfirmHostKey: (String) -> Unit,
    onDismissTestResult: () -> Unit,
    modifier: Modifier = Modifier,
    initialPage: SettingsPage = SettingsPage.MAIN,
    /** No NAS is set up (stored settings): the gallery page shows no NAS delete options. */
    localOnly: Boolean = false,
    /** The app language, shown on the main menu; a choice takes effect at once (no save needed). */
    language: AppLanguage = AppLanguage.NL,
    onLanguageChange: (AppLanguage) -> Unit = {},
    /** App data page: database backup status and restore, under its switch. */
    appDataDatabase: @Composable () -> Unit = {},
    /** App data page: settings backup status and restore, under its switch. */
    appDataSettings: @Composable () -> Unit = {},
    /** App data page: the one button that saves what is switched on. */
    appDataBackupNow: @Composable () -> Unit = {},
    /** App updates page; takes effect at once (no save needed). Its summary is shown on the main menu. */
    updates: @Composable () -> Unit = {},
    updatesSummary: String = "",
    /** Picks a folder on this phone for a restored folder name; see [SettingsViewModel.mapFolder]. */
    onMapFolder: (String) -> Unit = {},
    onDropPendingFolder: (String) -> Unit = {},
    onReload: () -> Unit = {},
    blockScreenCapture: Boolean? = null,
    onBlockScreenCaptureChange: (Boolean) -> Unit = {},
) {
    var page by rememberSaveable { mutableStateOf(initialPage) }
    BackHandler(enabled = page != SettingsPage.MAIN) { page = SettingsPage.MAIN }
    if (page == SettingsPage.MAIN) {
        MainMenu(state, localOnly, language, onLanguageChange, updatesSummary, onOpen = { page = it }, modifier)
        return
    }
    val form = state.form
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { page = SettingsPage.MAIN }, modifier = Modifier.testTag("settingsBack")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.gallery_nas_up))
            }
            Text(stringResource(page.title()), style = MaterialTheme.typography.titleLarge)
        }
        when (page) {
            SettingsPage.CONNECTION -> ConnectionFields(state, onEdit)
            SettingsPage.BACKUP -> BackupFields(state, onEdit, onAddFolder, onRemoveFolder, onMapFolder, onDropPendingFolder)
            SettingsPage.CONDITIONS -> ConditionsFields(state, onEdit)
            SettingsPage.APP_DATA -> AppDataFields(state, onEdit, appDataDatabase, appDataSettings, appDataBackupNow)
            SettingsPage.GALLERY -> GalleryFields(state, localOnly, onEdit)
            SettingsPage.UPDATES -> updates()
            SettingsPage.PRIVACY -> {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.settings_block_screen_capture), Modifier.weight(1f))
                    Switch(
                        checked = blockScreenCapture ?: true,
                        onCheckedChange = onBlockScreenCaptureChange,
                        enabled = blockScreenCapture != null,
                        modifier = Modifier.testTag("blockScreenCapture"),
                    )
                }
                Text(stringResource(R.string.settings_block_screen_capture_help), style = MaterialTheme.typography.bodySmall)
            }
            SettingsPage.MAIN -> Unit
        }
        if (page == SettingsPage.UPDATES || page == SettingsPage.PRIVACY) {
            Spacer(Modifier.padding(24.dp))
            return@Column
        }

        state.shownProblems().filter { it.page() == page && it !in FIELD_PROBLEMS }.forEach { Text(problemText(it), color = MaterialTheme.colorScheme.error) }
        if (page != SettingsPage.CONNECTION && form.invalidAddresses.isNotEmpty()) {
            Text(
                stringResource(R.string.settings_invalid_addresses, form.invalidAddresses.joinToString()),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("invalidAddresses"),
            )
        }
        // Blocks saving, so the other pages tell why too.
        if (page != SettingsPage.BACKUP) {
            state.sharedDirProblem?.let {
                Text(sharedDirProblemText(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("sharedDirProblem"))
            }
        }
        if (state.conflict) {
            Text(stringResource(R.string.settings_conflict), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("settingsConflict"))
            OutlinedButton(onClick = onReload, modifier = Modifier.testTag("reloadSettings")) { Text(stringResource(R.string.settings_reload)) }
        }
        if (state.folderAccessMissing.isNotEmpty()) {
            Text(
                stringResource(R.string.settings_folder_access_missing, state.folderAccessMissing.joinToString(", ")),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("folderAccessMissing"),
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSave, enabled = state.loaded && state.canSave && state.dirty, modifier = Modifier.testTag("save")) {
                Text(stringResource(R.string.settings_save))
            }
            if (page == SettingsPage.CONNECTION) {
                OutlinedButton(onClick = onTest, enabled = state.canTest, modifier = Modifier.testTag("test")) {
                    Text(stringResource(R.string.settings_test))
                }
            }
        }
        if (page == SettingsPage.CONNECTION) {
            if (state.testing) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.padding(4.dp))
                    Text(stringResource(R.string.settings_testing))
                }
            }
            TestResultView(state.testResult, onConfirmHostKey, onDismissTestResult)
        }
        Spacer(Modifier.padding(24.dp))
    }
}

/** An empty form is a valid choice (no NAS), so it shows no problems, except one that blocks saving. */
private fun SettingsUiState.shownProblems() =
    if (form.toSettings().targetState == BackupTargetState.NONE) listOfNotNull(sharedDirProblem) else problems

private fun SettingsPage.title() = when (this) {
    SettingsPage.CONNECTION -> R.string.settings_connection
    SettingsPage.BACKUP -> R.string.settings_backup
    SettingsPage.CONDITIONS -> R.string.settings_conditions
    SettingsPage.APP_DATA -> R.string.settings_app_data
    SettingsPage.GALLERY -> R.string.settings_sync
    SettingsPage.UPDATES -> R.string.settings_updates
    SettingsPage.PRIVACY -> R.string.settings_privacy
    SettingsPage.MAIN -> R.string.tab_settings
}

@Composable
private fun MainMenu(
    state: SettingsUiState,
    localOnly: Boolean,
    language: AppLanguage,
    onLanguageChange: (AppLanguage) -> Unit,
    updatesSummary: String,
    onOpen: (SettingsPage) -> Unit,
    modifier: Modifier,
) {
    val form = state.form
    val notSet = stringResource(R.string.settings_not_set)
    val problemPages = state.shownProblems().map { it.page() }.toSet()
    Column(modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        MenuEntry(
            SettingsPage.CONNECTION, Icons.Default.Lan,
            summary = form.addresses.lines().firstOrNull { it.isNotBlank() }?.let { "${it.trim()} · ${form.username}" } ?: notSet,
            hasProblem = SettingsPage.CONNECTION in problemPages || form.invalidAddresses.isNotEmpty(), onOpen = onOpen,
        )
        MenuEntry(
            SettingsPage.BACKUP, if (localOnly) Icons.Default.Folder else Icons.Default.CloudUpload,
            summary = form.photoBaseDir.ifBlank { notSet } +
                if (form.photoFolderPerApp && form.photoBaseDir.isNotBlank()) " · " + stringResource(R.string.settings_summary_per_app) else "",
            hasProblem = SettingsPage.BACKUP in problemPages || form.pendingFolders.isNotEmpty(), onOpen = onOpen,
        )
        MenuEntry(
            SettingsPage.CONDITIONS, Icons.Default.Schedule,
            summary = if (state.loaded) conditionsSummary(form) else "", hasProblem = false, onOpen = onOpen,
        )
        MenuEntry(
            SettingsPage.APP_DATA, Icons.Default.Storage,
            summary = when {
                !state.loaded -> ""
                form.toSettings().targetState != BackupTargetState.READY -> notSet
                else -> appDataSummary(form)
            },
            hasProblem = false, onOpen = onOpen,
        )
        MenuEntry(
            SettingsPage.GALLERY, Icons.Default.PhotoLibrary,
            summary = stringResource(if (localOnly) PhoneDeleteMode.PHONE_ONLY.label() else form.phoneSwipeDelete.label()),
            hasProblem = false, onOpen = onOpen,
        )
        MenuEntry(SettingsPage.UPDATES, Icons.Default.SystemUpdate, summary = updatesSummary, hasProblem = false, onOpen = onOpen)
        MenuEntry(SettingsPage.PRIVACY, Icons.Default.Security, summary = stringResource(R.string.settings_block_screen_capture), hasProblem = false, onOpen = onOpen)
        LanguageChoice(language, onLanguageChange)
    }
}

@Composable
private fun LanguageChoice(language: AppLanguage, onChange: (AppLanguage) -> Unit) {
    Text(
        stringResource(R.string.settings_language),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
    Column(Modifier.selectableGroup()) {
        AppLanguage.entries.forEach { option ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
                    .selectable(selected = language == option, role = Role.RadioButton, onClick = { onChange(option) })
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("language:${option.name}"),
            ) {
                RadioButton(selected = language == option, onClick = null)
                // Each language name is written in its own language and marked so, so screen readers pronounce it well.
                Text(
                    AnnotatedString(stringResource(option.label), SpanStyle(localeList = LocaleList(option.tag))),
                    Modifier.padding(start = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun MenuEntry(page: SettingsPage, icon: ImageVector, summary: String, hasProblem: Boolean, onOpen: (SettingsPage) -> Unit) {
    ListItem(
        headlineContent = { Text(stringResource(page.title())) },
        supportingContent = { Text(summary) },
        leadingContent = { Icon(icon, null) },
        trailingContent = {
            if (hasProblem) Icon(Icons.Default.ErrorOutline, stringResource(R.string.settings_needs_attention), tint = MaterialTheme.colorScheme.error)
        },
        modifier = Modifier.clickable { onOpen(page) }.testTag("menu:${page.name}"),
    )
}

@Composable
private fun ConnectionFields(state: SettingsUiState, onEdit: ((SettingsForm) -> SettingsForm) -> Unit) {
    val form = state.form
    OutlinedTextField(
        value = form.addresses,
        onValueChange = { v -> onEdit { it.copy(addresses = v) } },
        label = { Text(stringResource(R.string.settings_addresses)) },
        supportingText = {
            val invalid = form.invalidAddresses
            Text(
                if (invalid.isEmpty()) stringResource(R.string.settings_addresses_help)
                else stringResource(R.string.settings_invalid_addresses, invalid.joinToString()),
            )
        },
        isError = form.invalidAddresses.isNotEmpty(),
        minLines = 2,
        enabled = state.loaded,
        modifier = Modifier.fillMaxWidth().testTag("addresses"),
    )
    OutlinedTextField(
        value = form.username,
        onValueChange = { v -> onEdit { it.copy(username = v) } },
        label = { Text(stringResource(R.string.settings_username)) },
        singleLine = true,
        enabled = state.loaded,
        modifier = Modifier.fillMaxWidth().testTag("username"),
    )
    PasswordField(
        password = form.password,
        loaded = state.loaded,
        onChange = { v -> onEdit { if (it.password == v) it else it.copy(password = v) } },
    )
    form.hostKeyFingerprint?.let {
        Text(stringResource(R.string.settings_host_key, it), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun BackupFields(
    state: SettingsUiState,
    onEdit: ((SettingsForm) -> SettingsForm) -> Unit,
    onAddFolder: () -> Unit,
    onRemoveFolder: (BackupFolder) -> Unit,
    onMapFolder: (String) -> Unit,
    onDropPendingFolder: (String) -> Unit,
) {
    val form = state.form
    val problems = state.shownProblems()
    val photoProblem = NasSettings.Problem.INVALID_PHOTO_DIR in problems
    val folderProblem = NasSettings.Problem.INVALID_FOLDER_DIR in problems
    Section(stringResource(R.string.settings_targets))
    OutlinedTextField(
        value = form.photoBaseDir,
        onValueChange = { v -> onEdit { it.copy(photoBaseDir = v) } },
        label = { Text(stringResource(R.string.settings_photo_dir)) },
        supportingText = {
            Text(if (photoProblem) problemText(NasSettings.Problem.INVALID_PHOTO_DIR) else stringResource(R.string.settings_photo_dir_help))
        },
        isError = photoProblem,
        singleLine = true,
        enabled = state.loaded,
        modifier = Modifier.fillMaxWidth().testTag("photoDir"),
    )
    Toggle(stringResource(R.string.settings_photo_folder_per_app), form.photoFolderPerApp) { v ->
        onEdit { it.copy(photoFolderPerApp = v) }
    }
    Toggle(stringResource(R.string.settings_include_videos), form.includeVideos, Modifier.testTag("includeVideos")) { v ->
        onEdit { it.copy(includeVideos = v) }
    }
    OutlinedTextField(
        value = form.folderBaseDir,
        onValueChange = { v -> onEdit { it.copy(folderBaseDir = v) } },
        label = { Text(stringResource(R.string.settings_folder_dir)) },
        supportingText = {
            Text(if (folderProblem) problemText(NasSettings.Problem.INVALID_FOLDER_DIR) else stringResource(R.string.settings_folder_dir_help))
        },
        isError = folderProblem,
        singleLine = true,
        enabled = state.loaded,
        modifier = Modifier.fillMaxWidth().testTag("folderDir"),
    )
    Text(stringResource(R.string.settings_folders), style = MaterialTheme.typography.titleSmall)
    form.folders.forEach { folder ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(folder.name, Modifier.weight(1f))
            TextButton(onClick = { onRemoveFolder(folder) }) { Text(stringResource(R.string.settings_remove_folder)) }
        }
    }
    if (form.pendingFolders.isNotEmpty()) {
        Text(stringResource(R.string.settings_pending_folders), color = MaterialTheme.colorScheme.error)
        form.pendingFolders.forEach { name ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { onMapFolder(name) }, enabled = state.loaded, modifier = Modifier.testTag("mapFolder:$name")) {
                    Text(stringResource(R.string.settings_map_folder))
                }
                TextButton(onClick = { onDropPendingFolder(name) }) { Text(stringResource(R.string.settings_remove_folder)) }
            }
        }
    }
    OutlinedButton(onClick = onAddFolder, enabled = state.loaded) { Text(stringResource(R.string.settings_add_folder)) }
    SharedDirFields(state, onEdit)
}

/** The optional folder for shared copies; its layout is only asked when there is a folder. */
@Composable
private fun SharedDirFields(state: SettingsUiState, onEdit: ((SettingsForm) -> SettingsForm) -> Unit) {
    val form = state.form
    val problem = state.sharedDirProblem
    OutlinedTextField(
        value = form.sharedDir,
        onValueChange = { v -> onEdit { it.copy(sharedDir = v) } },
        label = { Text(stringResource(R.string.settings_shared_dir_optional)) },
        supportingText = { Text(if (problem != null) sharedDirProblemText(problem) else stringResource(R.string.settings_shared_dir_help)) },
        isError = problem != null,
        singleLine = true,
        enabled = state.loaded,
        modifier = Modifier.fillMaxWidth().testTag("sharedDir"),
    )
    if (form.sharedDir.isBlank()) return
    Text(stringResource(R.string.settings_share_layout), style = MaterialTheme.typography.titleSmall)
    Column(Modifier.selectableGroup()) {
        ShareLayout.entries.forEach { layout ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
                    .selectable(
                        selected = form.shareLayout == layout,
                        enabled = state.loaded,
                        role = Role.RadioButton,
                        onClick = { onEdit { it.copy(shareLayout = layout) } },
                    )
                    .testTag("shareLayout:${layout.name}"),
            ) {
                RadioButton(selected = form.shareLayout == layout, onClick = null, enabled = state.loaded)
                Text(stringResource(layout.label()), Modifier.padding(start = 8.dp))
            }
        }
    }
}

internal fun ShareLayout.label() = when (this) {
    ShareLayout.PER_DAY -> R.string.settings_share_layout_per_day
    ShareLayout.PER_MONTH -> R.string.settings_share_layout_per_month
}

@Composable
private fun ConditionsFields(state: SettingsUiState, onEdit: ((SettingsForm) -> SettingsForm) -> Unit) {
    val form = state.form
    Toggle(stringResource(R.string.settings_wifi_only), form.wifiOnly, Modifier.testTag("wifiOnly")) { v -> onEdit { it.copy(wifiOnly = v) } }
    Toggle(stringResource(R.string.settings_charging_only), form.chargingOnly, Modifier.testTag("chargingOnly")) { v ->
        onEdit { it.copy(chargingOnly = v) }
    }
    Text(stringResource(R.string.settings_conditions_battery), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun AppDataFields(
    state: SettingsUiState,
    onEdit: ((SettingsForm) -> SettingsForm) -> Unit,
    database: @Composable () -> Unit,
    settings: @Composable () -> Unit,
    backupNow: @Composable () -> Unit,
) {
    val form = state.form
    Section(stringResource(R.string.settings_db_backup))
    Toggle(stringResource(R.string.settings_db_backup_enabled), form.dbBackupEnabled, Modifier.testTag("dbBackupEnabled")) { v ->
        onEdit { it.copy(dbBackupEnabled = v) }
    }
    database()

    Section(stringResource(R.string.settings_app_data_settings))
    Toggle(stringResource(R.string.settings_config_backup_enabled), form.configBackupEnabled, Modifier.testTag("configBackupEnabled")) { v ->
        onEdit { it.copy(configBackupEnabled = v) }
    }
    Text(stringResource(R.string.settings_config_backup_notice), style = MaterialTheme.typography.bodySmall)
    settings()

    backupNow()
}

@Composable
private fun conditionsSummary(form: SettingsForm): String =
    stringResource(if (form.wifiOnly) R.string.settings_summary_wifi_only else R.string.settings_summary_any_network) + " · " +
        stringResource(if (form.chargingOnly) R.string.settings_summary_only_charging else R.string.settings_summary_also_not_charging)

@Composable
private fun appDataSummary(form: SettingsForm): String = stringResource(
    when {
        form.dbBackupEnabled && form.configBackupEnabled -> R.string.settings_summary_db_and_settings
        form.dbBackupEnabled -> R.string.settings_summary_db_only
        form.configBackupEnabled -> R.string.settings_summary_settings_only
        else -> R.string.settings_summary_off
    },
)

@Composable
private fun GalleryFields(state: SettingsUiState, localOnly: Boolean, onEdit: ((SettingsForm) -> SettingsForm) -> Unit) {
    Section(stringResource(R.string.settings_swipe_delete_title))
    if (localOnly) {
        Text(stringResource(R.string.settings_swipe_delete_local_only), Modifier.testTag("swipeDeleteLocalOnly"))
        Text(stringResource(R.string.settings_gallery_view_hint_local_only))
        return
    }
    Column(Modifier.selectableGroup()) {
        PhoneDeleteMode.entries.forEach { mode ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
                    .selectable(
                        selected = state.form.phoneSwipeDelete == mode,
                        enabled = state.loaded,
                        role = Role.RadioButton,
                        onClick = { onEdit { it.copy(phoneSwipeDelete = mode) } },
                    )
                    .testTag("deleteMode:${mode.name}"),
            ) {
                RadioButton(selected = state.form.phoneSwipeDelete == mode, onClick = null, enabled = state.loaded)
                Text(stringResource(mode.label()), Modifier.padding(start = 8.dp))
            }
        }
    }
    Text(stringResource(R.string.settings_gallery_view_hint))
}

internal fun PhoneDeleteMode.label() = when (this) {
    PhoneDeleteMode.PHONE_ONLY -> R.string.settings_swipe_delete_phone_only
    PhoneDeleteMode.PHONE_IF_ON_NAS -> R.string.settings_swipe_delete_phone_if_on_nas
    PhoneDeleteMode.PHONE_AND_NAS -> R.string.settings_swipe_delete_phone_and_nas
    PhoneDeleteMode.ASK -> R.string.settings_swipe_delete_ask
}

@Composable
private fun PasswordField(password: String, loaded: Boolean, onChange: (String) -> Unit) {
    // The secure field owns its text state; recreate it once the stored settings are loaded.
    val fieldState = remember(loaded) { TextFieldState(password) }
    val latestPassword by rememberUpdatedState(password)
    LaunchedEffect(fieldState) {
        snapshotFlow { fieldState.text.toString() }.collect { if (it != latestPassword) onChange(it) }
    }
    OutlinedSecureTextField(
        state = fieldState,
        label = { Text(stringResource(R.string.settings_password)) },
        enabled = loaded,
        modifier = Modifier.fillMaxWidth().testTag("password"),
    )
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
}

@Composable
private fun Toggle(label: String, checked: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, modifier = modifier)
    }
}

@Composable
private fun problemText(problem: NasSettings.Problem): String = stringResource(problem.textRes())

/** In the form the value is not stored yet, so this tells that it cannot be saved instead of that the backup is paused. */
@Composable
private fun sharedDirProblemText(problem: NasSettings.Problem): String = stringResource(
    if (problem == NasSettings.Problem.SHARED_DIR_OVERLAP) R.string.settings_shared_dir_overlap else R.string.settings_shared_dir_invalid,
)

internal fun NasSettings.Problem.textRes(): Int =
    when (this) {
        NasSettings.Problem.NO_ADDRESS -> R.string.problem_no_address
        NasSettings.Problem.NO_USERNAME -> R.string.problem_no_username
        NasSettings.Problem.NO_PASSWORD -> R.string.problem_no_password
        NasSettings.Problem.INVALID_PHOTO_DIR -> R.string.problem_invalid_photo_dir
        NasSettings.Problem.INVALID_FOLDER_DIR -> R.string.problem_invalid_folder_dir
        NasSettings.Problem.DUPLICATE_FOLDER_NAME -> R.string.problem_duplicate_folder_name
        NasSettings.Problem.INVALID_SHARED_DIR -> R.string.problem_invalid_shared_dir
        NasSettings.Problem.SHARED_DIR_OVERLAP -> R.string.problem_shared_dir_overlap
    }

private fun SharedDirState.textRes() = when (this) {
    SharedDirState.FOUND -> R.string.test_shared_dir_found
    SharedDirState.EMPTY -> R.string.test_shared_dir_empty
    SharedDirState.MISSING -> R.string.test_shared_dir_missing
    SharedDirState.NOT_A_FOLDER -> R.string.test_shared_dir_not_a_folder
    SharedDirState.LINK -> R.string.test_shared_dir_link
    SharedDirState.UNREADABLE -> R.string.test_shared_dir_unreadable
}

@Composable
private fun TestResultView(result: ConnectionTestResult?, onConfirmHostKey: (String) -> Unit, onDismiss: () -> Unit) {
    when (result) {
        null -> Unit
        is ConnectionTestResult.Ok -> Card(Modifier.fillMaxWidth().testTag("testResult")) {
            Column(Modifier.padding(12.dp)) {
                Text(stringResource(R.string.test_ok, result.address.toString()))
                if (result.unwritableDirs.isNotEmpty()) {
                    Text(stringResource(R.string.test_unwritable, result.unwritableDirs.joinToString()), color = MaterialTheme.colorScheme.error)
                }
                result.sharedDir?.let {
                    val usable = it.state == SharedDirState.FOUND || it.state == SharedDirState.EMPTY
                    Text(stringResource(it.state.textRes(), it.dir), color = if (usable) Color.Unspecified else MaterialTheme.colorScheme.error)
                }
            }
        }
        ConnectionTestResult.WrongPassword -> Card(Modifier.fillMaxWidth().testTag("testResult")) {
            Text(stringResource(R.string.test_wrong_password), Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error)
        }
        is ConnectionTestResult.Unreachable -> Card(Modifier.fillMaxWidth().testTag("testResult")) {
            Column(Modifier.padding(12.dp)) {
                Text(stringResource(R.string.test_unreachable), color = MaterialTheme.colorScheme.error)
                result.errors.forEach { (address, message) -> Text("• $address: $message", style = MaterialTheme.typography.bodySmall) }
            }
        }
        is ConnectionTestResult.UnknownHostKey -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.test_unknown_host_key_title)) },
            text = { Text(stringResource(R.string.test_unknown_host_key, result.address.toString(), result.fingerprint)) },
            confirmButton = { Button(onClick = { onConfirmHostKey(result.fingerprint) }) { Text(stringResource(R.string.test_accept_key)) } },
            dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        )
        is ConnectionTestResult.HostKeyChanged -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.test_host_key_changed_title)) },
            text = { Text(stringResource(R.string.test_host_key_changed, result.address.toString(), result.expected, result.actual)) },
            // Dismiss is the prominent action here: accepting a changed key must be a deliberate choice.
            confirmButton = { Button(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
            dismissButton = { TextButton(onClick = { onConfirmHostKey(result.actual) }) { Text(stringResource(R.string.test_accept_key)) } },
        )
    }
}
