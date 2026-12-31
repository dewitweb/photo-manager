// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.IntentOrigin
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.NasDeleteIntentEntity
import io.github.dewitweb.nasbackup.app.data.SharedCopyEntity
import io.github.dewitweb.nasbackup.app.delete.AfterNasDelete
import io.github.dewitweb.nasbackup.core.backup.Sha256
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class SnapshotTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: BackupDatabase
    private lateinit var dir: File
    private val now = Instant.parse("2026-05-01T12:34:56.789Z")

    @Before
    fun setUp() {
        // A file database in WAL mode, like the app's: the snapshot must include changes not yet in the main file.
        db = Room.databaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java, "live-${System.nanoTime()}.db")
            .allowMainThreadQueries()
            .build()
        dir = tmp.newFolder("dbbackup")
    }

    @After
    fun tearDown() = db.close()

    private suspend fun fill() {
        db.files().upsert(
            listOf(
                BackupFileEntity("media:1", "media", "content://media/external_primary/images/media/1", "a.jpg", "DCIM/a.jpg", 3, 1, 1, BackupStatus.DONE, "a".repeat(64), "/p/a.jpg"),
                BackupFileEntity("media:2", "media", "content://media/1234-abcd/images/media/2", "b.jpg", "DCIM/b.jpg", 4, 1, 1),
            ),
        )
        db.contentIndex().put(ContentIndexEntity("a".repeat(64), "/p/a.jpg", 3, 1))
        db.locks().lock(LockEntity(LockScope.PHONE, "media:1"))
    }

    private fun creator(random: String = "0123abcd") = SnapshotCreator(db, dir, clock = { now }, random = { random })

    @Test
    fun `snapshot keeps restrictions without host identity or index work and import adds them`() = runTest {
        db.nasOriginals().protect("secret-host-pin", "/p", listOf("/p/a.jpg"))
        val run = io.github.dewitweb.nasbackup.app.indexing.NasIndexRun("r", "secret-scope", "/p", "/p", 1)
        assertTrue(db.nasIndex().start(run))
        assertEquals(1, db.nasIndex().claim(run.id, run.generation, "attempt"))
        db.nasOriginals().recordManaged(io.github.dewitweb.nasbackup.app.indexing.NasManagedUpload("secret-scope", "/p/pending.jpg", "sha", 3, 1000))
        assertTrue(db.nasIndex().saveFolder(run.id, run.binding(), "attempt",
            io.github.dewitweb.nasbackup.app.indexing.NasIndexFolder("/p", emptyList(), listOf("/p/pending.jpg"))))
        val file = creator().create(ORIGIN).file
        openReadOnly(file).use { copy ->
            copy.rawQuery("SELECT host, root, path FROM nas_originals ORDER BY path", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("", it.getString(0))
                assertEquals("/p/a.jpg", it.getString(2))
                assertTrue(it.moveToNext())
                assertEquals("/p/pending.jpg", it.getString(2))
            }
            copy.rawQuery("SELECT COUNT(*) FROM nas_index_runs", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
            copy.rawQuery("SELECT COUNT(*) FROM nas_managed_uploads", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        }
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("secret-host-pin"))
        db.nasOriginals().protect("other", "/p", listOf("/p/existing.jpg"))
        val rows = ImportedRows(emptyList(), emptyList(), emptyList(), listOf(
            io.github.dewitweb.nasbackup.app.indexing.NasOriginal("", "/p", "/p/imported.jpg"),
        ))
        DbImporter(db).merge(rows, "/p", emptyMap())
        assertTrue(db.nasOriginals().blocks("/p/existing.jpg", false))
        assertTrue(db.nasOriginals().blocks("/p/imported.jpg", false))
    }

    @Test
    fun `a snapshot is a consistent checked copy without phone URIs or volume names`() = runTest {
        fill()
        val snapshot = creator().create(ORIGIN)

        assertEquals("photomanager-20260501T123456Z-0123abcd", snapshot.base)
        val m = snapshot.manifest
        assertEquals(Instant.parse("2026-05-01T12:34:56Z"), m.createdAt)
        assertEquals(SnapshotSchema.VERSION, m.schemaVersion)
        assertEquals(SnapshotSchema.IDENTITY.getValue(SnapshotSchema.VERSION), m.identityHash)
        assertEquals(listOf(2, 1, 1), listOf(m.files, m.contentIndex, m.locks))
        assertEquals(snapshot.file.length(), m.size)
        assertEquals(snapshot.file.inputStream().use { Sha256.of(it).hex }, m.sha256)
        openReadOnly(snapshot.file).use { copy ->
            val uris = copy.rawQuery("SELECT uri FROM backup_files ORDER BY `key`", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            // Only the kind of storage is kept, so a file on an SD card is not reported missing while the card is out.
            assertEquals(listOf(ImportedStorage.PRIMARY, ImportedStorage.REMOVABLE), uris)
            copy.rawQuery("PRAGMA journal_mode", null).use { c -> c.moveToFirst(); assertEquals("delete", c.getString(0)) }
        }
        val bytes = String(snapshot.file.readBytes(), Charsets.ISO_8859_1)
        assertFalse(bytes.contains("content://"))
        assertFalse(bytes.contains("1234-abcd"))
        assertEquals(ORIGIN, m.origin)
        // The live database is unchanged.
        assertEquals("content://media/external_primary/images/media/1", db.files().get("media:1")!!.uri)
        assertEquals(SnapshotManifest.parse(m.toJson()), m)
    }

    @Test
    fun `local working files are removed, other files are kept`() = runTest {
        fill()
        val other = File(dir, "notes.txt").apply { writeText("x") }
        val stale = File(dir, "photomanager-20260101T000000Z-00000000.db.part").apply { writeText("x") }
        creator().create(ORIGIN)
        creator().cleanupFiles()

        assertTrue(other.exists())
        assertFalse(stale.exists())
        assertEquals(listOf("notes.txt"), dir.list()!!.toList())
    }

    private suspend fun snapshotFile(): File {
        fill()
        return creator().create(ORIGIN).file
    }

    private fun change(file: File, sql: String) {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL(sql) }
    }

    @Test
    fun `the validator rejects triggers, views, unknown tables and newer versions`() = runTest {
        val file = snapshotFile()
        assertEquals(SnapshotInfo(SnapshotSchema.VERSION, 2, 1, 1), SnapshotValidator.validate(file))

        for (sql in listOf(
            "CREATE TRIGGER t AFTER INSERT ON locks BEGIN DELETE FROM backup_files; END",
            "CREATE VIEW v AS SELECT * FROM locks",
            "CREATE TABLE extra (x INTEGER)",
            "ALTER TABLE locks ADD COLUMN extra TEXT",
            "UPDATE room_master_table SET identity_hash = '00000000000000000000000000000000'",
        )) {
            val copy = File(tmp.newFolder(), "c.db").also { file.copyTo(it) }
            change(copy, sql)
            assertThrows(sql, InvalidSnapshotException::class.java) { SnapshotValidator.validate(copy) }
        }

        val newer = File(tmp.newFolder(), "n.db").also { file.copyTo(it) }
        change(newer, "PRAGMA user_version = ${SnapshotSchema.VERSION + 1}")
        assertEquals(SnapshotSchema.VERSION + 1, assertThrows(NewerSnapshotException::class.java) { SnapshotValidator.validate(newer) }.version)
    }

    @Test
    fun `regression - queued NAS deletes stay with this installation and never enter or come back from a snapshot`() = runTest {
        fill()
        db.nasDeletes().insertIntents(
            listOf(
                NasDeleteIntentEntity(
                    "i1", "install", "a1", IntentOrigin.NAS_ONLY, "/p/a.jpg", "a".repeat(64), 3, "scope", AfterNasDelete.BACK_UP_AGAIN,
                    "a.jpg", 1, IntentState.WAITING, createdAt = 1, updatedAt = 1,
                ),
            ),
        )
        val file = creator().create(ORIGIN).file
        openReadOnly(file).use { copy ->
            copy.rawQuery("SELECT COUNT(*) FROM nas_delete_intents", null).use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
        }
        assertEquals(1, db.nasDeletes().observeIntents("install").first().size)

        change(
            file,
            "INSERT INTO nas_delete_intents (id, install_id, approval_id, origin, nas_path, sha256, size, scope, after_nas, name, " +
                "captured_at, state, created_at, updated_at) VALUES ('x', 'i', 'a', 'NAS_ONLY', '/p/a.jpg', 's', 1, '', " +
                "'BACK_UP_AGAIN', 'a.jpg', 1, 'WAITING', 1, 1)",
        )
        assertThrows(InvalidSnapshotException::class.java) { SnapshotValidator.validate(file) }
    }

    private fun sharedCopy(id: String) = SharedCopyEntity(
        id, "part-$id", "media:1", "secret-host-pin", "/photos", "a".repeat(64), 3, "a.jpg", 1, "2026", "20260501", createdAt = 1, updatedAt = 1,
    )

    @Test
    fun `shared copies stay with this installation and never enter or come back from a snapshot`() = runTest {
        fill()
        db.sharedCopies().enqueue(listOf(sharedCopy("live"), sharedCopy("done").copy(name = "b.jpg")))
        db.sharedCopies().markDone("done", "/photos/2026/20260501/b.jpg", null, 2)
        val file = creator().create(ORIGIN).file
        openReadOnly(file).use { copy ->
            copy.rawQuery("SELECT COUNT(*) FROM shared_copies", null).use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
        }
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("secret-host-pin"))
        val live = listOf("live", "done").map { db.sharedCopies().get(it)!! }

        change(
            file,
            "INSERT INTO shared_copies (id, part_id, host, shared_dir, sha256, size, name, year_folder, folder, state, created_at, updated_at) " +
                "VALUES ('x', 'p', 'h', '/photos', 's', 1, 'a.jpg', '2026', '20260501', 'PENDING', 0, 0)",
        )
        assertEquals(
            "Database backup holds shared copies",
            assertThrows(InvalidSnapshotException::class.java) { SnapshotValidator.validate(file) }.message,
        )

        // Even past the validator an import takes over no shared copy and leaves those of this phone alone.
        val importer = DbImporter(db)
        val copy = BackupDatabase.openCopy(ApplicationProvider.getApplicationContext(), file)
        val rows = withContext(Dispatchers.IO) { try { importer.read(copy) } finally { copy.close() } }
        importer.merge(rows, "/p", importer.nasChecks(rows, "/p").mapValues { true })
        assertEquals(null, db.sharedCopies().get("x"))
        assertEquals(live, listOf("live", "done").map { db.sharedCopies().get(it) })
    }

    @Test
    fun `the known layouts are those of the exported schemas`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        for (version in 1..SnapshotSchema.VERSION) {
            val json = context.assets.open("${BackupDatabase::class.java.name}/$version.json").use { it.readBytes().decodeToString() }
            val schema = JSONObject(json).getJSONObject("database")
            assertEquals(schema.getString("identityHash"), SnapshotSchema.IDENTITY[version])
            fun names(o: JSONObject, list: String, name: String) =
                o.optJSONArray(list)?.let { a -> List(a.length()) { a.getJSONObject(it).getString(name) } }.orEmpty()
            val entities = schema.getJSONArray("entities").let { a -> List(a.length()) { a.getJSONObject(it) } }
            assertEquals(
                entities.associate { it.getString("tableName") to names(it, "fields", "columnName").toSet() },
                SnapshotSchema.tables(version) - "room_master_table",
            )
            assertEquals(
                entities.flatMap { names(it, "indices", "name") }.toSet(),
                SnapshotSchema.indexes(version).filterNot { it.startsWith("sqlite_autoindex_") }.toSet(),
            )
        }
    }

    @Test
    fun `the validator rejects files that are not SQLite databases`() {
        val text = tmp.newFile("t.db").apply { writeBytes(ByteArray(4096) { 'x'.code.toByte() }) }
        assertThrows(InvalidSnapshotException::class.java) { SnapshotValidator.validate(text) }
        val empty = tmp.newFile("e.db")
        assertThrows(InvalidSnapshotException::class.java) { SnapshotValidator.validate(empty) }
    }

    @Test
    fun `the manifest is parsed strictly`() {
        val good = SnapshotManifest(Instant.parse("2026-05-01T12:34:56Z"), 3, "efa660749475ef24b1f0fbfa7df85b3b", 4096, "b".repeat(64), 1, 2, 3, "c".repeat(32))
        assertEquals(good, SnapshotManifest.parse(good.toJson()))
        for (bad in listOf(
            "not json",
            good.toJson().replace("\"format\": 1", "\"format\": 2"),
            good.toJson().replace("\"size\": 4096", "\"size\": 0"),
            good.toJson().replace("b".repeat(64), "../x"),
            good.toJson().replace("2026-05-01T12:34:56Z", "yesterday"),
            good.toJson().replace("\"files\": 1", "\"files\": -1"),
            good.toJson().replace("c".repeat(32), "phone-serial"),
        )) {
            assertThrows(bad, InvalidSnapshotException::class.java) { SnapshotManifest.parse(bad) }
        }
    }

    private companion object {
        val ORIGIN = "0123456789abcdef".repeat(2)
    }
}
