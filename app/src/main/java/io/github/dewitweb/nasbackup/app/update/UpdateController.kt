// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Where the user-started update is; [Idle] when nothing runs. */
sealed interface UpdatePhase {
    data object Idle : UpdatePhase
    data object Checking : UpdatePhase

    /** The user must allow "install unknown apps" for this app first. */
    data object NeedsPermission : UpdatePhase
    data class Downloading(val done: Long, val total: Long) : UpdatePhase
    data object Verifying : UpdatePhase

    /** A backup, restore, delete or database import runs; the install waits until the user tries again. */
    data object Busy : UpdatePhase

    /** Handed to Android; it asks the user to confirm and installs. */
    data object Installing : UpdatePhase
    data class Failed(val problem: UpdateProblem) : UpdatePhase
}

/**
 * The store-free update flow. Checking only reads release information; downloading and installing only start from
 * [startInstall], which the screens call after the user explicitly agreed. App-scoped, so it survives the screen being
 * recreated. Android's own confirmation is shown through [userAction] by the visible activity.
 */
class UpdateController(
    private val prefs: UpdatePrefs,
    private val checker: UpdateChecker,
    private val downloader: ApkDownloader,
    private val platform: UpdatePlatform,
    private val gate: OperationGate,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _phase = MutableStateFlow<UpdatePhase>(UpdatePhase.Idle)
    val phase: StateFlow<UpdatePhase> = _phase.asStateFlow()

    private val _userAction = MutableStateFlow<Intent?>(null)

    /** Android's install confirmation, to be started by the visible activity; see [takeUserAction]. */
    val userAction: StateFlow<Intent?> = _userAction.asStateFlow()

    /** The install session [userAction] belongs to. */
    @Volatile
    private var actionSession = UpdateHold.NO_SESSION

    /** The session this process committed last; statuses of other sessions are stale and ignored. */
    @Volatile
    private var ownSession = UpdateHold.NO_SESSION

    val stored = prefs.state

    private val lock = Any()
    private var job: Job? = null

    private val installedFacts by lazy { platform.installed() }

    /** The installed version code; it only changes with a new process. */
    val installedCode: Long by lazy { installedFacts.versionCode }

    /** A test (debug) build gets no official updates. */
    val debugBuild: Boolean by lazy { installedFacts.debugBuild }

    /** Background check: only reads release information and saves it. Returns a release to notify about once, or null. */
    suspend fun backgroundCheck(): ReleaseInfo? = withContext(io) {
        val before = prefs.current()
        if (!before.autoCheck || debugBuild) return@withContext null
        val result = checker.check()
        prefs.recordCheck(clock(), result)
        val release = (result as? CheckResult.Available)?.release ?: return@withContext null
        if (release.versionCode <= before.notifiedCode || release.versionCode == before.dismissedCode) return@withContext null
        prefs.markNotified(release.versionCode)
        release
    }

    /** Manual check from the settings. */
    fun checkNow() = launch(UpdatePhase.Checking) {
        prefs.recordCheck(clock(), checker.check())
        _phase.value = UpdatePhase.Idle
    }

    suspend fun setAutoCheck(enabled: Boolean) = prefs.setAutoCheck(enabled)

    /** "Later" in the popup: no popup again for [code]; the settings still offer it. */
    fun dismiss(code: Long) {
        scope.launch(io) { prefs.dismiss(code) }
    }

    /**
     * The user agreed: download, verify and hand the APK to Android. Reuses a verified download of the same version.
     * An install of this app that is still left (for example from a process that stopped while Android asked the user)
     * is abandoned first; it is not counted as running work.
     */
    fun startInstall() {
        if (_phase.value == UpdatePhase.Installing) return
        launch(UpdatePhase.Verifying) { install() }
    }

    private suspend fun CoroutineScope.install() {
        _userAction.value = null
        if (!endLeftoverInstall()) return
        val installed = platform.installed()
        if (installed.debugBuild) return fail(UpdateProblem.DEBUG_BUILD)
        val release = prefs.current().latest
        if (release == null || release.versionCode <= installedCode) return fail(UpdateProblem.NOT_NEWER)
        if (!platform.canRequestInstalls()) {
            _phase.value = UpdatePhase.NeedsPermission
            return
        }
        val ready = downloader.apk.takeIf { it.isFile && ApkChecks.verify(platform.archive(it), release.versionCode, installed) == null }
        val apk = ready ?: run {
            _phase.value = UpdatePhase.Downloading(0, release.assetSize)
            val file = downloader.download(release, progress = { done, total -> _phase.value = UpdatePhase.Downloading(done, total) }) {
                ensureActive()
            }
            _phase.value = UpdatePhase.Verifying
            ApkChecks.verify(platform.archive(file), release.versionCode, installed)?.let {
                downloader.clear()
                return fail(it)
            }
            file
        }
        val hold = gate.tryHold(UpdateHold.Kind.INSTALL, release.versionCode) ?: return blocked()
        try {
            platform.commit(apk) { id ->
                ownSession = id
                gate.attachSession(hold, id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Cannot start the install", e)
            return fail(UpdateProblem.INSTALL_FAILED)
        } finally {
            // From now on the hold ends only when Android reports no session of this app.
            gate.handedOver(hold)
        }
        _phase.value = UpdatePhase.Installing
    }

    /**
     * An install of this app that is still open at Android (for example from a process that stopped while Android
     * asked the user) is abandoned before a new attempt. True when the gate is free of it afterwards; otherwise the
     * attempt stops with [UpdateProblem.INSTALL_PENDING], because Android may still install it.
     */
    private fun endLeftoverInstall(): Boolean {
        val hold = gate.current() ?: return true
        if (hold.kind == UpdateHold.Kind.GRANT) {
            // The user is in the app again, so the permission screen is closed.
            gate.releaseGrant()
            if (gate.current() == null) return true
            blocked()
            return false
        }
        abandonOwnedSessions()
        if (gate.current() == null) return true
        fail(UpdateProblem.INSTALL_PENDING)
        return false
    }

    /** The gate is closed: by an install still open at Android, or by running work. */
    private fun blocked() {
        _phase.value = if (gate.current()?.kind == UpdateHold.Kind.INSTALL) UpdatePhase.Failed(UpdateProblem.INSTALL_PENDING) else UpdatePhase.Busy
    }

    /** Asks Android to abandon this app's install sessions; whether they are gone is checked afterwards by the gate. */
    private fun abandonOwnedSessions() {
        val sessions = try {
            platform.ownedSessions()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Cannot list the install sessions", e)
            return
        }
        sessions.forEach(platform::abandon)
    }

    /**
     * Before the activity opens Android's "install unknown apps" screen. On Android 11 granting it stops the app, so
     * work must not start meanwhile: false (and [UpdatePhase.Busy]) when work runs now.
     */
    fun beforePermissionScreen(): Boolean {
        val held = try {
            gate.tryHold(UpdateHold.Kind.GRANT, 0) != null
        } catch (_: UpdateException) {
            false
        }
        if (!held) blocked()
        return held
    }

    /** The activity is visible again: a permission screen is closed. With the permission, the agreed install continues. */
    fun onResumed() {
        gate.releaseGrant()
        val hold = gate.current()
        if (_phase.value == UpdatePhase.Installing && hold?.kind != UpdateHold.Kind.INSTALL) {
            // Android has no session of this app any more; its confirmation is no longer valid.
            _userAction.value = null
            _phase.value = UpdatePhase.Idle
        }
        val shown = _phase.value
        if (hold?.kind == UpdateHold.Kind.INSTALL && (shown == UpdatePhase.Idle || shown == UpdatePhase.Busy) && !isRunning()) {
            // An install still open at Android (for example from a process that stopped, or a confirmation left with
            // Home) blocks work: show it with Stop, also when the offer was dismissed. Nothing is installed by this.
            fail(UpdateProblem.INSTALL_PENDING)
        }
        if (hold == null && _phase.value == UpdatePhase.Idle && !isRunning()) downloader.clear()
        if (_phase.value == UpdatePhase.NeedsPermission && platform.canRequestInstalls()) {
            _phase.value = UpdatePhase.Idle
            startInstall()
        }
    }

    /**
     * A status from Android for [sessionId]. Only the current install session counts (see [isCurrentSession]); a
     * status never ends the hold itself: that happens once Android reports no session of this app (see [OperationGate]).
     */
    fun onInstallStatus(sessionId: Int, status: Int, confirm: Intent?) {
        if (!isCurrentSession(sessionId)) {
            Log.w(TAG, "Status $status for an unknown or older install session")
            return
        }
        ownSession = sessionId
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            if (confirm == null) {
                stopInstall(sessionId, UpdateProblem.INSTALL_FAILED)
            } else {
                actionSession = sessionId
                _userAction.value = confirm
                _phase.value = UpdatePhase.Installing
            }
            return
        }
        // A final status: Android usually removed the session already. The hold itself ends only through the gate.
        ownSession = UpdateHold.NO_SESSION
        _userAction.value = null
        _phase.value = UpdateInstallReceiver.problemOf(status)?.let(UpdatePhase::Failed) ?: UpdatePhase.Idle
        if (gate.current() == null) downloader.clear()
    }

    /**
     * The session this process committed last; in a new process (the old one stopped after committing) the session in
     * the saved hold, or one Android still lists for this app. Statuses of other sessions are stale.
     */
    private fun isCurrentSession(sessionId: Int): Boolean {
        if (sessionId == UpdateHold.NO_SESSION) return false
        val own = ownSession
        if (own != UpdateHold.NO_SESSION) return sessionId == own
        val saved = gate.saved()
        if (saved?.kind == UpdateHold.Kind.INSTALL && saved.sessionId == sessionId) return true
        return try {
            sessionId in platform.ownedSessions()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Cannot list the install sessions", e)
            false
        }
    }

    /**
     * The activity takes [userAction] to start it; it is not started again after the screen is recreated. Null when
     * the confirmation belongs to an install that has ended meanwhile: such a stale confirmation is never shown.
     */
    fun takeUserAction(): Intent? {
        val intent = _userAction.value ?: return null
        _userAction.value = null
        val hold = gate.current()
        if (hold?.kind == UpdateHold.Kind.INSTALL && hold.sessionId == actionSession) return intent
        Log.w(TAG, "Confirmation for an ended install session ignored")
        if (_phase.value == UpdatePhase.Installing) _phase.value = UpdatePhase.Idle
        return null
    }

    /** Android's confirmation could not be shown: the install stops. */
    fun userActionFailed() {
        _userAction.value = null
        stopInstall(actionSession, UpdateProblem.INSTALL_FAILED)
    }

    /**
     * Stops a waiting install or download; nothing is installed by this app afterwards. When Android still has the
     * session, the gate stays closed and [UpdateProblem.INSTALL_PENDING] is shown.
     */
    fun cancel() {
        synchronized(lock) { job?.cancel() }
        _userAction.value = null
        abandonOwnedSessions()
        if (gate.current()?.kind == UpdateHold.Kind.INSTALL) {
            fail(UpdateProblem.INSTALL_PENDING)
        } else {
            downloader.clear()
            _phase.value = UpdatePhase.Idle
        }
    }

    /** Closes a shown problem. */
    fun acknowledge() {
        if (_phase.value is UpdatePhase.Failed || _phase.value == UpdatePhase.Busy || _phase.value == UpdatePhase.NeedsPermission) {
            gate.releaseGrant()
            _phase.value = UpdatePhase.Idle
        }
    }

    private fun stopInstall(sessionId: Int, problem: UpdateProblem) {
        _userAction.value = null
        if (sessionId != UpdateHold.NO_SESSION) platform.abandon(sessionId)
        if (gate.current()?.kind == UpdateHold.Kind.INSTALL) {
            fail(UpdateProblem.INSTALL_PENDING)
        } else {
            downloader.clear()
            fail(problem)
        }
    }

    private fun isRunning() = synchronized(lock) { job?.isActive == true }

    private fun fail(problem: UpdateProblem) {
        _phase.value = UpdatePhase.Failed(problem)
    }

    /** Starts [block] unless another update step runs. Expected failures become [UpdatePhase.Failed]. */
    private fun launch(start: UpdatePhase, block: suspend CoroutineScope.() -> Unit) {
        synchronized(lock) {
            if (job?.isActive == true) return
            _phase.value = start
            job = scope.launch(io) {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: UpdateException) {
                    fail(e.problem)
                } catch (e: IOException) {
                    Log.w(TAG, "Update step failed", e)
                    fail(UpdateProblem.UNAVAILABLE)
                }
            }
        }
    }

    private companion object {
        const val TAG = "NasBackupUpdate"
    }
}
