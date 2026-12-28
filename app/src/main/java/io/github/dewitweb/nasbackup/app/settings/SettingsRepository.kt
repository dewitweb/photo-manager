// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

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

    suspend fun save(settings: NasSettings) {
        store.edit { p ->
            p[ADDRESSES] = settings.addresses.joinToString("\n")
            p[USERNAME] = settings.username.trim()
            if (settings.password.isEmpty()) p.remove(PASSWORD) else p[PASSWORD] = cipher.encrypt(settings.password)
            settings.hostKeyFingerprint?.let { p[HOST_KEY] = it } ?: p.remove(HOST_KEY)
            p[PHOTO_DIR] = settings.photoBaseDir.trim()
            p[PHOTO_FOLDER_PER_APP] = settings.photoFolderPerApp
            p[FOLDER_DIR] = settings.folderBaseDir.trim()
            p[WIFI_ONLY] = settings.wifiOnly
            p[CHARGING_ONLY] = settings.chargingOnly
            p[INCLUDE_VIDEOS] = settings.includeVideos
            p[NAS_CONTINUOUS] = settings.nasContinuous
            p[PHONE_BY_FOLDER] = settings.phoneByFolder
            p[FOLDER_SORT_DESCENDING] = settings.folderSortDescending
            p[PHONE_SWIPE_DELETE] = settings.phoneSwipeDelete.name
            p[FOLDERS] = settings.folders.joinToString("\n") { "${it.name.replace('\t', ' ').replace('\n', ' ')}\t${it.treeUri}" }
        }
    }

    suspend fun update(transform: (NasSettings) -> NasSettings) = save(transform(current()))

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

    private fun toSettings(p: Preferences): NasSettings {
        val defaults = NasSettings()
        return NasSettings(
            addresses = p[ADDRESSES].orEmpty().lines().mapNotNull(NasAddress::parse),
            username = p[USERNAME].orEmpty(),
            password = p[PASSWORD]?.let { runCatching { cipher.decrypt(it) }.getOrNull() }.orEmpty(),
            hostKeyFingerprint = p[HOST_KEY],
            photoBaseDir = p[PHOTO_DIR] ?: defaults.photoBaseDir,
            photoFolderPerApp = p[PHOTO_FOLDER_PER_APP] ?: defaults.photoFolderPerApp,
            folderBaseDir = p[FOLDER_DIR] ?: defaults.folderBaseDir,
            wifiOnly = p[WIFI_ONLY] ?: defaults.wifiOnly,
            chargingOnly = p[CHARGING_ONLY] ?: defaults.chargingOnly,
            includeVideos = p[INCLUDE_VIDEOS] ?: defaults.includeVideos,
            nasContinuous = p[NAS_CONTINUOUS] ?: defaults.nasContinuous,
            phoneByFolder = p[PHONE_BY_FOLDER] ?: defaults.phoneByFolder,
            folderSortDescending = p[FOLDER_SORT_DESCENDING] ?: defaults.folderSortDescending,
            phoneSwipeDelete = PhoneDeleteMode.entries.firstOrNull { it.name == p[PHONE_SWIPE_DELETE] } ?: defaults.phoneSwipeDelete,
            folders = p[FOLDERS].orEmpty().lines().mapNotNull { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab == line.lastIndex) null else BackupFolder(treeUri = line.substring(tab + 1), name = line.substring(0, tab))
            },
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
    }
}
