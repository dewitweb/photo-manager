// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** Checks of the downloaded APK and the settings of the Android install session. */
@RunWith(AndroidJUnit4::class)
class UpdateInstallTest {
    private val installed = InstalledFacts("io.github.dewitweb.nasbackup", 1, setOf("release-cert"), sdk = 30, debugBuild = false)
    private val good = ApkFacts("io.github.dewitweb.nasbackup", 2, minSdk = 30, signers = setOf("release-cert"))

    @Test
    fun `only the same app, the announced newer version, a compatible SDK and the same signing key pass`() {
        assertNull(ApkChecks.verify(good, 2, installed))
        assertEquals(UpdateProblem.UNREADABLE_APK, ApkChecks.verify(null, 2, installed))
        assertEquals(UpdateProblem.WRONG_PACKAGE, ApkChecks.verify(good.copy(packageName = "evil.app"), 2, installed))
        assertEquals(UpdateProblem.VERSION_MISMATCH, ApkChecks.verify(good.copy(versionCode = 3), 2, installed))
        assertEquals(UpdateProblem.NOT_NEWER, ApkChecks.verify(good.copy(versionCode = 1), 1, installed))
        assertEquals(UpdateProblem.INCOMPATIBLE, ApkChecks.verify(good.copy(minSdk = 31), 2, installed))
        assertEquals(UpdateProblem.SIGNER_MISMATCH, ApkChecks.verify(good.copy(signers = setOf("debug-cert")), 2, installed))
        assertEquals(UpdateProblem.SIGNER_MISMATCH, ApkChecks.verify(good.copy(signers = setOf("release-cert", "other")), 2, installed))
        assertEquals(UpdateProblem.SIGNER_MISMATCH, ApkChecks.verify(good.copy(signers = emptySet()), 2, installed.copy(signers = emptySet())))
    }

    @Test
    fun `user action is required from Android 12 and the status intent is mutable there`() {
        assertFalse(InstallSessionConfig.requireUserAction(Build.VERSION_CODES.R))
        assertTrue(InstallSessionConfig.requireUserAction(Build.VERSION_CODES.S))
        assertEquals(PendingIntent.FLAG_UPDATE_CURRENT, InstallSessionConfig.pendingIntentFlags(Build.VERSION_CODES.R))
        assertEquals(PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE, InstallSessionConfig.pendingIntentFlags(Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
    }

    private fun intField(params: PackageInstaller.SessionParams, name: String) =
        PackageInstaller.SessionParams::class.java.getField(name).getInt(params)

    @Test
    fun `the session is a full install for this app that asks the user, without the Android 12 call on Android 11`() {
        val params = InstallSessionConfig.params("io.github.dewitweb.nasbackup", 1234, Build.VERSION_CODES.VANILLA_ICE_CREAM)
        assertEquals(PackageInstaller.SessionParams.MODE_FULL_INSTALL, intField(params, "mode"))
        assertEquals(PackageManager.INSTALL_REASON_USER, intField(params, "installReason"))
        assertEquals(PackageInstaller.SessionParams.USER_ACTION_REQUIRED, intField(params, "requireUserAction"))
        assertEquals(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE, intField(params, "packageSource"))
        assertEquals("io.github.dewitweb.nasbackup", PackageInstaller.SessionParams::class.java.getField("appPackageName").get(params))

        val old = InstallSessionConfig.params("io.github.dewitweb.nasbackup", 1234, Build.VERSION_CODES.R)
        assertEquals(PackageInstaller.SessionParams.USER_ACTION_UNSPECIFIED, intField(old, "requireUserAction"))
    }

    @Test
    fun `the install result goes only to the app's own receiver`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pending = shadowOf(InstallSessionConfig.statusIntent(context, 5))
        assertTrue(pending.isBroadcast)
        assertEquals(UpdateInstallReceiver::class.java.name, pending.savedIntent.component?.className)
        assertEquals(context.packageName, pending.savedIntent.`package`)
        assertEquals(UpdateInstallReceiver.ACTION, pending.savedIntent.action)
        assertTrue(pending.flags and PendingIntent.FLAG_MUTABLE != 0)
        val receiver = context.packageManager.getReceiverInfo(
            android.content.ComponentName(context, UpdateInstallReceiver::class.java), PackageManager.ComponentInfoFlags.of(0),
        )
        assertFalse(receiver.exported)
    }

    @Test
    fun `install statuses map to precise problems`() {
        assertNull(UpdateInstallReceiver.problemOf(PackageInstaller.STATUS_SUCCESS))
        assertEquals(UpdateProblem.INSTALL_ABORTED, UpdateInstallReceiver.problemOf(PackageInstaller.STATUS_FAILURE_ABORTED))
        assertEquals(UpdateProblem.INSTALL_BLOCKED, UpdateInstallReceiver.problemOf(PackageInstaller.STATUS_FAILURE_CONFLICT))
        assertEquals(UpdateProblem.INSTALL_STORAGE, UpdateInstallReceiver.problemOf(PackageInstaller.STATUS_FAILURE_STORAGE))
        assertEquals(UpdateProblem.INSTALL_FAILED, UpdateInstallReceiver.problemOf(PackageInstaller.STATUS_FAILURE))
    }
}
