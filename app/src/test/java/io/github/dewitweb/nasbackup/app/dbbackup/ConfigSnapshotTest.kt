// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConfigSnapshotTest {
    private val settings = NasSettings(
        addresses = listOf(NasAddress("192.168.1.10"), NasAddress("fe80::1", 2222)),
        username = " user ",
        password = "hunter2-secret",
        hostKeyFingerprint = "SHA256:fingerprint-secret",
        photoBaseDir = "/photo/Phone",
        photoFolderPerApp = false,
        folderBaseDir = "/home/Backups",
        wifiOnly = false,
        chargingOnly = true,
        includeVideos = false,
        nasContinuous = true,
        phoneByFolder = true,
        folderSortDescending = true,
        phoneSwipeDelete = PhoneDeleteMode.ASK,
        folders = listOf(BackupFolder("content://tree/secret-grant", "Documents"), BackupFolder("content://tree/other", "Scans")),
        dbBackupEnabled = false,
    )

    private val snapshot = ConfigSnapshot.from(settings, AppLanguage.EN, dailyUpdateCheck = false)

    private fun parse(json: String) = ConfigSnapshot.parse(json.toByteArray(Charsets.UTF_8))

    private fun replace(old: String, new: String): String {
        val json = snapshot.toJson()
        assertTrue("$old not in JSON", json.contains(old))
        return json.replaceFirst(old, new)
    }

    private fun assertInvalid(json: String) {
        assertThrows(InvalidConfigSnapshotException::class.java) { parse(json) }
    }

    @Test
    fun `round trip keeps every portable value, also non-default ones`() {
        val parsed = parse(snapshot.toJson())
        assertEquals(snapshot, parsed.snapshot)
        assertEquals(emptyList<String>(), parsed.ignoredFields)
        assertEquals("user", snapshot.username)
        assertEquals(listOf("Documents", "Scans"), snapshot.folderNames)

        val defaults = ConfigSnapshot.from(NasSettings(), AppLanguage.NL, dailyUpdateCheck = true)
        assertEquals(defaults, parse(defaults.toJson()).snapshot)
    }

    @Test
    fun `secrets, grants and the host key are not in the JSON`() {
        val json = snapshot.toJson()
        listOf("hunter2", "fingerprint", "content://", "secret", "password", "treeUri", "hostKey").forEach {
            assertFalse("$it leaked", json.contains(it, ignoreCase = true))
        }
    }

    @Test
    fun `wrong types are rejected`() {
        assertInvalid(replace("\"wifiOnly\": false", "\"wifiOnly\": \"false\""))
        assertInvalid(replace("\"wifiOnly\": false", "\"wifiOnly\": null"))
        assertInvalid(replace("\"port\": 22", "\"port\": \"22\""))
        assertInvalid(replace("\"port\": 22", "\"port\": 22.0"))
        assertInvalid(replace("\"username\": \"user\"", "\"username\": 5"))
        assertInvalid(replace("\"formatVersion\": 1", "\"formatVersion\": \"1\""))
        assertInvalid("[]")
        assertInvalid(snapshot.toJson() + " {}")
    }

    @Test
    fun `unknown language, enum and type are rejected`() {
        assertInvalid(replace("\"language\": \"en\"", "\"language\": \"de\""))
        assertInvalid(replace("\"phoneSwipeDelete\": \"ASK\"", "\"phoneSwipeDelete\": \"ask\""))
        assertInvalid(replace("\"type\": \"nas-backup-config\"", "\"type\": \"other\""))
    }

    @Test
    fun `bad ports and addresses are rejected`() {
        assertInvalid(replace("\"port\": 22", "\"port\": 0"))
        assertInvalid(replace("\"port\": 22", "\"port\": 65536"))
        assertInvalid(replace("\"host\": \"192.168.1.10\"", "\"host\": \"nas/evil\""))
        assertInvalid(replace("\"host\": \"192.168.1.10\"", "\"host\": \" nas\""))
    }

    @Test
    fun `paths with traversal, control characters or no leading slash are rejected`() {
        listOf("/photo/../etc", "photo", "/", "/photo\nx", " /photo").forEach {
            assertInvalid(replace("\"photoBaseDir\": \"/photo/Phone\"", "\"photoBaseDir\": \"${it.replace("\n", "\\n")}\""))
        }
        assertEquals("/photo//Phone/", parse(replace("\"/photo/Phone\"", "\"/photo//Phone/\"")).snapshot.photoBaseDir)
    }

    @Test
    fun `folder names are kept exactly, including spaces at the ends and control characters`() {
        val names = listOf(" Scans ", "..", "a/b", "x\u0001y", "\ud83d\ude00", "a:b", "a?b", "Documents", " Documents")
        val folders = names.mapIndexed { i, name -> BackupFolder("content://tree/$i", name) }
        val exported = ConfigSnapshot.from(settings.copy(folders = folders), AppLanguage.NL, true)
        assertEquals(names, exported.folderNames)
        assertEquals(exported, parse(exported.toJson()).snapshot)
        assertEquals("a b c", ConfigSnapshot.from(settings.copy(folders = listOf(BackupFolder("u", "a\tb\nc"))), AppLanguage.NL, true).folderNames.single())
    }

    @Test
    fun `folder names that settings cannot store are rejected`() {
        listOf("", "x\\ty", "x\\ny", "x\\ry").forEach {
            assertInvalid(replace("\"name\": \"Scans\"", "\"name\": \"$it\""))
        }
    }

    @Test
    fun `lone surrogate escapes are rejected, a valid pair is kept`() {
        listOf("\\ud83d", "\\ude00", "x\\ud83dy", "\\ude00\\ud83d").forEach {
            assertInvalid(replace("\"name\": \"Scans\"", "\"name\": \"$it\""))
            assertInvalid(replace("\"username\": \"user\"", "\"username\": \"$it\""))
        }
        assertInvalid(replace("\"type\"", "\"\\ud83d\": 1, \"type\""))
        assertEquals("\ud83d\ude00", parse(replace("\"name\": \"Scans\"", "\"name\": \"\\ud83d\\ude00\"")).snapshot.folderNames[1])
        assertThrows(IllegalArgumentException::class.java) {
            ConfigSnapshot.from(settings.copy(folders = listOf(BackupFolder("u", "x\ud83d"))), AppLanguage.NL, true)
        }
    }

    @Test
    fun `duplicate folder names are rejected, also when they differ only in case`() {
        assertInvalid(replace("\"name\": \"Scans\"", "\"name\": \"documents\""))
        assertThrows(IllegalArgumentException::class.java) {
            ConfigSnapshot.from(settings.copy(folders = settings.folders + BackupFolder("content://x", "Scans")), AppLanguage.NL, true)
        }
    }

    @Test
    fun `duplicate keys are rejected`() {
        assertInvalid(replace("\"wifiOnly\": false", "\"wifiOnly\": false, \"wifiOnly\": true"))
        assertInvalid(replace("\"type\": \"nas-backup-config\"", "\"type\": \"nas-backup-config\", \"type\": \"nas-backup-config\""))
    }

    @Test
    fun `missing required fields are rejected instead of defaulted`() {
        assertInvalid(replace("\"wifiOnly\": false,", ""))
        assertInvalid(replace("\"dailyUpdateCheck\": false", "\"x\": 1"))
        assertInvalid(replace("\"formatVersion\": 1,", ""))
    }

    @Test
    fun `the settings backup toggle is optional, but strictly true or false when present`() {
        val off = ConfigSnapshot.from(settings.copy(configBackupEnabled = false), AppLanguage.EN, dailyUpdateCheck = false)
        assertEquals(false, parse(off.toJson()).snapshot.configBackupEnabled)
        assertEquals(true, parse(snapshot.toJson()).snapshot.configBackupEnabled)

        // Saved before the toggle was part of it: restoring keeps this phone's choice instead of inventing one.
        val old = parse(replace("\"dbBackupEnabled\": false,", "\"dbBackupEnabled\": false").replaceFirst("\"configBackupEnabled\": true", ""))
        assertEquals(snapshot.copy(configBackupEnabled = null), old.snapshot)
        assertEquals(emptyList<String>(), old.ignoredFields)
        val phone = NasSettings(configBackupEnabled = false)
        assertFalse(ConfigRestore.apply(phone, old.snapshot, setOf(ConfigGroup.BACKUP)).configBackupEnabled)
        assertTrue(ConfigRestore.changes(phone, AppLanguage.EN, false, old.snapshot).none { it.field == ConfigField.CONFIG_BACKUP_ENABLED })
        assertTrue(ConfigRestore.apply(phone, snapshot, setOf(ConfigGroup.BACKUP)).configBackupEnabled)
        assertTrue(ConfigRestore.changes(phone, AppLanguage.EN, false, snapshot).any { it.field == ConfigField.CONFIG_BACKUP_ENABLED })

        assertInvalid(replace("\"configBackupEnabled\": true", "\"configBackupEnabled\": \"true\""))
        assertInvalid(replace("\"configBackupEnabled\": true", "\"configBackupEnabled\": null"))
    }

    @Test
    fun `too large input and too many items are rejected`() {
        val padding = " ".repeat(ConfigSnapshot.MAX_JSON_BYTES)
        assertInvalid(snapshot.toJson() + padding)
        val many = (0..ConfigSnapshot.MAX_ADDRESSES).joinToString(",") { "{\"host\": \"nas$it\", \"port\": 22}" }
        assertInvalid(replace("\"addresses\": [", "\"addresses\": [$many,"))
    }

    @Test
    fun `a newer format is reported as newer`() {
        val e = assertThrows(NewerConfigSnapshotException::class.java) { parse(replace("\"formatVersion\": 1", "\"formatVersion\": 2")) }
        assertEquals(2, e.version)
    }

    @Test
    fun `unknown fields of this format are ignored and reported`() {
        val json = replace("\"wifiOnly\": false", "\"wifiOnly\": false, \"newOption\": {\"a\": [1]}")
            .replaceFirst("\"type\"", "\"extra\": null, \"type\"")
            .replaceFirst("\"name\": \"Scans\"", "\"name\": \"Scans\", \"note\": \"x\"")
        val parsed = parse(json)
        assertEquals(snapshot, parsed.snapshot)
        assertEquals(setOf("extra", "backup.newOption", "folders[1].note"), parsed.ignoredFields.toSet())
    }

    @Test
    fun `the shared folder goes along and a snapshot without it keeps this phone's`() {
        val shared = ConfigSnapshot.from(settings.copy(sharedDir = " /photos "), AppLanguage.EN, dailyUpdateCheck = false)
        assertEquals("/photos", parse(shared.toJson()).snapshot.sharedDir)
        val phone = NasSettings(sharedDir = "/family")
        assertEquals("/photos", ConfigRestore.apply(phone, shared, setOf(ConfigGroup.TARGETS)).sharedDir)
        assertEquals("/family", ConfigRestore.apply(phone, shared, setOf(ConfigGroup.BACKUP)).sharedDir)
        assertEquals("", ConfigRestore.apply(phone, snapshot, setOf(ConfigGroup.TARGETS)).sharedDir)
        assertEquals(
            listOf(ConfigChange(ConfigField.SHARED_DIR, "/family", "/photos")),
            ConfigRestore.changes(phone, AppLanguage.EN, false, shared).filter { it.field == ConfigField.SHARED_DIR },
        )

        val json = snapshot.toJson()
        val without = json.replace(Regex(""",\s*"sharedDir": """""), "")
        assertTrue(json != without)
        val old = parse(without)
        assertEquals(snapshot.copy(sharedDir = null), old.snapshot)
        assertEquals(emptyList<String>(), old.ignoredFields)
        assertEquals("/family", ConfigRestore.apply(phone, old.snapshot, setOf(ConfigGroup.TARGETS)).sharedDir)
        assertTrue(ConfigRestore.changes(phone, AppLanguage.EN, false, old.snapshot).none { it.field == ConfigField.SHARED_DIR })
    }

    @Test
    fun `an overlapping shared folder is restored and reported, an invalid one is rejected`() {
        val overlap = parse(replace("\"sharedDir\": \"\"", "\"sharedDir\": \"/photo\"")).snapshot
        val restored = ConfigRestore.apply(NasSettings(), overlap, setOf(ConfigGroup.TARGETS))
        assertTrue(NasSettings.Problem.SHARED_DIR_OVERLAP in restored.problems())
        listOf("\"/\"", "\"photos\"", "\"/photos/../x\"", "\"/a\\\\b\"", "\" /photos\"", "null", "5").forEach {
            assertInvalid(replace("\"sharedDir\": \"\"", "\"sharedDir\": $it"))
        }
    }

    @Test
    fun `the layout of the shared folder goes along and a snapshot without it keeps this phone's`() {
        val monthly = ConfigSnapshot.from(settings.copy(shareLayout = ShareLayout.PER_MONTH), AppLanguage.EN, dailyUpdateCheck = false)
        assertEquals(ShareLayout.PER_MONTH, parse(monthly.toJson()).snapshot.shareLayout)
        assertEquals(ShareLayout.PER_MONTH, ConfigRestore.apply(NasSettings(), monthly, setOf(ConfigGroup.TARGETS)).shareLayout)
        assertEquals(ShareLayout.PER_DAY, ConfigRestore.apply(NasSettings(), monthly, setOf(ConfigGroup.BACKUP)).shareLayout)
        assertEquals(
            listOf(ConfigChange(ConfigField.SHARE_LAYOUT, ShareLayout.PER_DAY, ShareLayout.PER_MONTH)),
            ConfigRestore.changes(NasSettings(), AppLanguage.EN, false, monthly).filter { it.field == ConfigField.SHARE_LAYOUT },
        )

        val json = snapshot.toJson()
        val without = json.replace(Regex(""",\s*"shareLayout": "PER_DAY""""), "")
        assertTrue(json != without)
        val old = parse(without)
        assertEquals(snapshot.copy(shareLayout = null), old.snapshot)
        assertEquals(emptyList<String>(), old.ignoredFields)
        val phone = NasSettings(shareLayout = ShareLayout.PER_MONTH)
        assertEquals(ShareLayout.PER_MONTH, ConfigRestore.apply(phone, old.snapshot, setOf(ConfigGroup.TARGETS)).shareLayout)
        assertTrue(ConfigRestore.changes(phone, AppLanguage.EN, false, old.snapshot).none { it.field == ConfigField.SHARE_LAYOUT })
    }

    @Test
    fun `an unknown layout of the shared folder is rejected`() {
        listOf("\"PER_WEEK\"", "\"per_day\"", "\"\"", "null", "1").forEach {
            assertInvalid(replace("\"shareLayout\": \"PER_DAY\"", "\"shareLayout\": $it"))
        }
    }
}
