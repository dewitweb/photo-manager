// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.github.dewitweb.nasbackup.app.dbbackup.ConfigGroup
import io.github.dewitweb.nasbackup.app.dbbackup.ConfigRestore
import io.github.dewitweb.nasbackup.app.dbbackup.ConfigSnapshot
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.app.update.UpdatePrefs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.security.SecureRandom

/**
 * Persists [NasSettings] in DataStore. The password is encrypted with [SecretCipher];
 * if it can no longer be decrypted (e.g. Keystore key lost after a restore), it is treated as not set.
 */
class SettingsRepository(
    private val store: DataStore<Preferences>,
    private val cipher: SecretCipher,
) {
    val settings: Flow<NasSettings> = store.data.map(::toSettings)

    suspend fun current(): NasSettings = settings.first()

    /**
     * The settings with their generation, read together. The generation changes with each [save] and [applyConfig], not
     * with [update] or runtime data, so a form can tell that the settings it shows were replaced meanwhile.
     */
    val versioned: Flow<VersionedSettings> = store.data.map { VersionedSettings(toSettings(it), it[GENERATION] ?: 0L) }

    /**
     * Stores [settings] and returns the new generation. With [expectedGeneration] nothing is stored when the settings
     * were saved or restored meanwhile: then it fails with [SettingsConflictException].
     */
    suspend fun save(settings: NasSettings, expectedGeneration: Long? = null): Long {
        var generation = 0L
        store.edit { p ->
            generation = nextGeneration(p, expectedGeneration)
            write(p, settings)
        }
        return generation
    }

    /**
     * As [save], but stores [transform] of the settings stored at that moment, in the same step, so a change made
     * meanwhile with [update] is kept. Returns the settings stored now with their new generation.
     */
    suspend fun save(expectedGeneration: Long?, transform: (NasSettings) -> NasSettings): VersionedSettings {
        lateinit var saved: VersionedSettings
        store.edit { p ->
            val generation = nextGeneration(p, expectedGeneration)
            saved = VersionedSettings(transform(toSettings(p)), generation)
            write(p, saved.settings)
        }
        return saved
    }

    private fun nextGeneration(p: MutablePreferences, expected: Long?): Long {
        val current = p[GENERATION] ?: 0L
        if (expected != null && current != expected) throw SettingsConflictException()
        return (current + 1).also { p[GENERATION] = it }
    }

    private fun write(p: MutablePreferences, settings: NasSettings) {
        val keepStored = settings.password.isEmpty() && settings.passwordUnreadable && sameAccount(p, settings)
        p[ADDRESSES] = settings.addresses.joinToString("\n")
        p[USERNAME] = settings.username.trim()
        if (settings.password.isNotEmpty()) p[PASSWORD] = cipher.encrypt(settings.password) else if (!keepStored) p.remove(PASSWORD)
        settings.hostKeyFingerprint?.let { p[HOST_KEY] = it } ?: p.remove(HOST_KEY)
        p[PHOTO_DIR] = settings.photoBaseDir.trim()
        p[PHOTO_FOLDER_PER_APP] = settings.photoFolderPerApp
        p[FOLDER_DIR] = settings.folderBaseDir.trim()
        p[WIFI_ONLY] = settings.wifiOnly
        p[CHARGING_ONLY] = settings.chargingOnly
        p[INCLUDE_VIDEOS] = settings.includeVideos
        p[DB_BACKUP_ENABLED] = settings.dbBackupEnabled
        p[CONFIG_BACKUP_ENABLED] = settings.configBackupEnabled
        p[NAS_CONTINUOUS] = settings.nasContinuous
        p[PHONE_BY_FOLDER] = settings.phoneByFolder
        p[FOLDER_SORT_DESCENDING] = settings.folderSortDescending
        p[PHONE_SWIPE_DELETE] = settings.phoneSwipeDelete.name
        p[FOLDERS] = settings.folders.joinToString("\n") { "${it.name.replace('\t', ' ').replace('\n', ' ')}\t${it.treeUri}" }
        if (settings.pendingFolders.isEmpty()) p.remove(PENDING_FOLDERS) else p[PENDING_FOLDERS] = settings.pendingFolders.joinToString("\n")
        if (settings.exclusions.folders.isEmpty()) p.remove(EXCLUSION_FOLDERS) else p[EXCLUSION_FOLDERS] = settings.exclusions.folders
        if (settings.exclusions.apps.isEmpty()) p.remove(EXCLUSION_APPS) else p[EXCLUSION_APPS] = settings.exclusions.apps
        if (settings.exclusions.keys.isEmpty()) p.remove(EXCLUSION_KEYS) else p[EXCLUSION_KEYS] = settings.exclusions.keys
    }

    /** Whether [settings] uses the NAS account stored in [p]; read before [write] overwrites it. */
    private fun sameAccount(p: Preferences, settings: NasSettings): Boolean =
        p[ADDRESSES].orEmpty().lines().mapNotNull(NasAddress::parse).toSet() == settings.addresses.toSet() &&
            p[USERNAME].orEmpty() == settings.username.trim()

    /** Changes the settings in one step, so a change made meanwhile (e.g. restored settings) is never undone. */
    suspend fun update(transform: (NasSettings) -> NasSettings) {
        store.edit { p -> write(p, transform(toSettings(p))) }
    }

    /**
     * Takes over the [groups] of [saved] in one step, also language and daily update check, unless the settings were
     * saved or restored after [expectedGeneration] ([SettingsConflictException]; nothing changes). Password and host key
     * go in the same step when the NAS account changes; see [ConfigRestore.apply]. A new language is kept as pending
     * until [replayPendingLanguage] stored it, so it is not lost when the app stops in between. Runtime data (backup
     * results, restore choices, installation ID, risk consent) is not touched.
     */
    suspend fun applyConfig(saved: ConfigSnapshot, groups: Set<ConfigGroup>, expectedGeneration: Long): NasSettings {
        lateinit var applied: NasSettings
        store.edit { p ->
            nextGeneration(p, expectedGeneration)
            val before = toSettings(p)
            applied = ConfigRestore.apply(before, saved, groups)
            write(p, applied)
            // Folder grants this phone no longer uses: released after this step; see [pendingGrantReleases].
            val dropped = before.folders.map { it.treeUri } - applied.folders.map { it.treeUri }.toSet()
            if (dropped.isNotEmpty()) p[PENDING_GRANT_RELEASES] = p[PENDING_GRANT_RELEASES].orEmpty() + dropped
            if (ConfigGroup.LANGUAGE in groups) p[PENDING_LANGUAGE] = saved.language.tag
            if (ConfigGroup.UPDATES in groups) p[UPDATE_AUTO_CHECK] = saved.dailyUpdateCheck
        }
        return applied
    }

    /**
     * Folder access grants that may be unused: of folders replaced by restored settings, and newly taken ones until the
     * settings are saved ([markGrant]). Given back by [FolderGrants.releaseUnused] when no stored settings or open form
     * use them; kept here until then, so a stop in between does not leave them active.
     */
    suspend fun pendingGrantReleases(): Set<String> = store.data.first()[PENDING_GRANT_RELEASES].orEmpty()

    /** Records [treeUri] before its grant is taken; see [pendingGrantReleases]. */
    suspend fun markGrant(treeUri: String) {
        store.edit { it[PENDING_GRANT_RELEASES] = it[PENDING_GRANT_RELEASES].orEmpty() + treeUri }
    }

    suspend fun forgetGrantReleases(treeUris: Set<String>) {
        if (treeUris.isEmpty()) return
        store.edit { p ->
            val left = p[PENDING_GRANT_RELEASES].orEmpty() - treeUris
            if (left.isEmpty()) p.remove(PENDING_GRANT_RELEASES) else p[PENDING_GRANT_RELEASES] = left
        }
    }

    /** The user's choice to check once a day for a new app version; see [io.github.dewitweb.nasbackup.app.update.UpdatePrefs]. */
    suspend fun dailyUpdateCheck(): Boolean = store.data.first()[UPDATE_AUTO_CHECK] ?: true

    /** This phone's screen capture choice is not part of portable settings. */
    val blockScreenCapture: Flow<Boolean> = store.data.map { it[BLOCK_SCREEN_CAPTURE] ?: true }

    suspend fun setBlockScreenCapture(block: Boolean) {
        store.edit { it[BLOCK_SCREEN_CAPTURE] = block }
    }

    /** A restored language not stored yet in the language file ([LanguageStore]); null when none. */
    suspend fun pendingLanguage(): AppLanguage? = store.data.first()[PENDING_LANGUAGE]?.let { tag -> AppLanguage.entries.firstOrNull { it.tag == tag } }

    /**
     * Stores a pending restored language with [save] (in the language file) and then forgets it; returns it, or null when
     * none was pending. When [save] fails it stays pending and this fails with an [IOException], so it is tried again
     * at the next start instead of silently falling back to the old language.
     */
    suspend fun replayPendingLanguage(save: (AppLanguage) -> Boolean): AppLanguage? {
        val tag = store.data.first()[PENDING_LANGUAGE] ?: return null
        val language = AppLanguage.entries.firstOrNull { it.tag == tag }
        if (language == null) {
            store.edit { if (it[PENDING_LANGUAGE] == tag) it.remove(PENDING_LANGUAGE) }
            throw IOException("Unknown restored language $tag")
        }
        if (!save(language)) throw IOException("Cannot store the restored language")
        store.edit { if (it[PENDING_LANGUAGE] == tag) it.remove(PENDING_LANGUAGE) }
        return language
    }

    /** True once the user chose to delete from the phone without "Media beheren" access. */
    val manageMediaDeclined: Flow<Boolean> = store.data.map { it[MANAGE_MEDIA_DECLINED] ?: false }

    suspend fun setManageMediaDeclined(declined: Boolean) {
        store.edit { it[MANAGE_MEDIA_DECLINED] = declined }
    }

    /** Finish time (epoch millis) of the restore result the user dismissed; [Long.MIN_VALUE] when none. */
    val restoreResultDismissedAt: Flow<Long> = store.data.map { it[RESTORE_RESULT_DISMISSED_AT] ?: Long.MIN_VALUE }

    suspend fun setRestoreResultDismissedAt(finishedAt: Long) {
        store.edit { it[RESTORE_RESULT_DISMISSED_AT] = finishedAt }
    }

    /** Result of the last database backups; see [io.github.dewitweb.nasbackup.app.dbbackup.DbBackupService]. */
    val dbBackupStatus: Flow<DbBackupStatus> = store.data.map {
        DbBackupStatus(it[DB_BACKUP_LAST_SUCCESS], it[DB_BACKUP_LAST_FAILURE], it[DB_BACKUP_LAST_ERROR])
    }

    suspend fun recordDbBackupSuccess(at: Long) {
        store.edit {
            it[DB_BACKUP_LAST_SUCCESS] = at
            it.remove(DB_BACKUP_LAST_FAILURE)
            it.remove(DB_BACKUP_LAST_ERROR)
        }
    }

    suspend fun recordDbBackupFailure(at: Long, error: String) {
        store.edit {
            it[DB_BACKUP_LAST_FAILURE] = at
            it[DB_BACKUP_LAST_ERROR] = error
        }
    }

    /** Result of the last settings backups, kept apart from [dbBackupStatus]: saving settings alone is no database backup. */
    val configBackupStatus: Flow<DbBackupStatus> = store.data.map {
        DbBackupStatus(it[CONFIG_BACKUP_LAST_SUCCESS], it[CONFIG_BACKUP_LAST_FAILURE], it[CONFIG_BACKUP_LAST_ERROR])
    }

    suspend fun recordConfigBackupSuccess(at: Long) {
        store.edit {
            it[CONFIG_BACKUP_LAST_SUCCESS] = at
            it.remove(CONFIG_BACKUP_LAST_FAILURE)
            it.remove(CONFIG_BACKUP_LAST_ERROR)
        }
    }

    suspend fun recordConfigBackupFailure(at: Long, error: String) {
        store.edit {
            it[CONFIG_BACKUP_LAST_FAILURE] = at
            it[CONFIG_BACKUP_LAST_ERROR] = error
        }
    }

    /**
     * NASes (see [io.github.dewitweb.nasbackup.app.dbbackup.NasIdentity]) for which the user chose whether to restore a
     * database backup, or that had none. Kept here, not in the database, so an imported database cannot change it.
     */
    val restoreDecided: Flow<Set<String>> = store.data.map { it[RESTORE_DECIDED].orEmpty() }

    suspend fun addRestoreDecided(nas: String) {
        store.edit { it[RESTORE_DECIDED] = it[RESTORE_DECIDED].orEmpty() + nas }
    }

    /**
     * True once the user accepted the risk warning of version [RISK_CONSENT_VERSION] (or newer). Nothing is stored before
     * that, so existing installations ask once too. Declining stores nothing.
     */
    val riskAccepted: Flow<Boolean> = store.data.map { (it[RISK_ACCEPTED_VERSION] ?: 0) >= RISK_CONSENT_VERSION }

    suspend fun acceptRisk() {
        store.edit { it[RISK_ACCEPTED_VERSION] = RISK_CONSENT_VERSION }
    }

    /**
     * Random ID of this app installation (32 hex characters), made on first use. Marks the database backups this
     * installation made. App data is never backed up or transferred (see the manifest), so a new phone gets a new one.
     */
    suspend fun installId(): String {
        store.data.first()[INSTALL_ID]?.let { return it }
        val fresh = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        var id = fresh
        store.edit { id = it[INSTALL_ID] ?: fresh.also { new -> it[INSTALL_ID] = new } }
        return id
    }

    private fun toSettings(p: Preferences): NasSettings {
        val defaults = NasSettings()
        val decrypted = p[PASSWORD]?.let { runCatching { cipher.decrypt(it) } }
        return NasSettings(
            addresses = p[ADDRESSES].orEmpty().lines().mapNotNull(NasAddress::parse),
            username = p[USERNAME].orEmpty(),
            password = decrypted?.getOrNull().orEmpty(),
            passwordUnreadable = decrypted?.isFailure == true,
            hostKeyFingerprint = p[HOST_KEY],
            photoBaseDir = p[PHOTO_DIR] ?: defaults.photoBaseDir,
            photoFolderPerApp = p[PHOTO_FOLDER_PER_APP] ?: defaults.photoFolderPerApp,
            folderBaseDir = p[FOLDER_DIR] ?: defaults.folderBaseDir,
            wifiOnly = p[WIFI_ONLY] ?: defaults.wifiOnly,
            chargingOnly = p[CHARGING_ONLY] ?: defaults.chargingOnly,
            includeVideos = p[INCLUDE_VIDEOS] ?: defaults.includeVideos,
            dbBackupEnabled = p[DB_BACKUP_ENABLED] ?: defaults.dbBackupEnabled,
            configBackupEnabled = p[CONFIG_BACKUP_ENABLED] ?: defaults.configBackupEnabled,
            nasContinuous = p[NAS_CONTINUOUS] ?: defaults.nasContinuous,
            phoneByFolder = p[PHONE_BY_FOLDER] ?: defaults.phoneByFolder,
            folderSortDescending = p[FOLDER_SORT_DESCENDING] ?: defaults.folderSortDescending,
            phoneSwipeDelete = PhoneDeleteMode.entries.firstOrNull { it.name == p[PHONE_SWIPE_DELETE] } ?: defaults.phoneSwipeDelete,
            folders = p[FOLDERS].orEmpty().lines().mapNotNull { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab == line.lastIndex) null else BackupFolder(treeUri = line.substring(tab + 1), name = line.substring(0, tab))
            },
            pendingFolders = p[PENDING_FOLDERS].orEmpty().lines().filter { it.isNotEmpty() },
            exclusions = MediaExclusions(
                folders = p[EXCLUSION_FOLDERS].orEmpty(),
                apps = p[EXCLUSION_APPS].orEmpty(),
                keys = p[EXCLUSION_KEYS].orEmpty(),
            ),
        )
    }

    private companion object {
        val ADDRESSES = stringPreferencesKey("addresses")
        val USERNAME = stringPreferencesKey("username")
        val PASSWORD = stringPreferencesKey("password_encrypted")
        val HOST_KEY = stringPreferencesKey("host_key_fingerprint")
        val PHOTO_DIR = stringPreferencesKey("photo_base_dir")
        val PHOTO_FOLDER_PER_APP = booleanPreferencesKey("photo_folder_per_app")
        val FOLDER_DIR = stringPreferencesKey("folder_base_dir")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only")
        val CHARGING_ONLY = booleanPreferencesKey("charging_only")
        val INCLUDE_VIDEOS = booleanPreferencesKey("include_videos")
        val NAS_CONTINUOUS = booleanPreferencesKey("nas_continuous")
        val PHONE_BY_FOLDER = booleanPreferencesKey("phone_by_folder")
        val FOLDER_SORT_DESCENDING = booleanPreferencesKey("folder_sort_descending")
        val PHONE_SWIPE_DELETE = stringPreferencesKey("phone_swipe_delete")
        val FOLDERS = stringPreferencesKey("folders")
        val MANAGE_MEDIA_DECLINED = booleanPreferencesKey("manage_media_declined")
        val RESTORE_RESULT_DISMISSED_AT = longPreferencesKey("restore_result_dismissed_at")
        val DB_BACKUP_ENABLED = booleanPreferencesKey("db_backup_enabled")
        val DB_BACKUP_LAST_SUCCESS = longPreferencesKey("db_backup_last_success")
        val DB_BACKUP_LAST_FAILURE = longPreferencesKey("db_backup_last_failure")
        val DB_BACKUP_LAST_ERROR = stringPreferencesKey("db_backup_last_error")
        val RESTORE_DECIDED = stringSetPreferencesKey("db_restore_decided")
        val INSTALL_ID = stringPreferencesKey("install_id")
        val RISK_ACCEPTED_VERSION = intPreferencesKey("risk_accepted_version")
        val CONFIG_BACKUP_ENABLED = booleanPreferencesKey("config_backup_enabled")
        val CONFIG_BACKUP_LAST_SUCCESS = longPreferencesKey("config_backup_last_success")
        val CONFIG_BACKUP_LAST_FAILURE = longPreferencesKey("config_backup_last_failure")
        val CONFIG_BACKUP_LAST_ERROR = stringPreferencesKey("config_backup_last_error")
        val PENDING_FOLDERS = stringPreferencesKey("pending_folders")
        val EXCLUSION_FOLDERS = stringSetPreferencesKey("exclusion_folders")
        val EXCLUSION_APPS = stringSetPreferencesKey("exclusion_apps")
        val EXCLUSION_KEYS = stringSetPreferencesKey("exclusion_keys")
        val PENDING_LANGUAGE = stringPreferencesKey("pending_language")
        val PENDING_GRANT_RELEASES = stringSetPreferencesKey("pending_grant_releases")
        val GENERATION = longPreferencesKey("settings_generation")
        val BLOCK_SCREEN_CAPTURE = booleanPreferencesKey("block_screen_capture")

        /** Owned by [io.github.dewitweb.nasbackup.app.update.UpdatePrefs] in the same store; written here only by [applyConfig]. */
        val UPDATE_AUTO_CHECK = UpdatePrefs.AUTO_CHECK
    }
}

/** [settings] as stored with [generation]; see [SettingsRepository.versioned]. */
data class VersionedSettings(val settings: NasSettings, val generation: Long)

/** The settings were saved or restored after they were read; nothing was stored. */
class SettingsConflictException : IOException("The settings were changed meanwhile")

/** Times are epoch millis; [lastFailureAt] and [lastError] are cleared by the next successful database backup. */
data class DbBackupStatus(val lastSuccessAt: Long? = null, val lastFailureAt: Long? = null, val lastError: String? = null)
