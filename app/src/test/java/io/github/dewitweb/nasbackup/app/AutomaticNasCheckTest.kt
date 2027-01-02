// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.provider.MediaStore
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker.Result
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.backup.BackupWorker
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.delete.AfterNasDelete
import io.github.dewitweb.nasbackup.app.delete.ArmItem
import io.github.dewitweb.nasbackup.app.delete.ArmMember
import io.github.dewitweb.nasbackup.app.delete.DeleteOutcome
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.InstallIdentity
import io.github.dewitweb.nasbackup.app.delete.NasDeleteWorker
import io.github.dewitweb.nasbackup.app.delete.NasPin
import io.github.dewitweb.nasbackup.app.delete.PhoneItemState
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.delete.PhoneTrash
import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.settings.ExclusionStore
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.SecretCipher
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import io.github.dewitweb.nasbackup.app.status.StatusViewModel
import io.github.dewitweb.nasbackup.app.update.UpdateHold
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import javax.crypto.KeyGenerator

/** NAS checks that start by themselves, through the real container, to the Status tab. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class AutomaticNasCheckTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File("build/automatic-check-tests/${UUID.randomUUID()}")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val container = (context as NasBackupApp).container
    private val nas = FakeNas()

    /** Different per file: a file with the content of another one is a duplicate to the app. */
    private fun content(id: Int) = byteArrayOf(id.toByte(), 2, 3)

    private val settings = NasSettings(
        addresses = listOf(NasAddress("nas.local")), username = "user", password = "secret", photoBaseDir = "/photo",
        includeVideos = true, wifiOnly = false, dbBackupEnabled = false, configBackupEnabled = false,
    )
    private val trashed = ConcurrentHashMap.newKeySet<String>()
    private lateinit var db: BackupDatabase
    private lateinit var repository: SettingsRepository
    private lateinit var status: StatusViewModel

    private fun setField(name: String, value: Any) =
        AppContainer::class.java.getDeclaredField("$name\$delegate").apply { isAccessible = true }.set(container, lazyOf(value))

    /** Row 1 is the file the phone scan sees. */
    private fun backedUp(id: Int) = BackupFileEntity(
        key = "media:$id", source = "media", uri = "content://media/external_primary/file/$id", name = "clip$id.mp4",
        relativePath = if (id == 1) "DCIM/clip.mp4" else "DCIM/clip$id.mp4", size = 3, modifiedAt = 1_000, capturedAt = 1_000,
        status = BackupStatus.DONE, sha256 = Sha256.of(content(id)), remotePath = "/photo/$id.mp4",
    )

    @Before
    fun setUp() = runBlocking {
        dir.mkdirs()
        DifferencesHandoffTest.MediaProvider.newPhoto = false
        DifferencesHandoffTest.MediaProvider.denied = false
        Robolectric.setupContentProvider(DifferencesHandoffTest.MediaProvider::class.java, MediaStore.AUTHORITY)
        shadowOf(context as NasBackupApp).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.databaseBuilder(context, BackupDatabase::class.java, File(dir, "files.db").absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).allowMainThreadQueries().build()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "settings.preferences_pb") }
        repository = SettingsRepository(store, SecretCipher { key })
        repository.save(settings)
        repository.acceptRisk()
        val phoneTrash = PhoneTrash(
            context, queryState = { PhoneItemState(it in trashed, 3, 1_000) },
            createRequest = { uris ->
                trashed += uris
                PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE).intentSender
            },
        )
        setField("database", db)
        setField("settings", repository)
        setField("exclusionStore", ExclusionStore(store))
        setField("installIdentity", InstallIdentity(File(dir, "install"), syncDir = {}))
        setField("phoneTrash", phoneTrash)
        container.openNas = { nas.connect() }
        scope.launch {
            phoneTrash.requests.collect {
                phoneTrash.launching(it)
                phoneTrash.onResult(it.id, true)
            }
        }
        assertTrue(container.awaitRiskAccepted())
        (1..12).forEach { nas.put("/photo/$it.mp4", content(it)) }
        db.files().upsert((1..12).map(::backedUp))
        status = container.statusViewModel(BackupScheduler(context))
        scope.launch { status.state.collect {} }
        withTimeout(10_000) { status.state.first { it.configured } }
        Unit
    }

    @After
    fun tearDown() {
        // Its work on other threads may still use Main, which must be over before Main is reset.
        runBlocking { withTimeout(10_000) { status.viewModelScope.coroutineContext.job.cancelAndJoin() } }
        (AppContainer::class.java.getDeclaredField("appScope").apply { isAccessible = true }.get(container) as CoroutineScope).cancel()
        scope.cancel()
        Dispatchers.resetMain()
        db.close()
        dir.deleteRecursively()
    }

    private suspend fun until(onNas: Int) = withTimeout(30_000) { status.state.first { it.onNasAtVerification == onNas } }

    private fun phoneDelete(id: Int) = container.deletions.schedule(DeletePlan(phone = listOf(PhoneTarget("media:$id", backedUp(id).uri))))

    private suspend fun stays(connects: Int) {
        delay(5_000)
        assertEquals(connects, nas.connects)
    }

    @Test
    fun `regression - the check of a backup is shown in Status`() = runBlocking {
        nas.files.remove("/photo/2.mp4")
        val worker = TestListenableWorkerBuilder<BackupWorker>(context)
            .setForegroundUpdater { _, _, _ -> CallbackToFutureAdapter.getFuture<Void> { it.set(null) } }.build()

        assertTrue(worker.doWork() is Result.Success)

        val shown = until(onNas = 11)
        assertEquals(VerifyResult.Checked(checked = 12, missing = 1), shown.verifyResult)
        assertEquals(1, withTimeout(10_000) { status.state.first { it.verifyLosses.isEmpty.not() } }.verifyLosses.let { it.missing + it.bothGone })
    }

    @Test
    fun `the check when the NAS tab opens is shown in Status, and a failed one changes nothing`() = runBlocking {
        container.checkMissing(nas = true)
        assertEquals(VerifyResult.Checked(checked = 12, missing = 0), until(onNas = 12).verifyResult)

        nas.failConnects = 1
        container.checkMissing(nas = true)
        assertEquals(0, nas.failConnects)
        assertEquals(12, status.state.value.onNasAtVerification)
        assertEquals(VerifyResult.Checked(checked = 12, missing = 0), status.state.value.verifyResult)
    }

    @Test
    fun `regression - the check of the NAS tab goes on when the user leaves it, and quick switching gives one more`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val answer = CountDownLatch(1)
        container.openNas = {
            started.complete(Unit)
            answer.await()
            nas.connect()
        }
        val tab = scope.launch { container.nasTabOpened() }
        withTimeout(10_000) { started.await() }
        tab.cancel()
        repeat(5) { scope.launch { container.nasTabOpened() }.cancelAndJoin() }
        answer.countDown()

        val shown = until(onNas = 12)
        assertEquals(VerifyResult.Checked(checked = 12, missing = 0), shown.verifyResult)
        assertNotNull(shown.verifiedAt)
        delay(5_000)
        assertTrue("${nas.connects}", nas.connects in 1..2)
    }

    @Test
    fun `regression - ten phone deletes give one check, shown in Status, without a loss or a warning`() = runBlocking {
        (2..11).forEach(::phoneDelete)

        // The NAS copies stay: they are still found.
        val shown = until(onNas = 12)
        assertEquals(VerifyResult.Checked(checked = 12, missing = 0), shown.verifyResult)
        assertEquals(10, trashed.size)
        assertTrue(container.goneFiles.first().unseen.isEmpty())
        stays(connects = 1)
    }

    @Test
    fun `an undone delete gives no check`() = runBlocking {
        assertTrue(container.deletions.undo(phoneDelete(2)))
        stays(connects = 0)
        assertNull(status.state.value.verifyResult)
    }

    @Test
    fun `regression - a direct NAS delete gives one check, without the deleted file as a loss`() = runBlocking {
        container.deletions.schedule(DeletePlan(nasPath = "/photo/2.mp4", afterNas = AfterNasDelete.EXCLUDE))

        val shown = until(onNas = 11)
        assertFalse("/photo/2.mp4" in nas.files)
        assertEquals(VerifyResult.Checked(checked = 11, missing = 0), shown.verifyResult)
        stays(nas.connects)
    }

    /** The delete of file 2 waits in the queue: its phone file is in the trash. */
    private suspend fun queueDelete() {
        val uri = backedUp(2).uri
        val before = PhoneItemState(trashed = false, size = 3, modifiedAt = 1_000)
        trashed += uri
        db.files().forgetTrashed(listOf("media:2")) { true }
        val item = ArmItem(
            "/photo/2.mp4", Sha256.of(content(2)), 3, "clip2.mp4", 1, AfterNasDelete.BACK_UP_AGAIN, listOf(ArmMember("media:2", uri, "r", before)),
        )
        container.nasDeletes.arm("approval", settings.deleteScope(), listOf(item))
        container.nasDeletes.onTrashResult("r", ok = true, states = mapOf(uri to before.copy(trashed = true)))
    }

    @Test
    fun `regression - a failed delete of a last NAS copy starts the NAS delete queue again, but not an empty one`() = runBlocking {
        val works = WorkManager.getInstance(context)
        db.files().upsert(listOf(backedUp(3).copy(status = BackupStatus.PHONE_GONE)))
        // Not the file the user saw: it is kept, so no NAS check follows that could start the queue.
        val kept = DeletePlan(nasPath = "/photo/3.mp4", soleRef = "media:3", nasPin = NasPin(1, 1))
        assertTrue(container.deleteExecutor.execute(kept) is DeleteOutcome.Failed)
        delay(2_000)
        assertFalse(NasDeleteWorker.active(works).first())

        queueDelete()
        withTimeout(10_000) { NasDeleteWorker.active(works).first { it } }
        works.cancelAllWork().result.get()
        withTimeout(10_000) { NasDeleteWorker.active(works).first { !it } }

        assertTrue(container.deleteExecutor.execute(kept) is DeleteOutcome.Failed)
        withTimeout(10_000) { NasDeleteWorker.active(works).first { it } }
        assertTrue("/photo/3.mp4" in nas.files)
    }

    @Test
    fun `regression - the NAS delete queue starts again only after the last of several deletes of a last NAS copy`() = runBlocking {
        val works = WorkManager.getInstance(context)
        db.files().upsert((3..4).map { backedUp(it).copy(status = BackupStatus.PHONE_GONE) })
        queueDelete()
        withTimeout(10_000) { NasDeleteWorker.active(works).first { it } }
        works.cancelAllWork().result.get()
        withTimeout(10_000) { NasDeleteWorker.active(works).first { !it } }
        val ended = CopyOnWriteArrayList<String?>()
        scope.launch(Dispatchers.Unconfined) { container.deletions.executed.collect { ended += it.plan.nasPath } }

        // Not the files the user saw: both are kept, so no NAS check follows that could start the queue.
        fun delete(id: Int) = container.deletions.schedule(DeletePlan(nasPath = "/photo/$id.mp4", soleRef = "media:$id", nasPin = NasPin(1, 1)))
        delete(3)
        delay(3_000)
        delete(4)
        withTimeout(20_000) { NasDeleteWorker.active(works).first { it } }

        assertEquals(listOf("/photo/3.mp4", "/photo/4.mp4"), ended)
    }

    @Test
    fun `a run of the NAS delete queue gives one check, once no run is going on`() = runBlocking {
        queueDelete()
        val works = WorkManager.getInstance(context)
        NasDeleteWorker.enqueue(works, unmetered = false)
        withTimeout(10_000) { NasDeleteWorker.active(works).first { it } }

        assertEquals(1, container.nasDeleteRunner().run().ended)
        assertFalse("/photo/2.mp4" in nas.files)
        stays(nas.connects)
        assertNull(status.state.value.verifyResult)

        works.cancelAllWork().result.get()
        assertEquals(VerifyResult.Checked(checked = 11, missing = 0), until(onNas = 11).verifyResult)
        stays(nas.connects)
    }

    @Test
    fun `the app checks by itself only with a NAS, on an allowed network and without an app update`() = runBlocking {
        assertTrue(container.mayCheckNas())

        assertNotNull(container.operations.tryHold(UpdateHold.Kind.GRANT, 0))
        assertFalse(container.mayCheckNas())
        container.operations.releaseGrant()
        assertTrue(container.mayCheckNas())

        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, ShadowNetworkCapabilities.newInstance())
        repository.save(settings.copy(wifiOnly = true))
        assertFalse(container.mayCheckNas())
        repository.save(settings.copy(chargingOnly = true))
        assertTrue(container.mayCheckNas())

        repository.save(NasSettings())
        assertFalse(container.mayCheckNas())
    }
}
