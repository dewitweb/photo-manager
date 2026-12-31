// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import io.github.dewitweb.nasbackup.core.share.ShareTargetStrategy

/** A NAS address as entered by the user: `host`, `host:port`, `[ipv6]` or `[ipv6]:port`. */
data class NasAddress(val host: String, val port: Int = DEFAULT_PORT) {
    override fun toString(): String {
        val h = if (host.contains(':')) "[$host]" else host
        return if (port == DEFAULT_PORT) h else "$h:$port"
    }

    companion object {
        const val DEFAULT_PORT = 22
        private val HOST = Regex("""[A-Za-z0-9]([A-Za-z0-9.\-]*[A-Za-z0-9])?""")

        /** Parses user input; returns null when it is not a valid address. */
        fun parse(input: String): NasAddress? {
            val text = input.trim()
            if (text.isEmpty() || text.contains(' ') || text.contains('/')) return null
            val (host, portText) = when {
                text.startsWith("[") -> {
                    val end = text.indexOf(']')
                    if (end < 0) return null
                    val rest = text.substring(end + 1)
                    if (rest.isNotEmpty() && !rest.startsWith(":")) return null
                    text.substring(1, end) to rest.removePrefix(":").ifEmpty { null }
                }
                text.count { it == ':' } > 1 -> text to null
                text.contains(':') -> text.substringBefore(':') to text.substringAfter(':')
                else -> text to null
            }
            val port = if (portText == null) DEFAULT_PORT else portText.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            val validHost = if (host.contains(':')) host.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' } else HOST.matches(host)
            return if (validHost) NasAddress(host, port) else null
        }
    }
}

/** What swiping left on a photo in the Phone tab deletes; [ASK] lets the user choose on each swipe. */
enum class PhoneDeleteMode { PHONE_ONLY, PHONE_IF_ON_NAS, PHONE_AND_NAS, ASK }

/** How far the backup target is set up; only [NONE] makes the app local-only. */
enum class BackupTargetState { NONE, INCOMPLETE, READY }

