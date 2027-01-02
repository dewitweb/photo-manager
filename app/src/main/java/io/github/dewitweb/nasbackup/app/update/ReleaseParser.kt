// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import org.json.JSONException
import org.json.JSONObject

/** The official repository whose releases the app checks. Only its latest published (not draft, not pre-) release counts. */
object UpdateSource {
    const val OWNER = "dewitweb"
    const val REPO = "photo-manager"
    const val LATEST_URL = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"
    const val RELEASES_PAGE = "https://github.com/$OWNER/$REPO/releases"

    /** Hosts the release API may answer from (also after a redirect). */
    val API_HOSTS = setOf("api.github.com")

    /** Hosts a release asset download may come from: github.com redirects to GitHub's asset storage. */
    val DOWNLOAD_HOSTS = setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")

    /** Asset URLs must point at a release download of the official repository. */
    const val DOWNLOAD_PREFIX = "https://github.com/$OWNER/$REPO/releases/download/"
}

/**
 * A release with a valid app asset. [versionCode] comes from the asset name and is only a hint: the downloaded APK must
 * contain exactly that version code ([ApkChecks]). [versionName] is only shown.
 */
data class ReleaseInfo(
    val versionCode: Long,
    val versionName: String,
    val tag: String,
    val releaseUrl: String,
    val assetUrl: String,
    val assetSize: Long,
    /** Lowercase hex SHA-256 from the API's asset digest, when GitHub gave one. */
    val sha256: String?,
)

/** Outcome of reading the latest release; [Found] is any valid release, also when it is not newer than the installed app. */
sealed interface ReleaseParse {
    data class Found(val release: ReleaseInfo) : ReleaseParse
    data object NotPublished : ReleaseParse
    data object NoApk : ReleaseParse
    data object AmbiguousApk : ReleaseParse
    data class Malformed(val reason: String) : ReleaseParse
}

/**
 * Reads GitHub's "latest release" JSON. Exactly one `.apk` asset is allowed and it must follow the name convention
 * `nas-backup-<versionName>-<versionCode>.apk` or `photo-manager-<versionName>-<versionCode>.apk`, so the version is
 * known before anything is downloaded.
 */
object ReleaseParser {
    const val MAX_APK_BYTES = 200L * 1024 * 1024
    const val MAX_VERSION_CODE = 2_100_000_000L
    private val ASSET_NAME = Regex("""(?:nas-backup|photo-manager)-([0-9]{1,4}(?:\.[0-9]{1,4}){1,3})-([1-9][0-9]{0,9})\.apk""")
    private val DIGEST = Regex("""sha256:([0-9a-fA-F]{64})""")
    private val SAFE_TAG = Regex("""[0-9A-Za-z._-]{1,64}""")

    fun parse(json: String): ReleaseParse {
        val root = try {
            JSONObject(json)
        } catch (_: JSONException) {
            return ReleaseParse.Malformed("not JSON")
        }
        if (root.optBoolean("draft", false) || root.optBoolean("prerelease", false)) return ReleaseParse.NotPublished
        val tag = root.optString("tag_name", "")
        if (!SAFE_TAG.matches(tag)) return ReleaseParse.Malformed("tag")
        val assets = root.optJSONArray("assets") ?: return ReleaseParse.Malformed("assets")
        val apks = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
            .filter { it.optString("name", "").lowercase().endsWith(".apk") }
        val apk = when (apks.size) {
            0 -> return ReleaseParse.NoApk
            1 -> apks.single()
            else -> return ReleaseParse.AmbiguousApk
        }
        val name = apk.optString("name", "")
        val match = ASSET_NAME.matchEntire(name) ?: return ReleaseParse.Malformed("asset name")
        val code = match.groupValues[2].toLongOrNull()?.takeIf { it in 1..MAX_VERSION_CODE } ?: return ReleaseParse.Malformed("version code")
        val url = apk.optString("browser_download_url", "")
        if (url != "${UpdateSource.DOWNLOAD_PREFIX}$tag/$name") return ReleaseParse.Malformed("asset url")
        val size = apk.optLong("size", -1)
        if (size !in 1..MAX_APK_BYTES) return ReleaseParse.Malformed("asset size")
        val digest = if (apk.isNull("digest")) null else apk.optString("digest", "")
        val sha256 = if (digest.isNullOrEmpty()) {
            null
        } else {
            DIGEST.matchEntire(digest)?.groupValues?.get(1)?.lowercase() ?: return ReleaseParse.Malformed("digest")
        }
        val page = root.optString("html_url", "")
        val releaseUrl = if (page == "${UpdateSource.RELEASES_PAGE}/tag/$tag") page else UpdateSource.RELEASES_PAGE
        return ReleaseParse.Found(ReleaseInfo(code, match.groupValues[1], tag, releaseUrl, url, size, sha256))
    }
}
