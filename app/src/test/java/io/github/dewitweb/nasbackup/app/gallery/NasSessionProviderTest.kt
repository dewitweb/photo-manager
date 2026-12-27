// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NasSessionProviderTest {
    private val nas = FakeNas()
    private var settings = NasSettings(addresses = listOf(NasAddress("nas")), username = "u", password = "p", hostKeyFingerprint = "SHA256:a")

    @Test
    fun `reuses the connection while the settings stay the same and reconnects after they change`() = runTest {
        val provider = NasSessionProvider({ settings }, backgroundScope, { { nas.connect() } }, StandardTestDispatcher(testScheduler))
        provider.use { it.stat("/") }
        provider.use { it.stat("/") }
        assertEquals(1, nas.connects)

        settings = settings.copy(hostKeyFingerprint = "SHA256:b")
        provider.use { it.stat("/") }
        assertEquals(2, nas.connects)
    }

    @Test
    fun `incomplete settings are reported without connecting`() = runTest {
        val provider = NasSessionProvider({ NasSettings() }, backgroundScope, { { nas.connect() } }, StandardTestDispatcher(testScheduler))
        assertTrue(runCatching { provider.use { } }.exceptionOrNull() is NasNotConfiguredException)
        assertEquals(0, nas.connects)
    }
}
