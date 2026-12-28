// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.io.File
import java.security.MessageDigest

/** What an APK says about itself; [signers] are SHA-256 hex fingerprints of its current signing certificates. */
data class ApkFacts(val packageName: String, val versionCode: Long, val minSdk: Int, val signers: Set<String>)

/** The installed app and the phone. */
data class InstalledFacts(val packageName: String, val versionCode: Long, val signers: Set<String>, val sdk: Int, val debugBuild: Boolean)

/**
 * Checks a downloaded APK before it is offered to Android: same package, exactly the announced version, newer than the
 * installed one, runs on this phone, and signed with exactly the same certificate(s) as the installed app. Android
 * checks the signature again when installing; this check only gives a clear reason earlier. A test (debug) build and
 * a release build have different certificates: Android cannot update one with the other, and the app never removes
 * itself to work around that.
 */
object ApkChecks {
    fun verify(apk: ApkFacts?, expectedCode: Long, installed: InstalledFacts): UpdateProblem? = when {
        apk == null -> UpdateProblem.UNREADABLE_APK
        apk.packageName != installed.packageName -> UpdateProblem.WRONG_PACKAGE
        apk.versionCode != expectedCode -> UpdateProblem.VERSION_MISMATCH
        apk.versionCode <= installed.versionCode -> UpdateProblem.NOT_NEWER
        apk.minSdk > installed.sdk -> UpdateProblem.INCOMPATIBLE
        apk.signers.isEmpty() || installed.signers.isEmpty() || apk.signers != installed.signers -> UpdateProblem.SIGNER_MISMATCH
        else -> null
    }
}

/** Reads [ApkFacts] and [InstalledFacts] through the PackageManager; Android verifies the APK signature while reading it. */
class AndroidPackageFacts(private val context: Context) {
    private val pm: PackageManager get() = context.packageManager

    fun installed(): InstalledFacts {
        val info = packageInfo { flags -> pm.getPackageInfo(context.packageName, flags) }
            ?: error("The installed app cannot be read")
        return InstalledFacts(
            packageName = context.packageName,
            versionCode = info.longVersionCode,
            signers = signers(info),
            sdk = Build.VERSION.SDK_INT,
            debugBuild = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        )
    }

    fun archive(apk: File): ApkFacts? {
        val info = packageInfo { flags -> pm.getPackageArchiveInfo(apk.path, flags) } ?: return null
        val app = info.applicationInfo ?: return null
        return ApkFacts(info.packageName, info.longVersionCode, app.minSdkVersion, signers(info))
    }

    private fun packageInfo(read: (Int) -> PackageInfo?): PackageInfo? = read(PackageManager.GET_SIGNING_CERTIFICATES)

    private fun signers(info: PackageInfo): Set<String> =
        info.signingInfo?.apkContentsSigners.orEmpty().mapTo(HashSet(), ::fingerprint)

    private fun fingerprint(signature: Signature): String =
        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
}
