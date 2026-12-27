// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

/**
 * Connection settings for the NAS.
 *
 * [hostKeyFingerprint] pins the NAS host key. When null, connecting fails with
 * [UnknownHostKeyException] carrying the fingerprint so the user can confirm it (trust on first use).
 */
data class SftpConfig(
    val host: String,
    val port: Int = 22,
    val username: String,
    val password: String,
    val hostKeyFingerprint: String? = null,
    val connectTimeoutMillis: Int = 15_000,
    val socketTimeoutMillis: Int = 60_000,
    val keepAliveSeconds: Int = 15,
) {
    init {
        require(host.isNotBlank()) { "host must not be blank" }
        require(port in 1..65535) { "port must be between 1 and 65535" }
        require(username.isNotBlank()) { "username must not be blank" }
    }

    override fun toString(): String =
        "SftpConfig(host=$host, port=$port, username=$username, password=***, " +
            "hostKeyFingerprint=$hostKeyFingerprint, connectTimeoutMillis=$connectTimeoutMillis, " +
            "socketTimeoutMillis=$socketTimeoutMillis, keepAliveSeconds=$keepAliveSeconds)"
}
