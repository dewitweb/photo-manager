// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

/**
 * Connects to the NAS by trying several addresses in order (e.g. home LAN first, then an external address or VPN IP).
 * Unreachable addresses are skipped; authentication and host key errors stop immediately because they
 * concern the NAS itself and would fail (or be unsafe) on every address.
 */
class FallbackConnector(
    private val endpoints: List<SftpConfig>,
    private val connect: (SftpConfig) -> RemoteFs = SftpRemoteFs::connect,
) {
    init {
        require(endpoints.isNotEmpty()) { "at least one endpoint is required" }
    }

    /** The endpoint used for the last successful connection, tried first next time. */
    @Volatile
    var lastSuccessful: SftpConfig? = null
        private set

    fun connect(): RemoteFs {
        val ordered = lastSuccessful?.let { last -> listOf(last) + endpoints.filter { it != last } } ?: endpoints
        val failures = mutableListOf<RemoteFsException>()
        for (endpoint in ordered) {
            try {
                return connect(endpoint).also { lastSuccessful = endpoint }
            } catch (e: AuthenticationFailedException) {
                throw e
            } catch (e: UnknownHostKeyException) {
                throw e
            } catch (e: HostKeyMismatchException) {
                throw e
            } catch (e: RemoteFsException) {
                failures += e
            }
        }
        val summary = ordered.zip(failures).joinToString("; ") { (cfg, e) -> "${cfg.host}:${cfg.port}: ${e.message}" }
        throw NasUnreachableException("NAS not reachable on any address ($summary)").apply {
            failures.forEach(::addSuppressed)
        }
    }
}

class NasUnreachableException(message: String) : RemoteFsException(message)
