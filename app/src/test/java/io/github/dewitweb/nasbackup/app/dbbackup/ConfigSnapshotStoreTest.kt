// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.media.DB_BACKUP_DIR
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class ConfigSnapshotStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val nas = FakeNas()
    private val store = SnapshotStore("/photo")
    private val dir = "/photo/$DB_BACKUP_DIR"

    private val config = ConfigSnapshot(
        addresses = listOf(NasAddress("192.168.1.10")),
        username = "user",
        photoBaseDir = "/photo",
        photoFolderPerApp = true,
        folderBaseDir = "",
        wifiOnly = true,
        chargingOnly = false,
        includeVideos = true,
        dbBackupEnabled = true,
        nasContinuous = false,
        phoneByFolder = false,
        folderSortDescending = false,
        phoneSwipeDelete = PhoneDeleteMode.ASK,
        folderNames = listOf("Documents"),
        language = AppLanguage.EN,
        dailyUpdateCheck = true,
    )

    private fun snapshot(time: String, random: String): LocalSnapshot {
        val createdAt = Instant.parse(time)
        val base = SnapshotNames.base(createdAt, random)
        val file = tmp.newFile(SnapshotNames.db(base)).apply { writeBytes(Random(random.hashCode()).nextBytes(4096)) }
        val sha = file.inputStream().use { Sha256.of(it) }
        val manifest = SnapshotManifest(createdAt, SnapshotSchema.VERSION, SnapshotSchema.IDENTITY.getValue(SnapshotSchema.VERSION), sha.bytes, sha.hex, 1, 0, 0, ORIGIN)
        return LocalSnapshot(base, file, manifest)
    }

    private fun <T> nas(block: (RemoteFs) -> T): T = nas.connect().use(block)

    private fun names() = nas.files.keys.filter { it.startsWith("$dir/") }.map { it.removePrefix("$dir/") }.toSet()

    @Test
    fun `a backup with settings publishes database, settings and manifest last, and reads them back`() {
        val local = snapshot("2026-05-01T12:00:00Z", "0000000a")
        val renamed = mutableListOf<String>()
        nas { remote ->
            val recording = object : RemoteFs by remote {
                override fun rename(from: String, to: String) {
                    renamed += to.substringAfterLast('/')
                    remote.rename(from, to)
                }
            }
            store.publish(recording, local, config)
        }

        assertEquals(listOf(SnapshotNames.db(local.base), SnapshotNames.config(local.base), SnapshotNames.manifest(local.base)), renamed)
        val json = config.toJson().toByteArray()
        val db = nas { store.list(it) }.single()
        assertEquals(SnapshotEntry.Compatibility.COMPATIBLE, db.compatibility)
        assertEquals(SnapshotConfigRef(json.size.toLong(), Sha256.of(json)), db.manifest!!.config)
        val entry = nas { store.listConfigs(it) }.single()
        assertEquals(ConfigBackupEntry(local.base, local.manifest.createdAt, ConfigBackupEntry.Kind.PAIRED, db.manifest.config, usable = true), entry)
        assertEquals(ParsedConfigSnapshot(config, emptyList()), nas { store.readConfig(it, entry) })
    }

    @Test
    fun `settings of an interrupted backup are never listed, and a later backup is`() {
        val first = snapshot("2026-05-01T12:00:00Z", "0000000a")
        // The connection drops while the settings are being uploaded, after the database is in place.
        nas.dropAfterBytes = nas.bytesWritten + first.file.length() + 10
        assertThrows(RemoteFsException::class.java) { nas { store.publish(it, first, config) } }
        assertTrue(SnapshotNames.db(first.base) in names())
        assertFalse(SnapshotNames.manifest(first.base) in names())

        // Interrupted after the settings are in place, before the manifest.
        val second = snapshot("2026-05-02T12:00:00Z", "0000000b")
        assertThrows(RemoteFsException::class.java) {
            nas { remote ->
                val failing = object : RemoteFs by remote {
                    override fun rename(from: String, to: String) {
                        if (to.endsWith(SnapshotNames.manifest(second.base))) throw RemoteFsException("connection dropped")
                        remote.rename(from, to)
                    }
                }
                store.publish(failing, second, config)
            }
        }
        assertTrue(SnapshotNames.config(second.base) in names())
        assertEquals(emptyList<SnapshotEntry>(), nas { store.list(it) })
        assertEquals(emptyList<ConfigBackupEntry>(), nas { store.listConfigs(it) })

        val third = snapshot("2026-05-03T12:00:00Z", "0000000c")
        nas { store.publish(it, third, config) }
        assertEquals(listOf(third.base), nas { store.listConfigs(it) }.map { it.base })
    }

    @Test
    fun `settings saved alone are a separate kind, without a database file or manifest`() {
        val entry = nas { store.publishConfig(it, config, Instant.parse("2026-05-01T12:00:00.750Z"), "0000000a") }

        val base = "photomanager-20260501T120000Z-0000000a"
        assertEquals(ConfigBackupEntry(base, Instant.parse("2026-05-01T12:00:00Z"), ConfigBackupEntry.Kind.STANDALONE, null, usable = true), entry)
        assertEquals(setOf(SnapshotNames.configOnly(base)), names())
        assertEquals(emptyList<SnapshotEntry>(), nas { store.list(it) })
        assertEquals(listOf(entry), nas { store.listConfigs(it) })
        assertEquals(config, nas { store.readConfig(it, entry) }.snapshot)
    }

    @Test
    fun `settings are listed newest first, a backup without settings is not`() {
        nas { store.publish(it, snapshot("2026-05-01T12:00:00Z", "0000000a"), config) }
        nas { store.publish(it, snapshot("2026-05-02T12:00:00Z", "0000000b")) }
        nas { store.publishConfig(it, config, Instant.parse("2026-05-03T12:00:00Z"), "0000000c") }

        assertEquals(2, nas { store.list(it) }.size)
        assertEquals(
            listOf("photomanager-20260503T120000Z-0000000c" to ConfigBackupEntry.Kind.STANDALONE, "photomanager-20260501T120000Z-0000000a" to ConfigBackupEntry.Kind.PAIRED),
            nas { store.listConfigs(it) }.map { it.base to it.kind },
        )
    }

    @Test
    fun `changed, missing or resized settings are refused, while the database stays restorable`() {
        val local = snapshot("2026-05-01T12:00:00Z", "0000000a")
        nas { store.publish(it, local, config) }
        val path = "$dir/${SnapshotNames.config(local.base)}"
        val original = nas.files.getValue(path)

        // Same size, other content: only the SHA-256 from the manifest shows it.
        nas.files[path] = original.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        val changed = nas { store.listConfigs(it) }.single()
        assertTrue(changed.usable)
        assertThrows(InvalidConfigSnapshotException::class.java) { nas { store.readConfig(it, changed) } }

        nas.files[path] = original + ' '.code.toByte()
        assertFalse(nas { store.listConfigs(it) }.single().usable)

        nas.files.remove(path)
        val missing = nas { store.listConfigs(it) }.single()
        assertFalse(missing.usable)
        assertThrows(InvalidConfigSnapshotException::class.java) { nas { store.readConfig(it, missing) } }
        assertEquals(SnapshotEntry.Compatibility.COMPATIBLE, nas { store.list(it) }.single().compatibility)
    }

    @Test
    fun `too large settings are refused before they are read`() {
        val base = "photomanager-20260501T120000Z-0000000a"
        nas.put("$dir/${SnapshotNames.configOnly(base)}", ByteArray(ConfigSnapshot.MAX_JSON_BYTES + 1) { ' '.code.toByte() })
        val entry = nas { store.listConfigs(it) }.single()
        assertFalse(entry.usable)

        val noReads = nas.connect()
        val guarded = object : RemoteFs by noReads {
            override fun openRead(path: String, offset: Long): InputStream = throw AssertionError("read $path")
        }
        assertThrows(InvalidConfigSnapshotException::class.java) { store.readConfig(guarded, entry) }
        noReads.close()
    }

    @Test
    fun `a name in use by any kind of backup is never replaced`() {
        val local = snapshot("2026-05-01T12:00:00Z", "0000000a")
        val taken = "$dir/${SnapshotNames.configOnly(local.base)}"
        nas.put(taken, byteArrayOf(1, 2, 3))

        assertThrows(IOException::class.java) { nas { store.publish(it, local, config) } }
        assertEquals(setOf(SnapshotNames.configOnly(local.base)), names())

        nas.files.remove(taken)
        nas.put("$dir/${SnapshotNames.db(local.base)}", byteArrayOf(4, 5, 6))
        assertThrows(IOException::class.java) { nas { store.publishConfig(it, config, local.manifest.createdAt, "0000000a") } }
        assertEquals(setOf(SnapshotNames.db(local.base)), names())
        assertArrayEquals(byteArrayOf(4, 5, 6), nas.files.getValue("$dir/${SnapshotNames.db(local.base)}"))
    }

    @Test
    fun `names never come from outside the backup folder`() {
        assertThrows(IllegalArgumentException::class.java) { nas { store.publishConfig(it, config, Instant.EPOCH, "../../x") } }
        assertEquals(emptySet<String>(), names())
        val forged = ConfigBackupEntry("../../etc/passwd", Instant.EPOCH, ConfigBackupEntry.Kind.STANDALONE, null, usable = true)
        assertThrows(InvalidConfigSnapshotException::class.java) { nas { store.readConfig(it, forged) } }
    }

    @Test
    fun `manifests without settings still parse, and a damaged settings section is never taken as none`() {
        val old = """
            {"format": 1, "createdAt": "2026-05-01T12:00:00Z", "schemaVersion": 3, "identityHash": "efa660749475ef24b1f0fbfa7df85b3b",
             "size": 4096, "sha256": "${"b".repeat(64)}", "counts": {"files": 1, "contentIndex": 2, "locks": 3}, "origin": "$ORIGIN"}
        """.trimIndent()
        val parsed = SnapshotManifest.parse(old)
        assertNull(parsed.config)
        assertFalse(parsed.toJson().contains("config"))

        val good = parsed.copy(config = SnapshotConfigRef(100, "a".repeat(64)))
        assertEquals(good, SnapshotManifest.parse(good.toJson()))
        for (bad in listOf(
            good.toJson().replace("\"size\": 100", "\"size\": 0"),
            good.toJson().replace("\"size\": 100", "\"size\": ${ConfigSnapshot.MAX_JSON_BYTES + 1}"),
            good.toJson().replace("a".repeat(64), "../x"),
            old.replace("\"origin\"", "\"config\": null, \"origin\""),
            old.replace("\"origin\"", "\"config\": \"x.json\", \"origin\""),
            old.replace("\"origin\"", "\"config\": {\"size\": 100}, \"origin\""),
        )) {
            assertThrows(bad, InvalidSnapshotException::class.java) { SnapshotManifest.parse(bad) }
        }
    }

    private companion object {
        val ORIGIN = "0123456789abcdef".repeat(2)
    }
}
