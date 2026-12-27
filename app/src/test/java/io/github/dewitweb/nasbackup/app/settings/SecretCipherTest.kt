// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import javax.crypto.KeyGenerator

class SecretCipherTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = SecretCipher { key }

    @Test
    fun `round trips unicode secrets`() {
        assertEquals("p@ss wörd 🔒", cipher.decrypt(cipher.encrypt("p@ss wörd 🔒")))
    }

    @Test
    fun `ciphertext does not contain the secret and differs per call`() {
        val a = cipher.encrypt("hunter2")
        val b = cipher.encrypt("hunter2")
        assertNotEquals(a, b)
        assertFalse(a.contains("hunter2"))
    }

    @Test(expected = SecretDecryptionException::class)
    fun `tampered ciphertext is rejected`() {
        val bytes = java.util.Base64.getDecoder().decode(cipher.encrypt("hunter2"))
        bytes[bytes.size - 1] = (bytes.last() + 1).toByte()
        cipher.decrypt(java.util.Base64.getEncoder().encodeToString(bytes))
    }

    @Test(expected = SecretDecryptionException::class)
    fun `a different key cannot decrypt`() {
        val other = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        SecretCipher { other }.decrypt(cipher.encrypt("hunter2"))
    }

    @Test(expected = SecretDecryptionException::class)
    fun `garbage input is rejected`() {
        cipher.decrypt("not base64!")
    }
}
