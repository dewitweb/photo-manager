// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.BackupFolder

/** A part of the settings that restoring saved settings takes over as a whole, or not at all. */
enum class ConfigGroup(
    /** Changes which NAS is used or where files go: never selected in advance, the user must select it. */
    val dangerous: Boolean,
) {
    CONNECTION(true),
    TARGETS(true),
    FOLDERS(true),
    BACKUP(false),
    GALLERY(false),
    LANGUAGE(false),
    UPDATES(false),
}

enum class ConfigField(val group: ConfigGroup) {
    ADDRESSES(ConfigGroup.CONNECTION),
    USERNAME(ConfigGroup.CONNECTION),
    PHOTO_BASE_DIR(ConfigGroup.TARGETS),
    PHOTO_FOLDER_PER_APP(ConfigGroup.TARGETS),
    FOLDER_BASE_DIR(ConfigGroup.TARGETS),
    SHARED_DIR(ConfigGroup.TARGETS),
    SHARE_LAYOUT(ConfigGroup.TARGETS),
    FOLDERS(ConfigGroup.FOLDERS),
    WIFI_ONLY(ConfigGroup.BACKUP),
    CHARGING_ONLY(ConfigGroup.BACKUP),
    INCLUDE_VIDEOS(ConfigGroup.BACKUP),
    DB_BACKUP_ENABLED(ConfigGroup.BACKUP),
    CONFIG_BACKUP_ENABLED(ConfigGroup.BACKUP),
    NAS_CONTINUOUS(ConfigGroup.GALLERY),
    PHONE_BY_FOLDER(ConfigGroup.GALLERY),
    FOLDER_SORT_DESCENDING(ConfigGroup.GALLERY),
    PHONE_SWIPE_DELETE(ConfigGroup.GALLERY),
    LANGUAGE(ConfigGroup.LANGUAGE),
    DAILY_UPDATE_CHECK(ConfigGroup.UPDATES),
}

/** One value that differs between this phone ([current]) and saved settings ([saved]). */
data class ConfigChange(val field: ConfigField, val current: Any, val saved: Any)

/**
 * Comparing saved settings ([ConfigSnapshot]) with this phone's and taking over the groups the user selected. Only
 * portable values change: password, host key, folder grants, risk consent and runtime data are never read from a
 * snapshot.
 */
object ConfigRestore {
    /** Folder names as a snapshot holds them: those with a folder on this phone, then those still waiting for one. */
    fun folderNames(settings: NasSettings): List<String> =
        settings.folders.map { it.name.replace('\t', ' ').replace('\n', ' ') } + settings.pendingFolders

    /** The portable settings of this phone; folders still waiting for a folder on this phone are part of them. */
    fun snapshotOf(settings: NasSettings, language: AppLanguage, dailyUpdateCheck: Boolean): ConfigSnapshot =
        ConfigSnapshot.from(settings.copy(folders = settings.folders + settings.pendingFolders.map { BackupFolder("", it) }), language, dailyUpdateCheck)

