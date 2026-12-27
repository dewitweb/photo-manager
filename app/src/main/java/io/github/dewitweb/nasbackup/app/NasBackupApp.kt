package io.github.dewitweb.nasbackup.app

import android.app.Application

class NasBackupApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CryptoProviders.install()
    }
}
