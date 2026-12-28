// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.app.Application
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import io.github.dewitweb.nasbackup.app.backup.BackupNotifications
import io.github.dewitweb.nasbackup.app.gallery.LocalThumbnailFetcher
import io.github.dewitweb.nasbackup.app.gallery.NasImageFetcher
import io.github.dewitweb.nasbackup.app.gallery.NasThumbnailFetcher
import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.LanguageStore

class NasBackupApp : Application(), SingletonImageLoader.Factory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        CryptoProviders.install()
        created = true
        // Dates and numbers follow the app language too.
        LocaleList.setDefault(LocaleList(appLanguage.locale))
        container = AppContainer(this)
        container.cleanupShares()
        container.replayPendingLanguage()
        container.releaseUnusedGrants()
        BackupNotifications.createChannels(this)
    }

    @Volatile
    private var created = false

    @Volatile
    private var localized: Resources? = null

    /** The language chosen in the settings. SharedPreferences keeps it in memory after the first read. */
    val appLanguage: AppLanguage get() = LanguageStore.load(this)

    /** Saves [newLanguage] and uses it from now on; screens that are open must be recreated by the caller. */
    fun setAppLanguage(newLanguage: AppLanguage) {
        LanguageStore.save(this, newLanguage)
        LocaleList.setDefault(LocaleList(newLanguage.locale))
        BackupNotifications.createChannels(this)
    }

    /** Like [setAppLanguage], but written to disk before it returns (blocking: call off the main thread); false when that failed. */
    fun commitAppLanguage(newLanguage: AppLanguage): Boolean {
        if (!LanguageStore.commit(this, newLanguage)) return false
        LocaleList.setDefault(LocaleList(newLanguage.locale))
        BackupNotifications.createChannels(this)
        return true
    }

    /**
     * Texts made with the application context (background work, notifications) use the app language, not the phone's.
     * Screens get the same language in [MainActivity.attachBaseContext].
     */
    override fun getResources(): Resources {
        // Before onCreate the platform may still update the returned resources in place; give it the plain ones.
        val base = baseContext?.takeIf { created } ?: return super.getResources()
        val current = appLanguage
        // Checked on each call: a new language, or a configuration update that replaced the language, makes new resources.
        localized?.let { if (it.configuration.locales[0] == current.locale) return it }
        return base.createConfigurationContext(current.configuration()).resources.also { localized = it }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        localized = null
        // A change of the phone's language resets the default locale; dates and numbers follow the app language.
        LocaleList.setDefault(LocaleList(appLanguage.locale))
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(LocalThumbnailFetcher.Factory(contentResolver))
                add(NasThumbnailFetcher.Factory(container.nasSessions, container.thumbnailCache))
                add(NasImageFetcher.Factory(container.nasImages))
            }
            .build()
}
