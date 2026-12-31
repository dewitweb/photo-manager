// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.SecretCipher
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import javax.crypto.KeyGenerator

@android.annotation.SuppressLint("RestrictedApi")
@RunWith(AndroidJUnit4::class)
class ShareStarterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val f = ShareFixture()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val settings by lazy {
        SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { tmp.root.resolve("settings.preferences_pb") }, SecretCipher { key })
    }
    private var now = 1_000_000_000L
    private val starter by lazy { ShareStarter(f.copies, settings, { WorkManager.getInstance(context) }, clock = { now }) }

    @Before
    fun setUp() = runBlocking<Unit> {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        settings.save(f.settings)
        f.approved(1)
    }

    @After
    fun tearDown() {
        scope.cancel()
        f.db.close()
    }

    /** The networks of the runs that wait now; afterwards none waits. */
    private fun started(): List<NetworkType> {
        val manager = WorkManager.getInstance(context)
        val waiting = manager.getWorkInfosForUniqueWork(ShareWorker.UNIQUE_WORK).get().filterNot { it.state.isFinished }
        manager.cancelUniqueWork(ShareWorker.UNIQUE_WORK).result.get()
        return waiting.map { it.constraints.requiredNetworkType }
    }

    private val one = listOf(NetworkType.UNMETERED)
    private val none = emptyList<NetworkType>()

    private suspend fun refused(with: NasSettings? = null) = settings.recordShareNeedsUser(now, with ?: settings.current())

    @Test
    fun `regression - after a problem for the user an automatic start waits for six hours`() = runBlocking<Unit> {
        starter.resume()
        assertEquals(one, started())

        refused()
        starter.resume()
        starter.wake(1)
        starter.settingsSaved()
        assertEquals(none, started())
        now += ShareStarter.NEEDS_USER_PAUSE_MS - 1
        starter.resume()
        assertEquals(none, started())
        now += 1
        starter.resume()
        assertEquals(one, started())
        starter.wake(1)
        assertEquals(one, started())

        refused()
        now -= 1
        starter.resume()
        assertEquals("a clock that was set back", one, started())
    }

    @Test
    fun `an approval, a retry and a backup that reached the NAS always start a run`() = runBlocking<Unit> {
        for (start in listOf<suspend () -> Unit>({ starter.start() }, { starter.nasReached() })) {
            refused()
            start()
            assertEquals(one, started())
            // That run found the NAS away, so a later start was planned.
            starter.wake(1)
            assertEquals(one, started())
            starter.resume()
            assertEquals(one, started())

            // The NAS refused again.
            refused()
            starter.wake(1)
            assertEquals(none, started())
        }
    }

    @Test
    fun `regression - an approval does not wait for a run that Android stopped and delays`() = runBlocking<Unit> {
        val manager = WorkManager.getInstance(context)
        fun waiting() = manager.getWorkInfosForUniqueWork(ShareWorker.UNIQUE_WORK).get().single { !it.state.isFinished }
        starter.start()
        val stopped = waiting().id
        starter.start()
        assertEquals("one that did not run yet stays", stopped, waiting().id)

        WorkManagerImpl.getInstance(context).workDatabase.workSpecDao().incrementWorkSpecRunAttemptCount(stopped.toString())
        starter.resume()
        assertEquals(stopped, waiting().id)
        starter.start()
        assertNotEquals(stopped, waiting().id)
        assertEquals(0, waiting().runAttemptCount)
    }

    @Test
    fun `regression - corrected login settings start a run at once, other settings do not`() = runBlocking<Unit> {
        val old = settings.current()
        refused()
        settings.save(old.copy(includeVideos = false))
        starter.settingsSaved()
        assertEquals(none, started())
        assertNotNull(settings.shareNeedsUserAt())

        val changes = listOf(
            old.copy(password = "new"), old.copy(username = "other"), old.copy(hostKeyFingerprint = "SHA256:y"), old.copy(addresses = old.addresses.take(1)),
        )
        for (changed in changes) {
            settings.save(old)
            refused()
            settings.save(changed)
            starter.settingsSaved()
            assertEquals("$changed", one, started())
        }
    }

    @Test
    fun `a run that used the earlier settings does not stop the corrected ones`() = runBlocking<Unit> {
        val old = settings.current()
        settings.save(old.copy(password = "new"))
        refused(old)
        assertNull(settings.shareNeedsUserAt())
    }

    @Test
    fun `a saved network rule also reaches a run that waits during the pause`() = runBlocking<Unit> {
        starter.start()
        refused()
        settings.save(settings.current().copy(wifiOnly = false))
        starter.settingsSaved()
        assertEquals(listOf(NetworkType.CONNECTED), started())
    }

    @Test
    fun `without waiting copies only an approval starts a run`() = runBlocking<Unit> {
        f.copies.markFailed("1", "x", 2)
        starter.resume()
        starter.settingsSaved()
        starter.nasReached()
        assertEquals(none, started())
    }
}
