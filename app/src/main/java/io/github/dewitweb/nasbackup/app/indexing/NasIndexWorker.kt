// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.dewitweb.nasbackup.app.NasBackupApp
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class NasIndexWorker(context: Context, params: WorkerParameters, private val deps: Dependencies) : CoroutineWorker(context, params) {
    constructor(context: Context, params: WorkerParameters) :
        this(context, params, (context.applicationContext as NasBackupApp).container.nasIndexWorkerDependencies())

    interface Dependencies {
        val dao: NasIndexDao
        fun current(binding: NasIndexBinding): Boolean
        fun conditionsMet(): Boolean
        suspend fun connect(binding: NasIndexBinding): RemoteFs
        fun tryEnterWork(): AutoCloseable?
        fun foreground(): ForegroundInfo
        suspend fun <T> underNasLock(block: suspend () -> T): T
        /** Atomically protects listed files and checkpoints under the shared NAS mutation mutex. */
        suspend fun saveFolder(id: String, binding: NasIndexBinding, attempt: String, folder: NasIndexFolder): Boolean
        /** Publishes only while the same binding and protected path remain current. */
        suspend fun saveFile(id: String, binding: NasIndexBinding, attempt: String, file: NasIndexFile): Boolean
        suspend fun startForeground(worker: CoroutineWorker) = worker.setForeground(foreground())
        val stallMillis: Long get() = 60_000
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(KEY_RUN) ?: return@withContext Result.failure()
        val generation = inputData.getLong(KEY_GENERATION, Long.MIN_VALUE)
        val ticket = deps.tryEnterWork() ?: return@withContext Result.retry()
        ticket.use {
            val attempt = UUID.randomUUID().toString()
            if (deps.dao.claim(id, generation, attempt) != 1) return@use Result.success()
            val run = deps.dao.run(id) ?: return@use Result.success()
            val binding = run.binding()
            if (!deps.current(binding) || !deps.conditionsMet()) {
                deps.dao.pauseAttempt(id, generation, attempt, "UNAVAILABLE")
                return@use Result.success()
            }
            try {
                deps.startForeground(this@NasIndexWorker)
                val remote = deps.connect(binding)
                watched(remote, id, binding, attempt)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                deps.dao.pauseAttempt(id, generation, attempt, "UNREADABLE")
            } catch (_: IllegalStateException) {
                deps.dao.pauseAttempt(id, generation, attempt, "UNAVAILABLE")
            }
            Result.success()
        }
    }

    private suspend fun watched(remote: RemoteFs, id: String, binding: NasIndexBinding, attempt: String) = coroutineScope {
        val last = AtomicLong(System.nanoTime())
        val publishing = AtomicBoolean(false)
        suspend fun publish(block: suspend () -> Boolean): Boolean {
            publishing.set(true)
            return try { block() } finally { last.set(System.nanoTime()); publishing.set(false) }
        }
        val work = async(Dispatchers.IO) {
            var lastReport = 0L
            val scan = NasIndexScan(
                remote, binding,
                current = { deps.current(it) && deps.conditionsMet() && deps.dao.active(id, it, attempt) },
                checkCancelled = {
                    last.set(System.nanoTime())
                    if (isStopped) throw CancellationException("Index stopped")
                },
                progress = { done, total ->
                    val now = System.nanoTime()
                    last.set(now)
                    if (done == total || now - lastReport >= 250_000_000L) {
                        lastReport = now
                        setProgressAsync(workDataOf(KEY_BYTES to done, KEY_TOTAL_BYTES to total))
                    }
                },
            )
            while (true) {
                last.set(System.nanoTime())
                if (!deps.current(binding) || !deps.conditionsMet()) {
                    deps.dao.pauseAttempt(id, binding.generation, attempt, "UNAVAILABLE")
                    break
                }
                if (!deps.dao.active(id, binding, attempt)) break
                val pending = deps.dao.next(id)
                if (pending == null) {
                    if (deps.current(binding) && deps.conditionsMet()) deps.dao.finish(id, binding, attempt)
                    else deps.dao.pauseAttempt(id, binding.generation, attempt, "UNAVAILABLE")
                    break
                }
                val saved = when (pending.kind) {
                    "DIR" -> publish {
                        deps.underNasLock {
                            last.set(System.nanoTime())
                            publishing.set(false)
                            val result = try { scan.listFolder(pending.path) } finally { publishing.set(true) }
                            when (result) {
                                is NasIndexResult.Done -> deps.saveFolder(id, binding, attempt, result.value)
                                is NasIndexResult.Incomplete -> {
                                    deps.dao.pauseAttempt(id, binding.generation, attempt, result.problem.name)
                                    false
                                }
                            }
                        }
                    }
                    "FILE" -> when (val result = scan.hashFile(pending.path)) {
                        is NasIndexResult.Done -> publish { deps.saveFile(id, binding, attempt, result.value) }
                        is NasIndexResult.Incomplete -> {
                            deps.dao.pauseAttempt(id, binding.generation, attempt, result.problem.name)
                            false
                        }
                    }
                    else -> {
                        deps.dao.pauseAttempt(id, binding.generation, attempt, "UNAVAILABLE")
                        false
                    }
                }
                if (!saved) {
                    if (!deps.current(binding) || !deps.conditionsMet()) deps.dao.pauseAttempt(id, binding.generation, attempt, "UNAVAILABLE")
                    break
                }
            }
        }
        val watchdog = launch(Dispatchers.Default) {
            val every = (deps.stallMillis / 4).coerceIn(1, 1_000)
            while (isActive) {
                delay(every)
                if (!publishing.get() && (System.nanoTime() - last.get()) / 1_000_000 > deps.stallMillis) {
                    runCatching { remote.close() }
                    break
                }
            }
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            runCatching { remote.close() }
            throw e
        } finally {
            watchdog.cancelAndJoin()
            runCatching { remote.close() }
        }
    }

    companion object {
        const val KEY_RUN = "nas_index_run"
        const val KEY_GENERATION = "nas_index_generation"
        const val KEY_BYTES = "nas_index_bytes"
        const val KEY_TOTAL_BYTES = "nas_index_total_bytes"

        fun enqueue(manager: WorkManager, run: NasIndexRun, wifiOnly: Boolean) {
            val network = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val request = OneTimeWorkRequestBuilder<NasIndexWorker>()
                .setInputData(workDataOf(KEY_RUN to run.id, KEY_GENERATION to run.generation))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .build()
            manager.enqueueUniqueWork(name(run.id), ExistingWorkPolicy.REPLACE, request)
        }

        /** Call on an I/O thread; persist the pause before cancelling the worker. */
        fun cancel(manager: WorkManager, dao: NasIndexDao, run: NasIndexRun) {
            dao.pause(run.id, run.generation, "CANCELLED")
            manager.cancelUniqueWork(name(run.id))
        }

        fun name(id: String) = "nas-index-$id"
    }
}
