// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The NAS, account and folders a NAS check with these settings is about; null when they are not complete. */
internal fun NasSettings.checkScope(): String? = if (problems().isEmpty()) {
    try {
        deleteScope()
    } catch (_: IllegalArgumentException) {
        null
    }
} else {
    null
}

/** A complete NAS check ([VerifyResult.Checked]) of [scope] that ended at [endedAt]; [number] is its place among all started checks. */
class CompleteNasCheck(val check: NasCheck, val scope: String, val number: Long, val endedAt: Long)

/**
 * Every NAS check of the process, whatever started it. Checks run one at a time, so a complete one is never replaced by
 * an older one. A check that failed goes to its caller only. A check is not kept when the NAS, account or folders were
 * other ones or changed during it, and is forgotten when they change; [settings] is collected in [scope] for that.
 */
class NasCheckRuns(
    settings: Flow<NasSettings>,
    scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val verify: suspend (NasSettings) -> NasCheck,
) {
    private data class Target(val scope: String?, val changes: Long)

    private val lock = Any()
    private val turn = Mutex()
    private val target = MutableStateFlow<Target?>(null)
    private val _latest = MutableStateFlow<CompleteNasCheck?>(null)

    /** The newest complete check of the NAS that is set up now. */
    val latest: StateFlow<CompleteNasCheck?> = _latest.asStateFlow()

    /** How many checks started. */
    @Volatile
    var started = 0L
        private set

    init {
        scope.launch {
            settings.collect { current ->
                val now = current.checkScope()
                synchronized(lock) {
                    val before = target.value
                    if (before == null || before.scope != now) {
                        target.value = Target(now, (before?.changes ?: 0L) + 1)
                        _latest.value = null
                    }
                }
            }
        }
    }

    suspend fun run(settings: NasSettings): NasCheck = turn.withLock {
        val before = target.filterNotNull().first()
        val number = ++started
        val check = verify(settings)
        val endedAt = clock()
        val checked = settings.checkScope()
        if (check.result is VerifyResult.Checked && checked != null) {
            synchronized(lock) {
                if (before.scope == checked && target.value == before) _latest.value = CompleteNasCheck(check, checked, number, endedAt)
            }
        }
        check
    }

    /** Whether a check that started after the first [count] checks is complete. */
    fun completeAfter(count: Long): Boolean = (latest.value?.number ?: 0L) > count
}
