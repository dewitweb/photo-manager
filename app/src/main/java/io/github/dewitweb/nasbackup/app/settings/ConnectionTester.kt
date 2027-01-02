// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException

sealed interface ConnectionTestResult {
    /** Connected via [address]; [unwritableDirs] lists configured NAS folders that cannot be written. */
    data class Ok(val address: NasAddress, val unwritableDirs: List<String>) : ConnectionTestResult

    /** First connection: the user must compare and confirm this fingerprint (e.g. with DSM). */
    data class UnknownHostKey(val address: NasAddress, val fingerprint: String) : ConnectionTestResult

    /** The NAS presents a different key than the confirmed one. */
    data class HostKeyChanged(val address: NasAddress, val expected: String, val actual: String) : ConnectionTestResult

    data object WrongPassword : ConnectionTestResult

    /** No address could be reached; one message per address. */
    data class Unreachable(val errors: List<Pair<NasAddress, String>>) : ConnectionTestResult
}

/**
 * Checks the settings against the real NAS: tries each address in order and, once connected,
 * verifies that the configured backup folders exist (or can be created) and are writable.
 * Blocking; call from a background dispatcher. [connect] has no default, so the app always passes its gated connection.
 */
class ConnectionTester(private val connect: (SftpConfig) -> RemoteFs) {
    fun test(settings: NasSettings): ConnectionTestResult {
        val errors = mutableListOf<Pair<NasAddress, String>>()
        for ((address, config) in settings.addresses.zip(settings.sftpConfigs())) {
            val fs = try {
                connect(config)
            } catch (e: UnknownHostKeyException) {
                return ConnectionTestResult.UnknownHostKey(address, e.fingerprint)
            } catch (e: HostKeyMismatchException) {
                return ConnectionTestResult.HostKeyChanged(address, e.expected, e.actual)
            } catch (_: AuthenticationFailedException) {
                return ConnectionTestResult.WrongPassword
            } catch (e: RemoteFsException) {
                errors += address to (e.message ?: "unknown error")
                continue
            }
            return fs.use { ConnectionTestResult.Ok(address, unwritableDirs(it, settings)) }
        }
        return ConnectionTestResult.Unreachable(errors)
    }

    private fun unwritableDirs(fs: RemoteFs, settings: NasSettings): List<String> =
        listOf(settings.photoBaseDir, settings.folderBaseDir)
            .filter { it.isNotBlank() }
            .mapNotNull { dir ->
                val normalized = try {
                    RemotePaths.normalizeBaseDir(dir)
                } catch (_: IllegalArgumentException) {
                    return@mapNotNull dir
                }
                normalized.takeUnless { canWrite(fs, it) }
            }
            .distinct()

    private fun canWrite(fs: RemoteFs, dir: String): Boolean = try {
        fs.mkdirs(dir)
        val probe = "$dir/$PROBE_NAME"
        fs.openWrite(probe).use { it.write(PROBE_CONTENT) }
        fs.delete(probe)
        true
    } catch (_: RemoteFsException) {
        false
    }

    private companion object {
        const val PROBE_NAME = ".nas-backup-write-test"
        val PROBE_CONTENT = "ok".toByteArray()
    }
}
