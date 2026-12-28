// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Semaphore

/** Result of asking GitHub for the latest release. */
sealed interface CheckResult {
    data class Available(val release: ReleaseInfo) : CheckResult
    data class UpToDate(val latest: ReleaseInfo) : CheckResult
    data class Failed(val problem: UpdateProblem) : CheckResult
}

/** Reads the latest release of [UpdateSource] (bounded) and compares its version hint with [installedCode]. */
class UpdateChecker(private val fetcher: TrustedFetcher, private val installedCode: () -> Long) {
    fun check(): CheckResult {
        val json = try {
            fetcher.open(UpdateSource.LATEST_URL, UpdateSource.API_HOSTS).use { TrustedFetcher.readBounded(it.body, MAX_JSON_BYTES) }
        } catch (e: UpdateException) {
            return CheckResult.Failed(e.problem)
        }
        return when (val parsed = ReleaseParser.parse(String(json, Charsets.UTF_8))) {
            is ReleaseParse.Found ->
                if (parsed.release.versionCode > installedCode()) CheckResult.Available(parsed.release) else CheckResult.UpToDate(parsed.release)
            ReleaseParse.NotPublished -> CheckResult.Failed(UpdateProblem.NO_RELEASE)
            ReleaseParse.NoApk -> CheckResult.Failed(UpdateProblem.NO_APK)
            ReleaseParse.AmbiguousApk -> CheckResult.Failed(UpdateProblem.AMBIGUOUS_APK)
            is ReleaseParse.Malformed -> CheckResult.Failed(UpdateProblem.MALFORMED)
        }
    }

    companion object {
        const val MAX_JSON_BYTES = 1024 * 1024
    }
}

/**
 * Downloads a release APK into [dir] (the app's private no-backup storage). Only the two fixed file names below are
 * ever written or removed there. The size must be exactly the size GitHub announced and, when GitHub gave a digest,
 * the SHA-256 must match. A digest only proves the file is the one GitHub stores; authenticity is checked afterwards
 * through the APK signature ([ApkChecks]) and finally by Android itself.
 */
class ApkDownloader(private val fetcher: TrustedFetcher, private val dir: File) {
    val apk: File get() = File(dir, APK)
    private val part: File get() = File(dir, PART)

    /** Taken while [download] runs, so a cleanup from elsewhere never removes a download in progress (not reentrant). */
    private val running = Semaphore(1)

    /** Removes the download, unless a download runs now (then it is left alone and false is returned). */
    fun clear(): Boolean {
        if (!running.tryAcquire()) return false
        try {
            deleteFiles()
        } finally {
            running.release()
        }
        return true
    }

    private fun deleteFiles() {
        part.delete()
        apk.delete()
    }

    fun download(release: ReleaseInfo, progress: (Long, Long) -> Unit = { _, _ -> }, checkCancelled: () -> Unit = {}): File {
        running.acquire()
        try {
            return downloadLocked(release, progress, checkCancelled)
        } finally {
            running.release()
        }
    }

    private fun downloadLocked(release: ReleaseInfo, progress: (Long, Long) -> Unit, checkCancelled: () -> Unit): File {
        if (!release.assetUrl.startsWith(UpdateSource.DOWNLOAD_PREFIX)) throw UpdateException(UpdateProblem.UNTRUSTED_REDIRECT)
        if (release.assetSize !in 1..ReleaseParser.MAX_APK_BYTES) throw UpdateException(UpdateProblem.TOO_LARGE)
        deleteFiles()
        if (!dir.isDirectory && !dir.mkdirs()) throw UpdateException(UpdateProblem.STORAGE)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            fetcher.open(release.assetUrl, UpdateSource.DOWNLOAD_HOSTS).use { response ->
                val announced = response.header("Content-Length")?.toLongOrNull()
                if (announced != null && announced > release.assetSize) throw UpdateException(UpdateProblem.TOO_LARGE)
                FileOutputStream(part).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkCancelled()
                        val n = try {
                            response.body.read(buffer)
                        } catch (e: IOException) {
                            throw UpdateException(TrustedFetcher.networkProblem(e), e)
                        }
                        if (n < 0) break
                        total += n
                        if (total > release.assetSize) throw UpdateException(UpdateProblem.TOO_LARGE)
                        digest.update(buffer, 0, n)
                        storage { out.write(buffer, 0, n) }
                        progress(total, release.assetSize)
                    }
                    storage {
                        out.flush()
                        out.fd.sync()
                    }
                }
            }
            if (total != release.assetSize) throw UpdateException(UpdateProblem.SIZE_MISMATCH)
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            if (release.sha256 != null && hex != release.sha256) throw UpdateException(UpdateProblem.HASH_MISMATCH)
            if (!part.renameTo(apk)) throw UpdateException(UpdateProblem.STORAGE)
            return apk
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
    }

    private inline fun storage(block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            throw UpdateException(UpdateProblem.STORAGE, e)
        }
    }

    private companion object {
        const val APK = "update.apk"
        const val PART = "update.apk.part"
    }
}
