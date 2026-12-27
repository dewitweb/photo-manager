// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.digest.BuiltinDigests
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import java.security.KeyPairGenerator

class HostKeyFingerprintTest {
    private fun keyPair(algorithm: String, size: Int) =
        KeyPairGenerator.getInstance(algorithm).apply { initialize(size) }.generateKeyPair()

    @Test
    fun `matches OpenSSH SHA256 fingerprint for RSA keys`() {
        val key = keyPair("RSA", 2048).public
        assertEquals(KeyUtils.getFingerPrint(BuiltinDigests.sha256, key), HostKeyFingerprint.of(key))
    }

    @Test
    fun `matches OpenSSH SHA256 fingerprint for EC keys`() {
        val key = keyPair("EC", 256).public
        assertEquals(KeyUtils.getFingerPrint(BuiltinDigests.sha256, key), HostKeyFingerprint.of(key))
    }

    @Test
    fun `different keys give different fingerprints`() {
        assertNotEquals(HostKeyFingerprint.of(keyPair("EC", 256).public), HostKeyFingerprint.of(keyPair("EC", 256).public))
    }

    @Test
    fun `fromBlob produces unpadded base64 with prefix`() {
        // SHA-256 of empty input, base64 without '=' padding.
        assertEquals("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU", HostKeyFingerprint.fromBlob(ByteArray(0)))
    }
}
