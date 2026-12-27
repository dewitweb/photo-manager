package io.github.dewitweb.nasbackup.app.settings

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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.source.BackupFolder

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
) {
    val form = state.form
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section(stringResource(R.string.settings_connection))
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

        Section(stringResource(R.string.settings_targets))
        OutlinedTextField(
            value = form.photoBaseDir,
            onValueChange = { v -> onEdit { it.copy(photoBaseDir = v) } },
            label = { Text(stringResource(R.string.settings_photo_dir)) },
            supportingText = { Text(stringResource(R.string.settings_photo_dir_help)) },
            singleLine = true,
            enabled = state.loaded,
            modifier = Modifier.fillMaxWidth().testTag("photoDir"),
        )
        Toggle(stringResource(R.string.settings_photo_folder_per_app), form.photoFolderPerApp) { v ->
            onEdit { it.copy(photoFolderPerApp = v) }
        }
        OutlinedTextField(
            value = form.folderBaseDir,
            onValueChange = { v -> onEdit { it.copy(folderBaseDir = v) } },
            label = { Text(stringResource(R.string.settings_folder_dir)) },
            supportingText = { Text(stringResource(R.string.settings_folder_dir_help)) },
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
        OutlinedButton(onClick = onAddFolder, enabled = state.loaded) { Text(stringResource(R.string.settings_add_folder)) }

        Section(stringResource(R.string.settings_when))
        Toggle(stringResource(R.string.settings_wifi_only), form.wifiOnly) { v -> onEdit { it.copy(wifiOnly = v) } }
        Toggle(stringResource(R.string.settings_charging_only), form.chargingOnly) { v -> onEdit { it.copy(chargingOnly = v) } }
        Toggle(stringResource(R.string.settings_include_videos), form.includeVideos) { v -> onEdit { it.copy(includeVideos = v) } }
        Toggle(stringResource(R.string.settings_nas_continuous), form.nasContinuous) { v -> onEdit { it.copy(nasContinuous = v) } }

        state.problems.forEach { Text(problemText(it), color = MaterialTheme.colorScheme.error) }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSave, enabled = state.loaded && state.canSave && state.dirty, modifier = Modifier.testTag("save")) {
                Text(stringResource(R.string.settings_save))
            }
            OutlinedButton(onClick = onTest, enabled = state.canTest, modifier = Modifier.testTag("test")) {
                Text(stringResource(R.string.settings_test))
            }
        }
        if (state.testing) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.padding(4.dp))
                Text(stringResource(R.string.settings_testing))
            }
        }
        TestResultView(state.testResult, onConfirmHostKey, onDismissTestResult)
        Spacer(Modifier.padding(24.dp))
    }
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
private fun Toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun problemText(problem: NasSettings.Problem): String = stringResource(
    when (problem) {
        NasSettings.Problem.NO_ADDRESS -> R.string.problem_no_address
        NasSettings.Problem.NO_USERNAME -> R.string.problem_no_username
        NasSettings.Problem.NO_PASSWORD -> R.string.problem_no_password
        NasSettings.Problem.INVALID_PHOTO_DIR -> R.string.problem_invalid_photo_dir
        NasSettings.Problem.INVALID_FOLDER_DIR -> R.string.problem_invalid_folder_dir
        NasSettings.Problem.DUPLICATE_FOLDER_NAME -> R.string.problem_duplicate_folder_name
    },
)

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
