// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.core.content.IntentCompat
import io.github.dewitweb.nasbackup.app.NasBackupApp
import java.io.File

/** What the update flow needs from Android; replaced in tests. */
interface UpdatePlatform {
    fun installed(): InstalledFacts

    fun archive(apk: File): ApkFacts?

    /** Whether the user allowed this app to install apps ("install unknown apps"). */
    fun canRequestInstalls(): Boolean

    /** Starts a user-confirmed install of [apk]; [onSession] gets the session id before it is committed. */
    fun commit(apk: File, onSession: (Int) -> Unit): Int

    /** Ids of this app's install sessions that Android still has; throws when Android cannot be asked. */
    fun ownedSessions(): Set<Int>

    fun abandon(sessionId: Int)
}

/** Settings of the PackageInstaller session; split off so the version checks are testable. */
object InstallSessionConfig {
    /** `setRequireUserAction` exists from Android 12 (API 31); on Android 11 every install by this app asks the user anyway. */
    fun requireUserAction(sdk: Int): Boolean = sdk >= Build.VERSION_CODES.S

    /** The installer fills in the result, so the PendingIntent must be mutable; it is explicit (named receiver), as API 34 requires. */
    fun pendingIntentFlags(sdk: Int): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or (if (sdk >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)

    fun params(packageName: String, size: Long, sdk: Int = Build.VERSION.SDK_INT): PackageInstaller.SessionParams =
        PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(packageName)
            setSize(size)
            setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER)
            if (requireUserAction(sdk) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
            if (sdk >= Build.VERSION_CODES.TIRAMISU && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
            }
        }

    fun statusIntent(context: Context, sessionId: Int): PendingIntent = PendingIntent.getBroadcast(
        context,
        sessionId,
        Intent(context, UpdateInstallReceiver::class.java).setAction(UpdateInstallReceiver.ACTION).setPackage(context.packageName),
        pendingIntentFlags(Build.VERSION.SDK_INT),
    )
}

class AndroidUpdatePlatform(private val context: Context) : UpdatePlatform {
    private val facts = AndroidPackageFacts(context)
    private val installer get() = context.packageManager.packageInstaller

    override fun installed() = facts.installed()

    override fun archive(apk: File) = facts.archive(apk)

    override fun canRequestInstalls() = context.packageManager.canRequestPackageInstalls()

    override fun commit(apk: File, onSession: (Int) -> Unit): Int {
        val size = apk.length()
        val id = installer.createSession(InstallSessionConfig.params(context.packageName, size))
        try {
            onSession(id)
            installer.openSession(id).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("base.apk", 0, size).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                session.commit(InstallSessionConfig.statusIntent(context, id).intentSender)
            }
            return id
        } catch (e: Exception) {
            abandon(id)
            throw e
        }
    }

    override fun ownedSessions(): Set<Int> = installer.mySessions.mapTo(HashSet()) { it.sessionId }

    override fun abandon(sessionId: Int) {
        try {
            installer.abandonSession(sessionId)
        } catch (e: SecurityException) {
            // The session is already finished or gone.
            Log.i(TAG, "Session $sessionId cannot be abandoned: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        const val TAG = "NasBackupUpdate"
    }
}

/** Result of an install session, sent by Android through the explicit PendingIntent; not exported. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, UpdateHold.NO_SESSION)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val confirm = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            null
        }
        (context.applicationContext as NasBackupApp).container.updates.onInstallStatus(sessionId, status, confirm)
    }

    companion object {
        const val ACTION = "io.github.dewitweb.nasbackup.UPDATE_INSTALL_STATUS"

        /** [UpdateProblem] for a final failure status, null for success. */
        fun problemOf(status: Int): UpdateProblem? = when (status) {
            PackageInstaller.STATUS_SUCCESS -> null
            PackageInstaller.STATUS_FAILURE_ABORTED -> UpdateProblem.INSTALL_ABORTED
            PackageInstaller.STATUS_FAILURE_BLOCKED, PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
            -> UpdateProblem.INSTALL_BLOCKED
            PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateProblem.INSTALL_STORAGE
            else -> UpdateProblem.INSTALL_FAILED
        }
    }
}
