// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.Provider
import java.security.Security

class CryptoProvidersTest {
    @Test
    fun `replaces a stripped BC provider with the full one at highest priority`() {
        Security.removeProvider("BC")
        Security.addProvider(@Suppress("DEPRECATION") object : Provider("BC", 1.0, "stripped") {})

        CryptoProviders.install()
        CryptoProviders.install()

        assertTrue(Security.getProvider("BC") is BouncyCastleProvider)
        assertEquals("BC", Security.getProviders()[0].name)
        assertEquals(1, Security.getProviders().count { it.name == "BC" })
    }
}
