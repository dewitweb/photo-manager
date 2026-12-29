// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Reports [DeviceConditions] while collected; the receiver and network callback are removed when collection stops.
 * The initial state and every update are handled on the main thread, so updates cannot interleave with each other.
 * Collect on the main thread (the Status screen does, via its ViewModel).
 */
class DeviceConditionsMonitor(private val context: Context) {
    fun observe(): Flow<DeviceConditions> = callbackFlow {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val mainThread = Handler(Looper.getMainLooper())
        var current = DeviceConditions()

        val batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                current = current.withBattery(intent)
                trySend(current)
            }
        }
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                current = current.withNetwork(capabilities)
                trySend(current)
            }

            override fun onLost(network: Network) {
                current = current.copy(anyNetwork = false, unmeteredNetwork = false)
                trySend(current)
            }
        }

        ContextCompat.registerReceiver(
            context,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            null,
            mainThread,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )?.let { current = current.withBattery(it) }
        if (connectivity != null) {
            val network = connectivity.activeNetwork
            current = if (network == null) {
                current.copy(anyNetwork = false, unmeteredNetwork = false)
            } else {
                connectivity.getNetworkCapabilities(network)?.let { current.withNetwork(it) } ?: current
            }
        }
        connectivity?.registerDefaultNetworkCallback(networkCallback, mainThread)
        trySend(current)

        awaitClose {
            context.unregisterReceiver(batteryReceiver)
            connectivity?.unregisterNetworkCallback(networkCallback)
        }
    }

    private fun DeviceConditions.withNetwork(capabilities: NetworkCapabilities): DeviceConditions = copy(
        anyNetwork = true,
        unmeteredNetwork = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    )

    private fun DeviceConditions.withBattery(intent: Intent): DeviceConditions {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        return copy(
            batteryLow = if (intent.hasExtra(BatteryManager.EXTRA_BATTERY_LOW)) {
                intent.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false)
            } else {
                null
            },
            batteryPercent = if (level >= 0 && scale > 0) level * 100 / scale else null,
            charging = if (status == BatteryManager.BATTERY_STATUS_UNKNOWN) {
                null
            } else {
                status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            },
        )
    }
}
