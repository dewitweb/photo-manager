package io.github.dewitweb.nasbackup.app

import android.app.Application
import io.github.dewitweb.nasbackup.app.backup.BackupNotifications

class NasBackupApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        CryptoProviders.install()
        container = AppContainer(this)
        BackupNotifications.createChannels(this)
    }
}