/** All user settings. The password is stored encrypted, separately from the rest. */
data class NasSettings(
    /** Tried in order: typically the home LAN address first, then an external/VPN address. */
    val addresses: List<NasAddress> = emptyList(),
    val username: String = "",
    val password: String = "",
    /** Pinned SSH host key fingerprint, confirmed by the user on first connection. */
    val hostKeyFingerprint: String? = null,
    val photoBaseDir: String = "",
    /** Group photos/videos as `<photoBaseDir>/<app folder>/yyyy/MM` instead of `<photoBaseDir>/yyyy/MM`. */
    val photoFolderPerApp: Boolean = true,
    val folderBaseDir: String = "",
    /** NAS folder for shared copies; empty = sharing is off. Never a backup, see [isInNasRoot]. */
    val sharedDir: String = "",
    /** Folders for new shared copies in [sharedDir]; copies that already wait keep the folder the user approved. */
    val shareLayout: ShareLayout = ShareLayout.PER_DAY,
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    val includeVideos: Boolean = true,
    /** NAS tab shows all photos as one continuous list with folder headers instead of browsing folder by folder. */
    val nasContinuous: Boolean = false,
    /** Phone tab shows photos per app folder instead of as a timeline by month. */
    val phoneByFolder: Boolean = false,
    /** Folders in the per-folder views of the Phone and NAS tabs are listed Z-A instead of 0-9, a-z. */
    val folderSortDescending: Boolean = false,
    /** What swiping left in the Phone tab deletes; by default only phone files already safe on the NAS. */
    val phoneSwipeDelete: PhoneDeleteMode = PhoneDeleteMode.PHONE_IF_ON_NAS,
    /** Extra folders (SAF trees) backed up to [folderBaseDir]/<name>. */
    val folders: List<BackupFolder> = emptyList(),
    /** Once a day after a backup, saves a copy of the app's database on the NAS (see the `dbbackup` package). */
    val dbBackupEnabled: Boolean = true,
    /**
     * Once a day, saves the portable settings on the NAS: with the database backup, or alone when that is off. Turning
     * it off stops new copies only; copies already on the NAS are kept.
     */
    val configBackupEnabled: Boolean = true,
    /**
     * NAS names of extra folders from restored settings that have no folder on this phone yet. Nothing is backed up
     * for them until the user picks a folder for each; see [io.github.dewitweb.nasbackup.app.dbbackup.ConfigRestore].
     */
    val pendingFolders: List<String> = emptyList(),
    /**
     * A stored password exists but could not be decrypted when these settings were read (e.g. a Keystore hiccup). Not
     * stored itself: an empty [password] then keeps the stored one while the NAS account stays the same.
     */
    val passwordUnreadable: Boolean = false,
) {
    enum class Problem { NO_ADDRESS, NO_USERNAME, NO_PASSWORD, INVALID_PHOTO_DIR, INVALID_FOLDER_DIR, DUPLICATE_FOLDER_NAME, INVALID_SHARED_DIR, SHARED_DIR_OVERLAP }

    /** Problems preventing a connection or backup; empty when the settings are usable. */
    fun problems(): List<Problem> = buildList {
        if (addresses.isEmpty()) add(Problem.NO_ADDRESS)
        if (username.isBlank()) add(Problem.NO_USERNAME)
        if (password.isEmpty()) add(Problem.NO_PASSWORD)
        if (!isValidDir(photoBaseDir)) add(Problem.INVALID_PHOTO_DIR)
        if ((folderBaseDir.isNotEmpty() || folders.isNotEmpty()) && !isValidDir(folderBaseDir)) add(Problem.INVALID_FOLDER_DIR)
        // Two folders with the same NAS name would back up into (and replace files in) the same NAS folder.
        if ((folders.map { it.name } + pendingFolders).map { RemotePaths.sanitizeSegmentUnique(it).lowercase() }.let { it.size != it.toSet().size }) {
            add(Problem.DUPLICATE_FOLDER_NAME)
        }
        // Also blocks backups: they could write into the shared folder, and copies there do not count as a backup.
        if (sharedDir.isNotBlank()) {
            if (!isValidSharedDir(sharedDir)) {
                add(Problem.INVALID_SHARED_DIR)
            } else if (listOf(photoBaseDir, folderBaseDir).any { isValidDir(it) && RemotePaths.overlap(it, sharedDir) }) {
                add(Problem.SHARED_DIR_OVERLAP)
            }
        }
    }

    /** Whether copies may be shared: the shared folder is set, valid and apart from valid backup folders. */
    fun canShare(): Boolean = sharedDir.isNotBlank() && problems().none { it in SHARE_BLOCKERS }

    val canConnect: Boolean
        get() = addresses.isNotEmpty() && username.isNotBlank() && password.isNotEmpty()

    /** [BackupTargetState.READY] ignores problems with the extra folders; they do not block photo backups. */
    val targetState: BackupTargetState
        get() = when {
            addresses.isEmpty() && username.isBlank() && password.isEmpty() && photoBaseDir.isBlank() &&
                folderBaseDir.isBlank() && folders.isEmpty() && pendingFolders.isEmpty() -> BackupTargetState.NONE
            canConnect && isValidDir(photoBaseDir) -> BackupTargetState.READY
            else -> BackupTargetState.INCOMPLETE
        }

    /** One [SftpConfig] per address, in order. */
    fun sftpConfigs(): List<SftpConfig> {
        check(canConnect) { "settings are incomplete" }
        return addresses.map {
            SftpConfig(host = it.host, port = it.port, username = username.trim(), password = password, hostKeyFingerprint = hostKeyFingerprint)
        }
    }

    override fun toString(): String =
        "NasSettings(addresses=$addresses, username=$username, password=***, hostKeyFingerprint=$hostKeyFingerprint, " +
            "photoBaseDir=$photoBaseDir, photoFolderPerApp=$photoFolderPerApp, folderBaseDir=$folderBaseDir, sharedDir=$sharedDir, shareLayout=$shareLayout, wifiOnly=$wifiOnly, chargingOnly=$chargingOnly, " +
            "includeVideos=$includeVideos, nasContinuous=$nasContinuous, phoneByFolder=$phoneByFolder, folderSortDescending=$folderSortDescending, phoneSwipeDelete=$phoneSwipeDelete, folders=$folders, " +
            "dbBackupEnabled=$dbBackupEnabled, configBackupEnabled=$configBackupEnabled, pendingFolders=$pendingFolders)"

    companion object {
        private val SHARE_BLOCKERS =
            setOf(Problem.INVALID_PHOTO_DIR, Problem.INVALID_FOLDER_DIR, Problem.INVALID_SHARED_DIR, Problem.SHARED_DIR_OVERLAP)

        /** The problems of the shared folder itself. They stop every backup, so the settings form never saves them. */
        val SHARED_DIR_PROBLEMS = setOf(Problem.INVALID_SHARED_DIR, Problem.SHARED_DIR_OVERLAP)

        /** By the rules of [ShareTargetStrategy], which writes the shared copies, and of saved settings, which must hold it. */
        fun isValidSharedDir(dir: String): Boolean = isCleanText(dir) && runCatching { ShareTargetStrategy(dir) }.isSuccess

        /** The problem with the shared folder when that is the only one in [problems]: it then needs its own explanation. */
        fun onlySharedDirProblem(problems: List<Problem>): Problem? =
            problems.singleOrNull()?.takeIf { it in SHARED_DIR_PROBLEMS }

        private fun isValidDir(dir: String): Boolean =
            dir.startsWith("/") && runCatching { RemotePaths.normalizeBaseDir(dir) }.isSuccess && dir.trim('/').isNotEmpty()
    }
}
