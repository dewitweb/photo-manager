// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import io.github.dewitweb.nasbackup.app.data.BackupFileDao
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.app.settings.nasRoot
import io.github.dewitweb.nasbackup.app.settings.nasRootOf
import io.github.dewitweb.nasbackup.app.status.NasFact
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

sealed interface VerifyResult {
    /**
     * [missing] of the [checked] files with a NAS path were not on the NAS; nothing is uploaded without the user's consent.
     * [notChecked]: files recorded as on the NAS that this check says nothing about, because their copy is not in the NAS
     * folder set up now or that folder is not there.
     */
    data class Checked(val checked: Int, val missing: Int, val notChecked: Int = 0) : VerifyResult
    data object Unreachable : VerifyResult

    /** Wrong password or unknown/changed host key: fix it in the settings. */
    data object NeedsUser : VerifyResult
}

/**
 * [result] with what the check found per row ([facts]). [outside]: the rows (key to NAS path) whose copy is not in the NAS
 * folder set up for their source now, while that folder answered or none is set up. A row in a folder that did not answer
 * is in neither.
 */
data class NasCheck(val result: VerifyResult, val facts: List<NasFact> = emptyList(), val outside: Map<String, String> = emptyMap())

/**
 * Checks that files recorded with a NAS path are still on the NAS (e.g. after another app deleted them there), listing
 * each NAS folder once. A missing NAS copy is recorded as NAS_GONE (BOTH_GONE when the phone file is gone too) and is
 * only backed up again when the user agrees; a copy that is back clears that state. A missing file without a known content
 * changed on the phone after its backup: a NAS file at its old path is an older version, so it stays missing. So does one
 * whose NAS file has another size than its content, or is the proven copy of other content. Only a missing file is
 * compared like this: a backed-up one was compared by content, so another size recorded for it never makes it missing.
 * A file counts as missing only when the NAS answered and its configured base folder exists: a failed connection or a
 * missing base folder (e.g. an unmounted share) never marks anything missing. Such a file, and one whose copy is not in
 * the folder set up for its source now, is left as it is and told as not checked. Changes are compare-and-set on the status
 * and NAS path that were checked, under [nasLock], which NAS moves and deletes also hold.
 */
class NasVerifier(
    private val dao: BackupFileDao,
    private val connector: (List<SftpConfig>) -> (() -> RemoteFs),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val nasLock: Mutex = Mutex(),
) {
    suspend fun verify(settings: NasSettings): VerifyResult = verifyWithFacts(settings).result

    /**
     * Like [verify], with what the check found per row ([NasFact]): only rows whose base folder answered, with the status
     * they have right after this check. No facts when the NAS was not checked.
     */
    suspend fun verifyWithFacts(settings: NasSettings): NasCheck = withContext(io) {
        try {
            nasLock.withLock { check(settings) }
        } catch (_: AuthenticationFailedException) {
            NasCheck(VerifyResult.NeedsUser)
        } catch (_: UnknownHostKeyException) {
            NasCheck(VerifyResult.NeedsUser)
        } catch (_: HostKeyMismatchException) {
            NasCheck(VerifyResult.NeedsUser)
        } catch (_: IOException) {
            NasCheck(VerifyResult.Unreachable)
        }
    }

    private suspend fun check(settings: NasSettings): NasCheck {
        val rows = dao.checkable()
        val roots = listOfNotNull(nasRoot(settings.photoBaseDir), nasRoot(settings.folderBaseDir)).distinct()
        var notChecked = 0
        var outside = emptyMap<String, String>()
        val (present, absent) = connector(settings.sftpConfigs())().use { remote ->
            val reachable = roots.filter { remote.stat(it)?.isDirectory == true }
            val (checked, unchecked) = rows.partition { it.isInNasRoot(settings) && settings.nasRootOf(it.source) in reachable }
            notChecked = unchecked.count { !it.nasCopyMissing }
            outside = unchecked.filter { row -> !row.isInNasRoot(settings) && settings.nasRootOf(row.source).let { it == null || it in reachable } }
                .associate { it.key to it.remotePath!! }
            val proven = rows.filterNot { it.nasCopyMissing }.groupBy({ it.remotePath!! }, { it.sha256 })
            val missing = checked.groupBy { RemotePaths.parent(it.remotePath!!) }.flatMap { (dir, files) ->
                val sizes = if (remote.stat(dir)?.isDirectory == true) {
                    remote.list(dir).filterNot { it.isDirectory }.associate { it.name to it.size }
                } else {
                    emptyMap()
                }
                files.filter { row ->
                    val size = sizes[row.remotePath!!.substringAfterLast('/')]
                    size == null || row.nasCopyMissing && (proven[row.remotePath].orEmpty().any { it != row.sha256 } || !mayBeCopy(row, size))
                }
            }
            checked - missing.toSet() to missing
        }
        val facts = ArrayList<NasFact>()
        for (row in absent) {
            val to = when (row.status) {
                BackupStatus.DONE -> BackupStatus.NAS_GONE
                BackupStatus.PHONE_GONE -> BackupStatus.BOTH_GONE
                else -> null
            }
            val now = if (to == null) row.status else to.takeIf { dao.transition(row.key, row.status, it, row.remotePath!!) == 1 }
            if (now != null) facts += NasFact(row.key, row.remotePath!!, row.sha256, now, present = false)
        }
        for (row in present) {
            val to = when (row.status) {
                BackupStatus.NAS_GONE -> BackupStatus.DONE
                BackupStatus.BOTH_GONE -> BackupStatus.PHONE_GONE
                else -> null
            }
            val now = if (to == null) row.status else to.takeIf { dao.transition(row.key, row.status, it, row.remotePath!!) == 1 }
            if (now != null) facts += NasFact(row.key, row.remotePath!!, row.sha256, now, present = true)
        }
        return NasCheck(VerifyResult.Checked(present.size + absent.size, absent.size, notChecked), facts, outside)
    }

    private val BackupFileEntity.nasCopyMissing: Boolean
        get() = status == BackupStatus.NAS_GONE || status == BackupStatus.BOTH_GONE

    /**
     * Whether a NAS file of [size] can be the missing copy of [row]. The phone may report another size than it uploaded, so
     * the size in the content index counts too; a row without a size (some folder providers) is not compared.
     */
    private suspend fun mayBeCopy(row: BackupFileEntity, size: Long): Boolean {
        val sha = row.sha256 ?: return false
        return row.size <= 0 || size == row.size || size == dao.indexedSize(sha)
    }
}
