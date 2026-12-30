// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

@RunWith(AndroidJUnit4::class)
class DeviceConditionsMonitorTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun battery(level: Int, scale: Int = 100, low: Boolean, status: Int = BatteryManager.BATTERY_STATUS_DISCHARGING): Intent =
        Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_LEVEL, level)
            .putExtra(BatteryManager.EXTRA_SCALE, scale)
            .putExtra(BatteryManager.EXTRA_BATTERY_LOW, low)
            .putExtra(BatteryManager.EXTRA_STATUS, status)

    @Test
    fun `sticky battery broadcast gives low battery and the level as percentage`() {
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(battery(level = 1, scale = 100, low = true))

        val conditions = runBlocking { DeviceConditionsMonitor(context).observe().first() }

        assertTrue(conditions.batteryLow == true)
        assertEquals(1, conditions.batteryPercent)
        assertEquals(false, conditions.charging)
    }

    @Test
    fun `level is converted with the reported scale`() {
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(battery(level = 3, scale = 4, low = false, status = BatteryManager.BATTERY_STATUS_CHARGING))

        val conditions = runBlocking { DeviceConditionsMonitor(context).observe().first() }

        assertFalse(conditions.batteryLow == true)
        assertEquals(75, conditions.batteryPercent)
        assertTrue(conditions.charging == true)
    }

    @Test
    fun `without a battery broadcast the battery state stays unknown`() {
        val conditions = runBlocking { DeviceConditionsMonitor(context).observe().first() }

        assertNull(conditions.batteryLow)
        assertNull(conditions.batteryPercent)
        assertNull(conditions.charging)
    }

    private val connectivity get() = shadowOf(context.getSystemService(ConnectivityManager::class.java))

    private val network: Network = Network::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
        .apply { isAccessible = true }
        .newInstance(100)

    /** The add and remove methods are hidden from the public SDK, so they are called by reflection. */
    private fun capabilities(unmetered: Boolean): NetworkCapabilities = NetworkCapabilities().apply {
        val name = if (unmetered) "addCapability" else "removeCapability"
        NetworkCapabilities::class.java.getMethod(name, Int::class.javaPrimitiveType)
            .invoke(this, NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    @Test
    fun `network callbacks report availability and metering while observed`() = runTest {
        val reported = mutableListOf<DeviceConditions>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            DeviceConditionsMonitor(context).observe().collect { reported += it }
        }
        val callback = connectivity.networkCallbacks.single()

        callback.onCapabilitiesChanged(network, capabilities(unmetered = false))
        assertEquals(true, reported.last().anyNetwork)
        assertEquals(false, reported.last().unmeteredNetwork)

        callback.onCapabilitiesChanged(network, capabilities(unmetered = true))
        assertEquals(true, reported.last().unmeteredNetwork)

        callback.onLost(network)
        assertEquals(false, reported.last().anyNetwork)
        assertEquals(false, reported.last().unmeteredNetwork)
        job.cancel()
    }

    @Test
    fun `network callback is unregistered when collection stops`() = runTest {
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            DeviceConditionsMonitor(context).observe().collect {}
        }
        assertEquals(1, connectivity.networkCallbacks.size)

        job.cancel()

        assertTrue(connectivity.networkCallbacks.isEmpty())
    }
}
