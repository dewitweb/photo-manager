// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import android.app.Notification
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class NasIndexWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: BackupDatabase
    private val run = NasIndexRun("run", "scope", "/photos", "/photos", 1)
    private var unreadable = true
    private var current = true
    private var closed = 0
    private var hiddenEntries = false
    private val inspected = mutableListOf<String>()
    private val readPaths = mutableListOf<String>()
    private val nasLock = Mutex()
    private val entered = CompletableDeferred<Unit>()
    private val remote get() = object : RemoteFs {
        override fun lstat(path: String): RemoteNode {
            inspected += path
            val type = if (path == "/photos/visible.jpg") RemoteNodeType.FILE else RemoteNodeType.DIRECTORY
            return RemoteNode(type, if (type == RemoteNodeType.FILE) 3 else 0, Instant.ofEpochSecond(1))
        }
        override fun stat(path: String): RemoteEntry? = error("not used")
        override fun list(path: String): List<RemoteEntry> {
            assertTrue(nasLock.isLocked)
            if (unreadable) throw IOException("permission denied")
            if (hiddenEntries) return listOf("@eaDir", "#recycle", ".hidden", "photomanager backup", "unfinished.part", "visible.jpg").map {
                RemoteEntry("/photos/$it", it, 0, it != "visible.jpg", Instant.ofEpochSecond(1))
            }
            return emptyList()
        }
        override fun openRead(path: String, offset: Long): InputStream {
            readPaths += path
            return ByteArrayInputStream("abc".toByteArray())
        }
        override fun mkdirs(path: String): Unit = error("read only")
        override fun openWrite(path: String, offset: Long): OutputStream = error("read only")
        override fun rename(from: String, to: String): Unit = error("read only")
        override fun delete(path: String): Unit = error("read only")
        override fun close() { closed++ }
    }
    private val deps = object : NasIndexWorker.Dependencies {
        override val dao get() = db.nasIndex()
        override fun current(binding: NasIndexBinding) = current
        override fun conditionsMet() = true
        override suspend fun connect(binding: NasIndexBinding) = remote
        override fun tryEnterWork(): AutoCloseable {
            entered.complete(Unit)
            return AutoCloseable {}
        }
        override suspend fun <T> underNasLock(block: suspend () -> T): T = nasLock.withLock { block() }
        override fun foreground() = ForegroundInfo(1, Notification())
        override suspend fun startForeground(worker: CoroutineWorker) = Unit
        override suspend fun saveFolder(id: String, binding: NasIndexBinding, attempt: String, folder: NasIndexFolder): Boolean {
            assertTrue(nasLock.isLocked)
            if (!current(binding) || !conditionsMet()) return false
            return db.runInTransaction<Boolean> {
                db.nasOriginals().protect("host", binding.photoRoot, folder.files)
                dao.saveFolder(id, binding, attempt, folder)
            }
        }
        override suspend fun saveFile(id: String, binding: NasIndexBinding, attempt: String, file: NasIndexFile): Boolean =
            current(binding) && conditionsMet() && dao.saveFile(id, binding, attempt, file)
    }
    private val factory = object : WorkerFactory() {
        override fun createWorker(context: Context, name: String, params: WorkerParameters): ListenableWorker =
            NasIndexWorker(context, params, deps)
    }

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java).allowMainThreadQueries().build()
        assertTrue(db.nasIndex().start(run))
    }
    @After fun tearDown() = db.close()

    private suspend fun execute() = TestListenableWorkerBuilder<NasIndexWorker>(context)
        .setWorkerFactory(factory)
        .setInputData(workDataOf(NasIndexWorker.KEY_RUN to run.id, NasIndexWorker.KEY_GENERATION to run.generation))
        .build().doWork()

    @Test fun `unreadable directory remains pending and explicit resume continues`() = runBlocking {
        execute()
        assertEquals("PAUSED", db.nasIndex().run(run.id)!!.state)
        assertEquals(run.selectedRoot, db.nasIndex().next(run.id)!!.path)
        assertEquals(1, db.nasIndex().resume(run.id, run.generation))
        unreadable = false
        execute()
        assertEquals("FINISHED", db.nasIndex().run(run.id)!!.state)
        assertEquals(2, closed)
    }

    @Test fun `changed binding pauses without connecting`() = runBlocking {
        current = false
        execute()
        assertEquals("PAUSED", db.nasIndex().run(run.id)!!.state)
        assertEquals(0, closed)
    }

    @Test fun `new attempt resumes a run left running after process death`() = runBlocking {
        assertEquals(1, db.nasIndex().claim(run.id, run.generation, "old process"))
        unreadable = false
        execute()
        assertEquals("FINISHED", db.nasIndex().run(run.id)!!.state)
        assertEquals(1, closed)
    }

    @Test fun `directory discovery and adoption wait for the backup mutation lock`() = runBlocking {
        unreadable = false
        val work = nasLock.withLock {
            val work = async(Dispatchers.IO) { execute() }
            entered.await()
            assertEquals(run.selectedRoot, db.nasIndex().next(run.id)!!.path)
            work
        }
        work.await()
        assertEquals("FINISHED", db.nasIndex().run(run.id)!!.state)
    }

    @Test fun `system and hidden entries are never inspected queued hashed counted or protected`() = runBlocking {
        unreadable = false
        hiddenEntries = true
        execute()
        assertEquals("FINISHED", db.nasIndex().run(run.id)!!.state)
        assertEquals(listOf("/photos/visible.jpg"), readPaths)
        assertEquals(1L, db.nasIndex().count(run.scope, run.photoRoot))
        assertEquals(listOf("/photos/visible.jpg"), db.nasOriginals().all().map { it.path })
        assertTrue(inspected.none { path ->
            listOf("@eaDir", "#recycle", ".hidden", "photomanager backup", "unfinished.part").any { path.endsWith("/$it") }
        })
    }
}
