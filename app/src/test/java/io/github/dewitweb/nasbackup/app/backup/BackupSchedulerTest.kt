// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupSchedulerTest {
    private lateinit var workManager: WorkManager

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        workManager = WorkManager.getInstance(context)
    }

    @Test
    fun `wifi only and charging map to constraints`() {
        val strict = BackupScheduler.constraints(NasSettings(wifiOnly = true, chargingOnly = true))
        assertEquals(NetworkType.UNMETERED, strict.requiredNetworkType)
        assertTrue(strict.requiresCharging())

        val relaxed = BackupScheduler.constraints(NasSettings(wifiOnly = false, chargingOnly = false))
        assertEquals(NetworkType.CONNECTED, relaxed.requiredNetworkType)
        assertFalse(relaxed.requiresCharging())
    }

    @Test
    fun `periodic backup is scheduled once and updated when settings change`() {
        val scheduler = BackupScheduler(workManager)
        scheduler.schedulePeriodic(NasSettings(wifiOnly = true))
        scheduler.schedulePeriodic(NasSettings(wifiOnly = false))

        val infos = workManager.getWorkInfosForUniqueWork(BackupScheduler.PERIODIC_WORK).get()
        assertEquals(1, infos.size)
        assertEquals(NetworkType.CONNECTED, infos.single().constraints.requiredNetworkType)
    }

    @Test
    fun `restored rules change only an existing periodic backup and keep its next run`() {
        val scheduler = BackupScheduler(workManager)
        val periodic = { workManager.getWorkInfosForUniqueWork(BackupScheduler.PERIODIC_WORK).get() }
        assertFalse(scheduler.refreshPeriodic(NasSettings(wifiOnly = false)))
        assertTrue(periodic().isEmpty())

        scheduler.schedulePeriodic(NasSettings(wifiOnly = true))
        val before = periodic().single()
        assertTrue(scheduler.refreshPeriodic(NasSettings(wifiOnly = false, chargingOnly = true)))
        val after = periodic().single()
        assertEquals(before.id, after.id)
        assertEquals(before.nextScheduleTimeMillis, after.nextScheduleTimeMillis)
        assertEquals(NetworkType.CONNECTED, after.constraints.requiredNetworkType)
        assertTrue(after.constraints.requiresCharging())
        assertFalse(scheduler.refreshPeriodic(NasSettings(wifiOnly = false, chargingOnly = true)))

        // Turned off meanwhile: stays off.
        scheduler.cancelAll()
        assertFalse(scheduler.refreshPeriodic(NasSettings(wifiOnly = true)))
        assertTrue(periodic().all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun `run now does not start a second backup while one is queued`() {
        val scheduler = BackupScheduler(workManager)
        scheduler.runNow(NasSettings())
        scheduler.runNow(NasSettings())
        val infos = workManager.getWorkInfosForUniqueWork(BackupScheduler.ONE_TIME_WORK).get()
        assertEquals(1, infos.size)
    }

    @Test
    fun `cancel all cancels both`() {
        val scheduler = BackupScheduler(workManager)
        scheduler.schedulePeriodic(NasSettings())
        scheduler.runNow(NasSettings())
        scheduler.cancelAll()
        val states = (workManager.getWorkInfosForUniqueWork(BackupScheduler.PERIODIC_WORK).get() +
            workManager.getWorkInfosForUniqueWork(BackupScheduler.ONE_TIME_WORK).get()).map { it.state }
        assertTrue(states.all { it == WorkInfo.State.CANCELLED })
    }
}
