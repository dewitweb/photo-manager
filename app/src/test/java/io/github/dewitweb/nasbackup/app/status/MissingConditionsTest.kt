// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.work.Constraints
import androidx.work.NetworkType
import org.junit.Assert.assertEquals
import org.junit.Test

class MissingConditionsTest {
    private val good = DeviceConditions(
        batteryLow = false, batteryPercent = 80, charging = true, unmeteredNetwork = true, anyNetwork = true,
    )

    private fun constraints(
        network: NetworkType = NetworkType.CONNECTED,
        charging: Boolean = false,
        batteryNotLow: Boolean = true,
    ): Constraints = Constraints.Builder()
        .setRequiredNetworkType(network)
        .setRequiresCharging(charging)
        .setRequiresBatteryNotLow(batteryNotLow)
        .build()

    @Test
    fun `nothing is missing when every required condition holds`() {
        val required = constraints(NetworkType.UNMETERED, charging = true)
        assertEquals(emptyList<WaitingReason>(), missingConditions(required, good))
    }

    @Test
    fun `low battery is reported with its percentage when the work requires a battery that is not low`() {
        val reasons = missingConditions(constraints(NetworkType.NOT_REQUIRED), good.copy(batteryLow = true, batteryPercent = 1))
        assertEquals(listOf(WaitingReason.BatteryLow(1)), reasons)
    }

    @Test
    fun `low battery without a known level is still reported`() {
        val reasons = missingConditions(constraints(NetworkType.NOT_REQUIRED), good.copy(batteryLow = true, batteryPercent = null))
        assertEquals(listOf(WaitingReason.BatteryLow(null)), reasons)
    }

    @Test
    fun `low battery is not reported when the work does not require a battery that is not low`() {
        val reasons = missingConditions(
            constraints(NetworkType.NOT_REQUIRED, batteryNotLow = false),
            good.copy(batteryLow = true, batteryPercent = 1),
        )
        assertEquals(emptyList<WaitingReason>(), reasons)
    }

    @Test
    fun `unknown battery state is not reported`() {
        val reasons = missingConditions(constraints(NetworkType.NOT_REQUIRED), good.copy(batteryLow = null))
        assertEquals(emptyList<WaitingReason>(), reasons)
    }

    @Test
    fun `unmetered network requirement reports missing Wi-Fi when a network is there but metered`() {
        val reasons = missingConditions(constraints(NetworkType.UNMETERED), good.copy(unmeteredNetwork = false))
        assertEquals(listOf(WaitingReason.NoWifi), reasons)
    }

    @Test
    fun `unmetered network requirement reports no network instead of no Wi-Fi when there is no network`() {
        val reasons = missingConditions(
            constraints(NetworkType.UNMETERED), good.copy(anyNetwork = false, unmeteredNetwork = false),
        )
        assertEquals(listOf(WaitingReason.NoNetwork), reasons)
    }

    @Test
    fun `any network requirement reports no network only when there is no network at all`() {
        assertEquals(
            listOf(WaitingReason.NoNetwork),
            missingConditions(constraints(NetworkType.CONNECTED), good.copy(anyNetwork = false)),
        )
        assertEquals(
            emptyList<WaitingReason>(),
            missingConditions(constraints(NetworkType.CONNECTED), good.copy(unmeteredNetwork = false)),
        )
    }

    @Test
    fun `no network is not reported when the work does not require a network`() {
        assertEquals(
            emptyList<WaitingReason>(),
            missingConditions(constraints(NetworkType.NOT_REQUIRED), good.copy(anyNetwork = false, unmeteredNetwork = false)),
        )
    }

    @Test
    fun `unknown network state is not reported`() {
        val unknown = good.copy(anyNetwork = null, unmeteredNetwork = null)
        assertEquals(emptyList<WaitingReason>(), missingConditions(constraints(NetworkType.UNMETERED), unknown))
        assertEquals(emptyList<WaitingReason>(), missingConditions(constraints(NetworkType.CONNECTED), unknown))
    }

    @Test
    fun `charging is reported only when required and known to be missing`() {
        assertEquals(
            listOf(WaitingReason.NotCharging),
            missingConditions(constraints(NetworkType.NOT_REQUIRED, charging = true), good.copy(charging = false)),
        )
        assertEquals(
            emptyList<WaitingReason>(),
            missingConditions(constraints(NetworkType.NOT_REQUIRED), good.copy(charging = false)),
        )
        assertEquals(
            emptyList<WaitingReason>(),
            missingConditions(constraints(NetworkType.NOT_REQUIRED, charging = true), good.copy(charging = null)),
        )
    }

    @Test
    fun `several missing conditions are listed in battery, network, charging order`() {
        val reasons = missingConditions(
            constraints(NetworkType.UNMETERED, charging = true),
            DeviceConditions(batteryLow = true, batteryPercent = 3, charging = false, unmeteredNetwork = false, anyNetwork = true),
        )
        assertEquals(listOf(WaitingReason.BatteryLow(3), WaitingReason.NoWifi, WaitingReason.NotCharging), reasons)
    }
}
