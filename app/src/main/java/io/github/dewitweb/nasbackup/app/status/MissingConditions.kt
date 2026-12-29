// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.work.Constraints
import androidx.work.NetworkType

/** Device state seen by the Status screen. Null means unknown; an unknown state is never reported as missing. */
data class DeviceConditions(
    val batteryLow: Boolean? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val unmeteredNetwork: Boolean? = null,
    val anyNetwork: Boolean? = null,
)

sealed interface WaitingReason {
    /** [percent] is null when the battery level is unknown. */
    data class BatteryLow(val percent: Int?) : WaitingReason
    data object NoNetwork : WaitingReason
    data object NoWifi : WaitingReason
    data object NotCharging : WaitingReason
}

/**
 * The conditions of [constraints] that are known to be missing now; empty when none is known to be missing.
 * [constraints] are those of the queued work, which keep their rules when the settings change.
 */
fun missingConditions(constraints: Constraints, conditions: DeviceConditions): List<WaitingReason> = buildList {
    if (constraints.requiresBatteryNotLow() && conditions.batteryLow == true) {
        add(WaitingReason.BatteryLow(conditions.batteryPercent))
    }
    val network = constraints.requiredNetworkType
    if (network != NetworkType.NOT_REQUIRED) {
        if (conditions.anyNetwork == false) {
            add(WaitingReason.NoNetwork)
        } else if (network == NetworkType.UNMETERED && conditions.unmeteredNetwork == false) {
            add(WaitingReason.NoWifi)
        }
    }
    if (constraints.requiresCharging() && conditions.charging == false) add(WaitingReason.NotCharging)
}
