// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Editable form; addresses are free text, one per line (or comma separated). */
data class SettingsForm(
    val addresses: String = "",
    val username: String = "",
    val password: String = "",
    val photoBaseDir: String = "",
    val photoFolderPerApp: Boolean = true,
    val folderBaseDir: String = "",
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    val includeVideos: Boolean = true,
    val dbBackupEnabled: Boolean = true,
    val phoneSwipeDelete: PhoneDeleteMode = PhoneDeleteMode.PHONE_IF_ON_NAS,
    val folders: List<BackupFolder> = emptyList(),
    val hostKeyFingerprint: String? = null,
) {
    /** Address entries that could not be parsed. */
    val invalidAddresses: List<String>
        get() = addressLines().filter { NasAddress.parse(it) == null }

    /** The form's fields applied to [base]; settings that are not on the form (e.g. gallery views) are kept. */
    fun toSettings(base: NasSettings = NasSettings()) = base.copy(
        addresses = addressLines().mapNotNull(NasAddress::parse),
        username = username.trim(),
        password = password,
        hostKeyFingerprint = hostKeyFingerprint,
        photoBaseDir = photoBaseDir.trim(),
        photoFolderPerApp = photoFolderPerApp,
        folderBaseDir = folderBaseDir.trim(),
        wifiOnly = wifiOnly,
        chargingOnly = chargingOnly,
        includeVideos = includeVideos,
        dbBackupEnabled = dbBackupEnabled,
        phoneSwipeDelete = phoneSwipeDelete,
        folders = folders,
    )

    private fun addressLines() = addresses.split('\n', ',').map(String::trim).filter(String::isNotEmpty)

    companion object {
        fun from(s: NasSettings) = SettingsForm(
            addresses = s.addresses.joinToString("\n"),
            username = s.username,
            password = s.password,
            photoBaseDir = s.photoBaseDir,
            photoFolderPerApp = s.photoFolderPerApp,
            folderBaseDir = s.folderBaseDir,
            wifiOnly = s.wifiOnly,
            chargingOnly = s.chargingOnly,
            includeVideos = s.includeVideos,
            dbBackupEnabled = s.dbBackupEnabled,
            phoneSwipeDelete = s.phoneSwipeDelete,
            folders = s.folders,
            hostKeyFingerprint = s.hostKeyFingerprint,
        )
    }
}

data class SettingsUiState(
    val loaded: Boolean = false,
    val form: SettingsForm = SettingsForm(),
    val dirty: Boolean = false,
    val testing: Boolean = false,
    val testResult: ConnectionTestResult? = null,
) {
    val problems: List<NasSettings.Problem> get() = form.toSettings().problems()
    val canSave: Boolean get() = form.invalidAddresses.isEmpty()
    val canTest: Boolean get() = !testing && form.invalidAddresses.isEmpty() && form.toSettings().canConnect
}

class SettingsViewModel(
    private val repository: SettingsRepository,
    private val testConnection: (NasSettings) -> ConnectionTestResult,
    private val onSaved: (NasSettings) -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val form = SettingsForm.from(repository.current())
            // Never overwrite edits the user made while the stored settings were still loading.
            _state.update { if (it.dirty) it.copy(loaded = true) else it.copy(loaded = true, form = form) }
        }
    }

    fun edit(transform: (SettingsForm) -> SettingsForm) =
        _state.update { it.copy(form = transform(it.form), dirty = true, testResult = null) }

    fun addFolder(folder: BackupFolder) = edit { form ->
        if (form.folders.any { it.treeUri == folder.treeUri }) form else form.copy(folders = form.folders + folder)
    }

    fun removeFolder(folder: BackupFolder) = edit { it.copy(folders = it.folders - folder) }

    fun save() {
        val current = _state.value
        if (!current.canSave) return
        viewModelScope.launch {
            val settings = current.form.toSettings(repository.current())
            repository.save(settings)
            _state.update { it.copy(dirty = false) }
            if (settings.problems().isEmpty()) onSaved(settings)
        }
    }

    fun test() {
        val current = _state.value
        if (!current.canTest) return
        _state.update { it.copy(testing = true, testResult = null) }
        viewModelScope.launch {
            val result = withContext(io) { testConnection(current.form.toSettings()) }
            _state.update { it.copy(testing = false, testResult = result) }
        }
    }

    /** Pins [fingerprint] after the user compared it with the NAS, saves and tests again. */
    fun confirmHostKey(fingerprint: String) {
        _state.update { it.copy(form = it.form.copy(hostKeyFingerprint = fingerprint), dirty = true) }
        save()
        test()
    }

    fun dismissTestResult() = _state.update { it.copy(testResult = null) }
}