    fun changes(settings: NasSettings, language: AppLanguage, dailyUpdateCheck: Boolean, saved: ConfigSnapshot): List<ConfigChange> = listOf(
        ConfigChange(ConfigField.ADDRESSES, settings.addresses, saved.addresses),
        ConfigChange(ConfigField.USERNAME, settings.username.trim(), saved.username),
        ConfigChange(ConfigField.PHOTO_BASE_DIR, settings.photoBaseDir.trim(), saved.photoBaseDir),
        ConfigChange(ConfigField.PHOTO_FOLDER_PER_APP, settings.photoFolderPerApp, saved.photoFolderPerApp),
        ConfigChange(ConfigField.FOLDER_BASE_DIR, settings.folderBaseDir.trim(), saved.folderBaseDir),
        // Not saved in older snapshots: then no change.
        ConfigChange(ConfigField.SHARED_DIR, settings.sharedDir.trim(), saved.sharedDir ?: settings.sharedDir.trim()),
        ConfigChange(ConfigField.SHARE_LAYOUT, settings.shareLayout, saved.shareLayout ?: settings.shareLayout),
        ConfigChange(ConfigField.FOLDERS, folderNames(settings), saved.folderNames),
        ConfigChange(ConfigField.WIFI_ONLY, settings.wifiOnly, saved.wifiOnly),
        ConfigChange(ConfigField.CHARGING_ONLY, settings.chargingOnly, saved.chargingOnly),
        ConfigChange(ConfigField.INCLUDE_VIDEOS, settings.includeVideos, saved.includeVideos),
        ConfigChange(ConfigField.DB_BACKUP_ENABLED, settings.dbBackupEnabled, saved.dbBackupEnabled),
        // Not saved in older snapshots: then no change.
        ConfigChange(ConfigField.CONFIG_BACKUP_ENABLED, settings.configBackupEnabled, saved.configBackupEnabled ?: settings.configBackupEnabled),
        ConfigChange(ConfigField.NAS_CONTINUOUS, settings.nasContinuous, saved.nasContinuous),
        ConfigChange(ConfigField.PHONE_BY_FOLDER, settings.phoneByFolder, saved.phoneByFolder),
        ConfigChange(ConfigField.FOLDER_SORT_DESCENDING, settings.folderSortDescending, saved.folderSortDescending),
        ConfigChange(ConfigField.PHONE_SWIPE_DELETE, settings.phoneSwipeDelete, saved.phoneSwipeDelete),
        ConfigChange(ConfigField.LANGUAGE, language, saved.language),
        ConfigChange(ConfigField.DAILY_UPDATE_CHECK, dailyUpdateCheck, saved.dailyUpdateCheck),
    ).filter { it.current != it.saved }

    /**
     * [settings] with the [groups] of [saved] taken over; language and update check are stored by the caller.
     * Another set of addresses or another username is another NAS account: the password and the confirmed host key are
     * removed, so they are never sent to the restored NAS. Other folder names remove every folder link of this phone;
     * the names wait in [NasSettings.pendingFolders] until the user picks a folder for each.
     */
    fun apply(settings: NasSettings, saved: ConfigSnapshot, groups: Set<ConfigGroup>): NasSettings {
        var s = settings
        if (ConfigGroup.CONNECTION in groups) {
            val sameAccount = s.addresses.toSet() == saved.addresses.toSet() && s.username.trim() == saved.username
            s = s.copy(addresses = saved.addresses, username = saved.username)
            if (!sameAccount) s = s.copy(password = "", passwordUnreadable = false, hostKeyFingerprint = null)
        }
        if (ConfigGroup.TARGETS in groups) {
            s = s.copy(
                photoBaseDir = saved.photoBaseDir,
                photoFolderPerApp = saved.photoFolderPerApp,
                folderBaseDir = saved.folderBaseDir,
                sharedDir = saved.sharedDir ?: s.sharedDir,
                shareLayout = saved.shareLayout ?: s.shareLayout,
            )
        }
        if (ConfigGroup.FOLDERS in groups && folderNames(s) != saved.folderNames) {
            s = s.copy(folders = emptyList(), pendingFolders = saved.folderNames)
        }
        if (ConfigGroup.BACKUP in groups) {
            s = s.copy(
                wifiOnly = saved.wifiOnly,
                chargingOnly = saved.chargingOnly,
                includeVideos = saved.includeVideos,
                dbBackupEnabled = saved.dbBackupEnabled,
                configBackupEnabled = saved.configBackupEnabled ?: s.configBackupEnabled,
            )
        }
        if (ConfigGroup.GALLERY in groups) {
            s = s.copy(
                nasContinuous = saved.nasContinuous,
                phoneByFolder = saved.phoneByFolder,
                folderSortDescending = saved.folderSortDescending,
                phoneSwipeDelete = saved.phoneSwipeDelete,
            )
        }
        return s
    }
}
