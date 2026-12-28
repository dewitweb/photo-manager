// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** The last update check, kept so the offer survives a restart. */
data class StoredUpdate(
    val autoCheck: Boolean = true,
    val lastCheckAt: Long? = null,
    /** Why the last check failed; null after a successful one. */
    val lastProblem: UpdateProblem? = null,
    /** The latest valid release seen, also when it is not newer. */
    val latest: ReleaseInfo? = null,
    /** The user chose "later" for this version code: no popup again for it (still in the settings). */
    val dismissedCode: Long = 0,
    /** A notification was shown for this version code. */
    val notifiedCode: Long = 0,
)

/** Update state in the app's settings DataStore. */
class UpdatePrefs(private val store: DataStore<Preferences>) {
    val state: Flow<StoredUpdate> = store.data.map(::read)

    suspend fun current(): StoredUpdate = state.first()

    suspend fun setAutoCheck(enabled: Boolean) {
        store.edit { it[AUTO_CHECK] = enabled }
    }

    suspend fun recordCheck(at: Long, result: CheckResult) {
        store.edit { p ->
            p[LAST_CHECK_AT] = at
            when (result) {
                is CheckResult.Available -> write(p, result.release)
                is CheckResult.UpToDate -> write(p, result.latest)
                is CheckResult.Failed -> {
                    p[LAST_PROBLEM] = result.problem.name
                    // The release is gone (or became a draft/pre-release): do not offer it any more.
                    if (result.problem == UpdateProblem.NO_RELEASE) p.remove(CODE)
                }
            }
        }
    }

    suspend fun dismiss(code: Long) {
        store.edit { it[DISMISSED] = code }
    }

    suspend fun markNotified(code: Long) {
        store.edit { it[NOTIFIED] = code }
    }

    private fun write(p: androidx.datastore.preferences.core.MutablePreferences, r: ReleaseInfo) {
        p.remove(LAST_PROBLEM)
        p[CODE] = r.versionCode
        p[NAME] = r.versionName
        p[TAG] = r.tag
        p[RELEASE_URL] = r.releaseUrl
        p[ASSET_URL] = r.assetUrl
        p[ASSET_SIZE] = r.assetSize
        if (r.sha256 == null) p.remove(SHA256) else p[SHA256] = r.sha256
    }

    private fun read(p: Preferences): StoredUpdate {
        val code = p[CODE]
        val latest = if (code == null) {
            null
        } else {
            ReleaseInfo(code, p[NAME].orEmpty(), p[TAG].orEmpty(), p[RELEASE_URL].orEmpty(), p[ASSET_URL].orEmpty(), p[ASSET_SIZE] ?: 0, p[SHA256])
        }
        return StoredUpdate(
            autoCheck = p[AUTO_CHECK] ?: true,
            lastCheckAt = p[LAST_CHECK_AT],
            lastProblem = UpdateProblem.entries.firstOrNull { it.name == p[LAST_PROBLEM] },
            latest = latest,
            dismissedCode = p[DISMISSED] ?: 0,
            notifiedCode = p[NOTIFIED] ?: 0,
        )
    }

    internal companion object {
        /** Also restored by [io.github.dewitweb.nasbackup.app.settings.SettingsRepository.applyConfig]. */
        val AUTO_CHECK = booleanPreferencesKey("update_auto_check")
        val LAST_CHECK_AT = longPreferencesKey("update_last_check_at")
        val LAST_PROBLEM = stringPreferencesKey("update_last_problem")
        val CODE = longPreferencesKey("update_latest_code")
        val NAME = stringPreferencesKey("update_latest_name")
        val TAG = stringPreferencesKey("update_latest_tag")
        val RELEASE_URL = stringPreferencesKey("update_latest_release_url")
        val ASSET_URL = stringPreferencesKey("update_latest_asset_url")
        val ASSET_SIZE = longPreferencesKey("update_latest_asset_size")
        val SHA256 = stringPreferencesKey("update_latest_sha256")
        val DISMISSED = longPreferencesKey("update_dismissed_code")
        val NOTIFIED = longPreferencesKey("update_notified_code")
    }
}
