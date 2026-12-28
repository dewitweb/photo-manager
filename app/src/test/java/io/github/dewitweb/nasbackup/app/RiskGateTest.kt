// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import io.github.dewitweb.nasbackup.app.backup.BackupWorker
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.RiskNotAcceptedException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException

/** The app's own risk warning check, as used by WorkManager and the screens (no test double). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class RiskGateTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val container = (context as NasBackupApp).container

    // One test: the app's settings store is shared by the whole test process.
    @Test
    fun `regression - before acceptance no worker starts and no connection is made, acceptance is kept`() = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { nas ->
            var foregroundStarts = 0
            val worker = TestListenableWorkerBuilder<BackupWorker>(context)
                .setForegroundUpdater { _, _, _ -> foregroundStarts++; error("foreground started") }
                .build()
            val result = worker.doWork()
            assertTrue(result is Result.Failure)
            assertEquals(BackupWorker.OUTCOME_RISK_NOT_ACCEPTED, result.outputData.getString(BackupWorker.KEY_OUTCOME))
            assertEquals(0, foregroundStarts)

            val settings = NasSettings(addresses = listOf(NasAddress("127.0.0.1", nas.localPort)), username = "u", password = "p", photoBaseDir = "/photo")
            val report = container.restoreRunner(settings).run(listOf("/photo/a.jpg"))
            assertTrue(report.stoppedBy.toString(), report.stoppedBy is RiskNotAcceptedException)
            nas.soTimeout = 200
            assertThrows(SocketTimeoutException::class.java) { nas.accept().close() }
        }

        container.settings.acceptRisk()
        withTimeout(5_000) { container.riskAccepted.first { it == true } }
        assertTrue(container.awaitRiskAccepted())
    }
}
