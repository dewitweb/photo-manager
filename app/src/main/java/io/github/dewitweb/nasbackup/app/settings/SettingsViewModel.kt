// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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
    val sharedDir: String = "",
    val shareLayout: ShareLayout = ShareLayout.PER_DAY,
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    val includeVideos: Boolean = true,
    val dbBackupEnabled: Boolean = true,
    val configBackupEnabled: Boolean = true,
    val phoneSwipeDelete: PhoneDeleteMode = PhoneDeleteMode.PHONE_IF_ON_NAS,
    val folders: List<BackupFolder> = emptyList(),
    /** Restored folder names still waiting for a folder on this phone; see [NasSettings.pendingFolders]. */
    val pendingFolders: List<String> = emptyList(),
    val hostKeyFingerprint: String? = null,
    /** The password was stored but could not be decrypted when loaded; an empty password then keeps the stored one. */
    val passwordUnreadable: Boolean = false,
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
        passwordUnreadable = passwordUnreadable,
        photoBaseDir = photoBaseDir.trim(),
        photoFolderPerApp = photoFolderPerApp,
        folderBaseDir = folderBaseDir.trim(),
        sharedDir = sharedDir.trim(),
        shareLayout = shareLayout,
        wifiOnly = wifiOnly,
        chargingOnly = chargingOnly,
        includeVideos = includeVideos,
        dbBackupEnabled = dbBackupEnabled,
        configBackupEnabled = configBackupEnabled,
        phoneSwipeDelete = phoneSwipeDelete,
        folders = folders,
        pendingFolders = pendingFolders,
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
            sharedDir = s.sharedDir,
            shareLayout = s.shareLayout,
            wifiOnly = s.wifiOnly,
            chargingOnly = s.chargingOnly,
            includeVideos = s.includeVideos,
            dbBackupEnabled = s.dbBackupEnabled,
            configBackupEnabled = s.configBackupEnabled,
            phoneSwipeDelete = s.phoneSwipeDelete,
            folders = s.folders,
            pendingFolders = s.pendingFolders,
            hostKeyFingerprint = s.hostKeyFingerprint,
            passwordUnreadable = s.passwordUnreadable,
        )
    }
}

data class SettingsUiState(
    val loaded: Boolean = false,
    val form: SettingsForm = SettingsForm(),
    val dirty: Boolean = false,
    val testing: Boolean = false,
    val testResult: ConnectionTestResult? = null,
    /** The stored settings the form started from; see [SettingsRepository.versioned]. Null until loaded. */
    val generation: Long? = null,
    /** Saving failed: the settings were saved or restored elsewhere meanwhile. Reload, or edit and reload. */
    val conflict: Boolean = false,
    /** Saving failed: this app has no access (any more) to these phone folders. Remove them and choose them again. */
    val folderAccessMissing: List<String> = emptyList(),
) {
    val problems: List<NasSettings.Problem> get() = form.toSettings().problems()

    /** Blocks saving, as stored it would stop every backup, and testing, as the test writes in the backup folders. */
    val sharedDirProblem: NasSettings.Problem? get() = problems.firstOrNull { it in NasSettings.SHARED_DIR_PROBLEMS }
    val canSave: Boolean get() = form.invalidAddresses.isEmpty() && sharedDirProblem == null
    val canTest: Boolean get() = !testing && canSave && form.toSettings().canConnect
}

class SettingsViewModel(
    private val repository: SettingsRepository,
    private val testConnection: (NasSettings) -> ConnectionTestResult,
    private val onSaved: (NasSettings) -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Folders picked in this form keep their access until it is saved, reloaded or closed; see [FolderGrants]. */
    private val grants: FolderGrants = FolderGrants(repository),
) : ViewModel() {
    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            repository.versioned.collect { stored ->
                _state.update {
                    when {
                        // Never overwrite edits the user made while the stored settings were still loading.
                        !it.loaded -> if (it.dirty) {
                            it.copy(loaded = true, generation = stored.generation)
                        } else {
                            it.copy(loaded = true, form = SettingsForm.from(stored.settings), generation = stored.generation)
                        }
                        // Saved or restored elsewhere: show it, unless the user is editing; then saving reports a conflict.
                        stored.generation == it.generation || it.dirty -> it
                        else -> it.copy(form = SettingsForm.from(stored.settings), generation = stored.generation)
                    }
                }
            }
        }
    }

    /** Typing a new password ends the unreadable state, so clearing it on purpose removes the stored password. */
    fun edit(transform: (SettingsForm) -> SettingsForm) = _state.update { s ->
        val form = transform(s.form)
        val changedPassword = if (form.password != s.form.password) form.copy(passwordUnreadable = false) else form
        s.copy(form = changedPassword, dirty = true, testResult = null, folderAccessMissing = emptyList())
    }

    /** Takes access to a picked folder through [acquire] (short); this form keeps it until saved, reloaded or closed. */
    suspend fun takeFolder(treeUri: String, acquire: () -> Unit) = grants.take(this, treeUri, acquire)

    fun addFolder(folder: BackupFolder) = edit { form ->
        if (form.folders.any { it.treeUri == folder.treeUri }) form else form.copy(folders = form.folders + folder)
    }

    fun removeFolder(folder: BackupFolder) = edit { it.copy(folders = it.folders - folder) }

    /** Links the restored folder [name] to [folder] on this phone; the NAS folder keeps the restored name. */
    fun mapFolder(name: String, folder: BackupFolder) = edit { form ->
        if (name !in form.pendingFolders || form.folders.any { it.treeUri == folder.treeUri }) {
            form
        } else {
            form.copy(folders = form.folders + folder.copy(name = name), pendingFolders = form.pendingFolders - name)
        }
    }

    fun dropPendingFolder(name: String) = edit { it.copy(pendingFolders = it.pendingFolders - name) }

    /** Drops the edits and shows the stored settings, e.g. after a [SettingsUiState.conflict]. */
    fun reload() {
        viewModelScope.launch {
            val stored = repository.versioned.first()
            _state.update {
                it.copy(
                    form = SettingsForm.from(stored.settings), generation = stored.generation, dirty = false, conflict = false, testResult = null,
                    folderAccessMissing = emptyList(),
                )
            }
            grants.unreserve(this@SettingsViewModel)
        }
    }

    override fun onCleared() {
        grants.unreserve(this)
    }

    fun save() {
        val current = _state.value
        if (!current.canSave) return
        viewModelScope.launch {
            val settings = current.form.toSettings(repository.current())
            val generation = try {
                grants.saving(settings.folders.map { it.treeUri }) { repository.save(settings, current.generation) }
            } catch (_: SettingsConflictException) {
                _state.update { it.copy(conflict = true) }
                return@launch
            } catch (e: FolderAccessMissingException) {
                _state.update { s -> s.copy(folderAccessMissing = settings.folders.filter { it.treeUri in e.treeUris }.map { it.name }) }
                return@launch
            }
            // Edits made while saving stay, unsaved; the next save starts from the settings saved now.
            _state.update { s ->
                if (s.form == current.form) s.copy(dirty = false, generation = generation, conflict = false) else s.copy(generation = generation, conflict = false)
            }
            grants.unreserve(this@SettingsViewModel, settings.folders.map { it.treeUri }.toSet())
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
