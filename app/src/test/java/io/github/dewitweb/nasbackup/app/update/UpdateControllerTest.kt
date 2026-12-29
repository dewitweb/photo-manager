// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class UpdateControllerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val store by lazy { PreferenceDataStoreFactory.create(scope = scope.backgroundScope) { tmp.root.resolve("settings.preferences_pb") } }

    private val apkBytes = byteArrayOf(1, 2, 3, 4, 5)
    private var latestCode = 2L
    private val assetUrl get() = "${UpdateSource.DOWNLOAD_PREFIX}v$latestCode/nas-backup-0.$latestCode.0-$latestCode.apk"
    private val requests = mutableListOf<String>()

    private val transport = HttpTransport { url, _ ->
        requests += url.toString()
        val body = when (url.toString()) {
            UpdateSource.LATEST_URL -> JSONObject().put("tag_name", "v$latestCode").put("draft", false).put("prerelease", false)
                .put("assets", JSONArray().put(JSONObject().put("name", "nas-backup-0.$latestCode.0-$latestCode.apk").put("size", apkBytes.size).put("browser_download_url", assetUrl)))
                .toString().toByteArray()
            assetUrl -> apkBytes
            else -> error("unexpected $url")
        }
        val stream = ByteArrayInputStream(body)
        HttpResponse(200, { null }, if (url.toString() == assetUrl) DuringRead(stream) else stream)
    }

    private inner class FakePlatform : UpdatePlatform {
        var facts = InstalledFacts("io.github.dewitweb.nasbackup", 1, setOf("key"), 35, debugBuild = false)
        var apk: ApkFacts? = null
        var canInstall = true
        val sessions = mutableSetOf<Int>()
        val abandoned = mutableListOf<Int>()
        var holdAtCommit: UpdateHold? = null
        private var next = 10

        override fun installed() = facts
        override fun archive(apk: File) = this.apk ?: ApkFacts(facts.packageName, latestCode, 30, facts.signers)
        override fun canRequestInstalls() = canInstall
        override fun commit(apk: File, onSession: (Int) -> Unit): Int {
            val id = next++
            sessions += id
            onSession(id)
            holdAtCommit = gate.current()
            return id
        }
        /** False: Android ignores the abandon (e.g. the install already runs) and keeps the session. */
        var abandonWorks = true
        var queryFails = false

        override fun ownedSessions(): Set<Int> {
            if (queryFails) throw SecurityException("cannot ask")
            return sessions.toSet()
        }

        override fun abandon(sessionId: Int) {
            abandoned += sessionId
            if (abandonWorks) sessions -= sessionId
        }
    }

    /** Runs [duringDownload] once, while the APK is being written. */
    private var duringDownload: () -> Unit = {}

    private inner class DuringRead(private val inner: ByteArrayInputStream) : java.io.InputStream() {
        private var done = false

        override fun read() = inner.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!done) {
                done = true
                duringDownload()
            }
            return inner.read(b, off, len)
        }
    }

    private var now = 1_000L
    private val platform = FakePlatform()
    private val downloader by lazy { ApkDownloader(TrustedFetcher(transport), tmp.root.resolve("update")) }
    private val holdFile by lazy { tmp.root.resolve("hold") }

    /** Like the app's gate: Android's list of this app's sessions decides; a failed query counts as unknown. */
    private fun newGate() = OperationGate(holdFile, clock = { now }, ownedSessions = {
        try {
            platform.ownedSessions()
        } catch (_: SecurityException) {
            null
        }
    })

    private val gate by lazy { newGate() }
    private val prefs by lazy { UpdatePrefs(store) }
    private val controller by lazy {
        UpdateController(prefs, UpdateChecker(TrustedFetcher(transport)) { platform.facts.versionCode }, downloader, platform, gate, scope.backgroundScope, dispatcher)
    }

    @Test
    fun `the background check only reads release information, notifies once per version and stays off when disabled`() = scope.runTest {
        val release = controller.backgroundCheck()
        assertEquals(2L, release?.versionCode)
        assertEquals(listOf(UpdateSource.LATEST_URL), requests)
        assertFalse(downloader.apk.exists())
        assertEquals(2L, prefs.current().latest?.versionCode)
        assertNull("notified once", controller.backgroundCheck())

        latestCode = 3
        controller.dismiss(3)
        advanceUntilIdle()
        assertNull("a dismissed version is not notified", controller.backgroundCheck())

        requests.clear()
        controller.setAutoCheck(false)
        assertNull(controller.backgroundCheck())
        assertTrue("no contact with GitHub when switched off", requests.isEmpty())
        assertTrue(platform.sessions.isEmpty())
    }

    @Test
    fun `later hides the popup for that version only and the settings still offer it`() = scope.runTest {
        controller.checkNow()
        advanceUntilIdle()
        val stored = prefs.current()
        assertTrue(shouldOffer(stored, 1, UpdatePhase.Idle))
        assertFalse(shouldOffer(stored, 1, UpdatePhase.Installing))
        controller.dismiss(2)
        advanceUntilIdle()
        assertFalse(shouldOffer(prefs.current(), 1, UpdatePhase.Idle))
        assertEquals(2L, prefs.current().newer(1)?.versionCode)
        assertFalse(shouldOffer(prefs.current(), 2, UpdatePhase.Idle))
        latestCode = 3
        controller.checkNow()
        advanceUntilIdle()
        assertTrue("a newer version is offered again", shouldOffer(prefs.current(), 1, UpdatePhase.Idle))
    }

    @Test
    fun `an agreed install downloads, checks, holds the gate and hands over once to the visible screen`() = scope.runTest {
        controller.checkNow()
        advanceUntilIdle()
        controller.startInstall()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Installing, controller.phase.value)
        assertEquals(UpdateHold.Kind.INSTALL, platform.holdAtCommit?.kind)
        val session = platform.sessions.single()
        assertEquals(session, gate.current()?.sessionId)
        assertNull("no backup, restore, delete or import starts now", gate.tryEnter())

        controller.onInstallStatus(99, PackageInstaller.STATUS_FAILURE_ABORTED, null)
        assertEquals("another session is ignored", UpdatePhase.Installing, controller.phase.value)

        val confirm = Intent("confirm")
        controller.onInstallStatus(session, PackageInstaller.STATUS_PENDING_USER_ACTION, confirm)
        assertEquals(confirm, controller.userAction.value)
        assertEquals(confirm, controller.takeUserAction())
        assertNull("a recreated screen does not start it again", controller.userAction.value)

        platform.sessions -= session
        controller.onInstallStatus(session, PackageInstaller.STATUS_FAILURE_ABORTED, null)
        assertEquals(UpdatePhase.Failed(UpdateProblem.INSTALL_ABORTED), controller.phase.value)
        assertNull(gate.current())
        assertFalse(downloader.apk.exists())
        assertNotNull(gate.tryEnter())
    }

    @Test
    fun `without the install permission nothing is downloaded and after granting the agreed install continues`() = scope.runTest {
        controller.checkNow()
        advanceUntilIdle()
        platform.canInstall = false
        controller.startInstall()
        advanceUntilIdle()
        assertEquals(UpdatePhase.NeedsPermission, controller.phase.value)
        assertFalse(assetUrl in requests)

        assertTrue(controller.beforePermissionScreen())
        assertNull("the grant can stop the app: no work starts meanwhile", gate.tryEnter())
        platform.canInstall = true
        controller.onResumed()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Installing, controller.phase.value)
        assertEquals(UpdateHold.Kind.INSTALL, gate.current()?.kind)
    }

    @Test
    fun `running work is never stopped and the install and the permission screen wait`() = scope.runTest {
        controller.checkNow()
        advanceUntilIdle()
        val work = gate.tryEnter()!!
        controller.startInstall()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Busy, controller.phase.value)
        assertTrue(platform.sessions.isEmpty())
        assertFalse(controller.beforePermissionScreen())

        work.close()
        controller.startInstall()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Installing, controller.phase.value)
        assertEquals("the checked download is reused", 1, requests.count { it == assetUrl })
    }

    @Test
    fun `a wrong signer or a debug build is refused before anything is installed`() = scope.runTest {
        controller.checkNow()
        advanceUntilIdle()
        platform.apk = ApkFacts(platform.facts.packageName, 2, 30, setOf("other key"))
        controller.startInstall()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Failed(UpdateProblem.SIGNER_MISMATCH), controller.phase.value)
        assertFalse(downloader.apk.exists())
        assertTrue(platform.sessions.isEmpty())
        assertNull(gate.current())

        controller.acknowledge()
        requests.clear()
        platform.facts = platform.facts.copy(debugBuild = true)
        controller.startInstall()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Failed(UpdateProblem.DEBUG_BUILD), controller.phase.value)
        assertTrue(requests.isEmpty())
        assertTrue(platform.abandoned.isEmpty())
    }

    @Test
    fun `a debug build gets the debug message even when its version is not older than the release`() = scope.runTest {
        platform.facts = platform.facts.copy(versionCode = latestCode, debugBuild = true)
        controller.checkNow()
        advanceUntilIdle()
        controller.startInstall()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Failed(UpdateProblem.DEBUG_BUILD), controller.phase.value)
        assertFalse(requests.contains(assetUrl))
        assertTrue(platform.sessions.isEmpty())
    }

    @Test
    fun `a test build makes no background check and notifies nothing`() = scope.runTest {
        platform.facts = platform.facts.copy(debugBuild = true)
        assertTrue(controller.debugBuild)
        assertNull(controller.backgroundCheck())
        assertTrue("no contact with GitHub in a test build", requests.isEmpty())
    }

    @Test
    fun `cancel abandons a waiting install and frees the gate`() = scope.runTest {
        controller.checkNow()
        advanceUntilIdle()
        controller.startInstall()
        advanceUntilIdle()
        val session = platform.sessions.single()
        controller.cancel()
        assertEquals(listOf(session), platform.abandoned)
        assertEquals(UpdatePhase.Idle, controller.phase.value)
        assertNotNull(gate.tryEnter())
    }

    @Test
    fun `an install left by an earlier process is abandoned and does not make a new attempt busy`() = scope.runTest {
        newGate().apply {
            val hold = tryHold(UpdateHold.Kind.INSTALL, 2)!!
            platform.sessions += 5
            attachSession(hold, 5)
        }
        controller.checkNow()
        advanceUntilIdle()
        controller.startInstall()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Installing, controller.phase.value)
        assertEquals(listOf(5), platform.abandoned)
        assertEquals(platform.sessions.single(), gate.current()?.sessionId)

        // Real work still makes it wait.
        controller.cancel()
        val work = gate.tryEnter()!!
        controller.startInstall()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Busy, controller.phase.value)
        work.close()
    }

    /** Starts an agreed install up to Android asking the user; returns its session. */
    private suspend fun kotlinx.coroutines.test.TestScope.installUntilConfirm(): Int {
        controller.checkNow()
        advanceUntilIdle()
        controller.startInstall()
        advanceUntilIdle()
        val session = gate.current()!!.sessionId
        controller.onInstallStatus(session, PackageInstaller.STATUS_PENDING_USER_ACTION, Intent("confirm"))
        return session
    }

    @Test
    fun `regression - a confirmation near the old time limit keeps backups and restores out while Android has the session`() = scope.runTest {
        val session = installUntilConfirm()
        now += 29 * 60_000L + 50_000
        assertNotNull("the user can still confirm", controller.takeUserAction())
        now += 11_000 + 24 * 60 * 60_000L
        assertNull("backup and restore stay out", gate.tryEnter())
        assertNull(newGate().tryEnter())
        assertTrue(platform.abandoned.isEmpty())

        platform.sessions -= session
        assertNotNull("Android ended the session", gate.tryEnter())
    }

    @Test
    fun `when Android keeps the session after stop, the gate stays closed and says why`() = scope.runTest {
        val session = installUntilConfirm()
        platform.abandonWorks = false
        controller.cancel()
        assertEquals(listOf(session), platform.abandoned)
        assertEquals(UpdatePhase.Failed(UpdateProblem.INSTALL_PENDING), controller.phase.value)
        assertNull(gate.tryEnter())

        platform.queryFails = true
        platform.sessions -= session
        controller.cancel()
        assertNull("Android cannot be asked: still closed", gate.tryEnter())

        platform.queryFails = false
        assertNotNull("removed later by Android: work may start", gate.tryEnter())
    }

    @Test
    fun `a final status does not end the hold while Android still has the session`() = scope.runTest {
        val session = installUntilConfirm()
        controller.onInstallStatus(session, PackageInstaller.STATUS_FAILURE, null)
        assertEquals(UpdatePhase.Failed(UpdateProblem.INSTALL_FAILED), controller.phase.value)
        assertNull(gate.tryEnter())
        platform.sessions -= session
        assertNotNull(gate.tryEnter())
    }

    @Test
    fun `a new install never replaces an own session that cannot be stopped`() = scope.runTest {
        val session = installUntilConfirm()
        platform.abandonWorks = false
        val again = UpdateController(prefs, UpdateChecker(TrustedFetcher(transport)) { platform.facts.versionCode }, downloader, platform, newGate(), backgroundScope, dispatcher)
        requests.clear()
        again.startInstall()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Failed(UpdateProblem.INSTALL_PENDING), again.phase.value)
        assertEquals(setOf(session), platform.sessions)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `a late status of an older session does not touch the newer install`() = scope.runTest {
        val first = installUntilConfirm()
        platform.sessions -= first
        controller.onInstallStatus(first, PackageInstaller.STATUS_FAILURE_ABORTED, null)
        controller.acknowledge()
        controller.startInstall()
        advanceUntilIdle()
        val second = gate.current()!!.sessionId
        assertTrue(second != first)

        controller.onInstallStatus(first, PackageInstaller.STATUS_FAILURE, null)
        controller.onInstallStatus(first, PackageInstaller.STATUS_SUCCESS, null)
        assertEquals(UpdatePhase.Installing, controller.phase.value)
        assertEquals(second, gate.current()?.sessionId)
        assertNull(gate.tryEnter())
    }

    private fun recreated() =
        UpdateController(prefs, UpdateChecker(TrustedFetcher(transport)) { platform.facts.versionCode }, downloader, platform, newGate(), scope.backgroundScope, dispatcher)

    @Test
    fun `a new process takes the confirmation of the saved session and ignores other sessions`() = scope.runTest {
        controller.checkNow()
        advanceUntilIdle()
        controller.startInstall()
        advanceUntilIdle()
        val session = gate.current()!!.sessionId
        val again = recreated()

        again.onInstallStatus(session + 1, PackageInstaller.STATUS_PENDING_USER_ACTION, Intent("stale"))
        again.onInstallStatus(session + 1, PackageInstaller.STATUS_FAILURE_ABORTED, null)
        assertNull(again.userAction.value)
        assertEquals(UpdatePhase.Idle, again.phase.value)

        val confirm = Intent("confirm")
        again.onInstallStatus(session, PackageInstaller.STATUS_PENDING_USER_ACTION, confirm)
        assertEquals(UpdatePhase.Installing, again.phase.value)
        assertEquals(confirm, again.takeUserAction())
        assertNull(gate.tryEnter())

        platform.sessions -= session
        again.onInstallStatus(session, PackageInstaller.STATUS_FAILURE_ABORTED, null)
        assertEquals(UpdatePhase.Failed(UpdateProblem.INSTALL_ABORTED), again.phase.value)
        assertNotNull(gate.tryEnter())
    }

    @Test
    fun `an install still open at Android is shown with stop when the app opens, also after later`() = scope.runTest {
        val session = installUntilConfirm()
        controller.dismiss(2)
        advanceUntilIdle()
        val again = recreated()
        assertEquals(UpdatePhase.Idle, again.phase.value)

        again.onResumed()
        assertEquals(UpdatePhase.Failed(UpdateProblem.INSTALL_PENDING), again.phase.value)
        assertTrue("nothing is installed or abandoned by opening the app", platform.abandoned.isEmpty())
        assertNull(again.userAction.value)

        again.cancel()
        assertEquals(listOf(session), platform.abandoned)
        assertEquals(UpdatePhase.Idle, again.phase.value)
        assertNotNull(gate.tryEnter())
    }

    @Test
    fun `an own session without a saved hold is shown when the app opens`() = scope.runTest {
        platform.sessions += 7
        val again = recreated()
        again.onResumed()
        assertEquals(UpdatePhase.Failed(UpdateProblem.INSTALL_PENDING), again.phase.value)
        assertNull(gate.tryEnter())
    }

    @Test
    fun `a cleanup never removes a download in progress`() = scope.runTest {
        controller.checkNow()
        advanceUntilIdle()
        var cleared: Boolean? = null
        duringDownload = { cleared = downloader.clear() }
        controller.startInstall()
        advanceUntilIdle()
        assertEquals(false, cleared)
        assertEquals(UpdatePhase.Installing, controller.phase.value)
        assertTrue(downloader.apk.isFile)
    }
}
