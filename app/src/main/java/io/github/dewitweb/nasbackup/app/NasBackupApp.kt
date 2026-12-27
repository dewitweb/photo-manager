// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import io.github.dewitweb.nasbackup.app.backup.BackupNotifications
import io.github.dewitweb.nasbackup.app.gallery.LocalThumbnailFetcher
import io.github.dewitweb.nasbackup.app.gallery.NasImageFetcher
import io.github.dewitweb.nasbackup.app.gallery.NasThumbnailFetcher

class NasBackupApp : Application(), SingletonImageLoader.Factory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        CryptoProviders.install()
        container = AppContainer(this)
        container.cleanupShares()
        BackupNotifications.createChannels(this)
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
