// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IMPORTED_PREFIX
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.data.settleMoves
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Phone presence made from a real scan applied to the database, as the NAS tab gets it. */
@RunWith(AndroidJUnit4::class)
class PhonePresenceTest {
    private lateinit var db: BackupDatabase
    private val dao get() = db.files()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private fun file(id: Int, size: Long = 100, modified: Long = 1_000) =
        ScannedFile("media:$id", "media", "content://media/external_primary/images/media/$id", "IMG_$id.jpg", "DCIM/Camera/", size, modified, 5_000)

    private fun path(id: Int) = "/photo/Camera/IMG_$id.jpg"

    /** Applies a scan that found [files] like the app does and returns the presence after it. */
    private suspend fun scan(
        vararg files: ScannedFile,
        covers: (BackupFileEntity) -> Boolean = { true },
        readable: (BackupFileEntity) -> Boolean = { true },
        hash: (BackupFileEntity) -> String = { "sha-${it.key}" },
    ): PhonePresenceIndex {
        val keys = files.mapTo(HashSet()) { it.key }
        dao.applyScan("media", files.toList(), covers) { true }
        dao.settleMoves("media", keys, covers, { true }, hash = hash)
        return PhonePresenceIndex.of(dao.bySource("media"), keys, covers, readable)
    }

    private suspend fun backedUp(vararg ids: Int) {
        dao.applyScan("media", ids.map { file(it) }) { true }
        ids.forEach { dao.markDone("media:$it", "sha$it", path(it), at = 9) }
    }

    @Test
    fun `a backed-up file still on the phone is present, a deleted one absent, a NAS file without record unknown`() = runTest {
        backedUp(1, 2)
        val presence = scan(file(1))
        assertEquals(PhonePresence.PRESENT, presence.of(path(1)))
        assertEquals(PhonePresence.ABSENT, presence.of(path(2)))
        assertEquals(PhonePresence.UNKNOWN, presence.of("/photo/Camera/older.jpg"))
    }

    @Test
    fun `regression - a done record alone is no proof - a file changed since its backup or not seen by the scan is unknown`() = runTest {
        backedUp(1, 2)
        val presence = scan(file(1, size = 200, modified = 2_000), covers = { it.key != "media:2" })
        assertEquals(PhonePresence.UNKNOWN, presence.of(path(1)))
        // Storage not mounted, no access or videos not scanned: not covered, so not proven gone.
        assertEquals(PhonePresence.UNKNOWN, presence.of(path(2)))
        assertEquals(BackupStatus.DONE, dao.get("media:2")!!.status)
    }

    @Test
    fun `no successful scan means unknown for every file`() {
        assertEquals(PhonePresence.UNKNOWN, NasGalleryState(presence = null).presenceOf(path(1)))
    }

    @Test
    fun `a file under a new MediaStore ID is present after its content was compared, unknown while it cannot be read`() = runTest {
        backedUp(1)
        val held = scan(file(7), hash = { throw java.io.IOException("busy") })
        assertEquals(PhonePresence.UNKNOWN, held.of(path(1)))

        val moved = scan(file(7), hash = { "sha1" })
        assertEquals(PhonePresence.PRESENT, moved.of(path(1)))
        assertEquals(path(1), dao.get("media:7")!!.remotePath)
    }

    @Test
    fun `a restored file is present at the next scan`() = runTest {
        backedUp(1)
        assertEquals(PhonePresence.ABSENT, scan().of(path(1)))

        val restored = file(9)
        dao.recordRestored(
            BackupFileEntity(
                restored.key, "media", restored.uri, restored.name, restored.relativePath, restored.size, restored.modifiedAt,
                restored.capturedAt, BackupStatus.DONE, "sha1", path(1), backedUpAt = 10,
            ),
        )
        assertEquals(PhonePresence.PRESENT, scan(restored).of(path(1)))
    }

    @Test
    fun `an imported record is absent only once compared with this phone and its kind is readable`() = runTest {
        val imported = BackupFileEntity(
            IMPORTED_PREFIX + "media:1", "media", "volume:external_primary", "IMG_1.jpg", "DCIM/Camera/", 100, 1_000, 5_000,
            BackupStatus.PHONE_GONE, "sha1", path(1), lastError = IMPORT_UNSETTLED,
        )
        dao.upsert(listOf(imported))
        assertEquals(PhonePresence.UNKNOWN, scan(covers = { false }).of(path(1)))

        dao.upsert(listOf(imported.copy(lastError = null)))
        assertEquals(PhonePresence.ABSENT, scan(covers = { false }).of(path(1)))
        assertEquals(PhonePresence.UNKNOWN, scan(covers = { false }, readable = { false }).of(path(1)))
    }
}
