// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import io.github.dewitweb.nasbackup.app.dbbackup.ConfigSnapshot
import io.github.dewitweb.nasbackup.app.settings.NasSettings.Problem
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NasSettingsTest {
    @Test
    fun `parses host, host with port and ipv6`() {
        assertEquals(NasAddress("192.168.1.10"), NasAddress.parse(" 192.168.1.10 "))
        assertEquals(NasAddress("nas.example.org", 2222), NasAddress.parse("nas.example.org:2222"))
        assertEquals(NasAddress("fe80::1"), NasAddress.parse("fe80::1"))
        assertEquals(NasAddress("fe80::1", 2222), NasAddress.parse("[fe80::1]:2222"))
    }

    @Test
    fun `rejects invalid addresses`() {
        listOf("", "nas example", "sftp://nas", "nas:0", "nas:99999", "nas:abc", "-nas", "[fe80::1", "[::1]x").forEach {
            assertNull(it, NasAddress.parse(it))
        }
    }

    @Test
    fun `address toString round trips through parse`() {
        listOf(NasAddress("nas.local"), NasAddress("nas.local", 2222), NasAddress("fe80::1", 2222)).forEach {
            assertEquals(it, NasAddress.parse(it.toString()))
        }
    }

    private val complete = NasSettings(
        addresses = listOf(NasAddress("192.168.1.10"), NasAddress("nas.example.org", 2222)),
        username = "user",
        password = "hunter2",
        hostKeyFingerprint = "SHA256:abc",
        photoBaseDir = "/photo/Telefoon",
    )

    @Test
    fun `complete settings have no problems and map to one config per address in order`() {
        assertTrue(complete.problems().isEmpty())
        val configs = complete.sftpConfigs()
        assertEquals(listOf("192.168.1.10" to 22, "nas.example.org" to 2222), configs.map { it.host to it.port })
        assertTrue(configs.all { it.username == "user" && it.password == "hunter2" && it.hostKeyFingerprint == "SHA256:abc" })
    }

    @Test
    fun `reports every missing or invalid field`() {
        assertEquals(
            listOf(Problem.NO_ADDRESS, Problem.NO_USERNAME, Problem.NO_PASSWORD, Problem.INVALID_PHOTO_DIR),
            NasSettings().problems(),
        )
        assertEquals(listOf(Problem.INVALID_PHOTO_DIR), complete.copy(photoBaseDir = "photo").problems())
        assertEquals(listOf(Problem.INVALID_PHOTO_DIR), complete.copy(photoBaseDir = "/").problems())
        assertEquals(listOf(Problem.INVALID_PHOTO_DIR), complete.copy(photoBaseDir = "/photo/../etc").problems())
        assertEquals(listOf(Problem.INVALID_FOLDER_DIR), complete.copy(folderBaseDir = "docs").problems())
    }

    @Test
    fun `chosen folders require a valid folder base dir and unique names`() {
        val download = BackupFolder("content://t/1", "Download")
        assertEquals(listOf(Problem.INVALID_FOLDER_DIR), complete.copy(folders = listOf(download)).problems())
        val withDir = complete.copy(folderBaseDir = "/homes/user/Telefoon")
        assertTrue(withDir.copy(folders = listOf(download)).problems().isEmpty())
        assertEquals(
            listOf(Problem.DUPLICATE_FOLDER_NAME),
            withDir.copy(folders = listOf(download, BackupFolder("content://t/2", "download"))).problems(),
        )
    }

    @Test
    fun `classifies the backup target from the settings`() {
        assertEquals(BackupTargetState.NONE, NasSettings().targetState)
        assertEquals(BackupTargetState.NONE, NasSettings(hostKeyFingerprint = "SHA256:abc", phoneSwipeDelete = PhoneDeleteMode.ASK).targetState)
        assertEquals(BackupTargetState.INCOMPLETE, NasSettings(addresses = listOf(NasAddress("nas.local"))).targetState)
        assertEquals(BackupTargetState.INCOMPLETE, complete.copy(photoBaseDir = "photo").targetState)
        assertEquals(BackupTargetState.READY, complete.targetState)
        val download = BackupFolder("content://t/1", "Download")
        val duplicates = listOf(download, BackupFolder("content://t/2", "download"))
        assertEquals(BackupTargetState.INCOMPLETE, NasSettings(folderBaseDir = "/docs", folders = duplicates).targetState)
        assertEquals(BackupTargetState.READY, complete.copy(folderBaseDir = "/docs", folders = duplicates).targetState)
    }

    @Test
    fun `can connect without backup folders configured`() {
        assertTrue(complete.copy(photoBaseDir = "").canConnect)
        assertFalse(complete.copy(password = "").canConnect)
    }

    @Test
    fun `toString never reveals the password`() {
        assertFalse(complete.toString().contains("hunter2"))
    }

    @Test
    fun `a shared folder that overlaps a backup folder is a problem and is never shared to`() {
        val s = complete.copy(folderBaseDir = "/homes/user/Docs")
        assertFalse(s.canShare())
        listOf("/photos", "/photo/Telefoon2", "/homes/user/Docs2/").forEach {
            assertEquals(it, emptyList<Problem>(), s.copy(sharedDir = it).problems())
            assertTrue(it, s.copy(sharedDir = it).canShare())
        }
        listOf("/photo/Telefoon", "/photo", "/photo/telefoon/Family", "//photo//Telefoon//", "/homes/user/docs", "/homes", "/homes/user/Docs/x").forEach {
            assertEquals(it, listOf(Problem.SHARED_DIR_OVERLAP), s.copy(sharedDir = it).problems())
            assertFalse(it, s.copy(sharedDir = it).canShare())
        }
    }

    @Test
    fun `an invalid shared folder is a problem and is never shared to`() {
        listOf("/", "photos", "/photos/../family", "/a\\b", "/pho\ttos", "/photos\u2028x", "/\ud83d", "/" + "a".repeat(255)).forEach {
            assertEquals(it, listOf(Problem.INVALID_SHARED_DIR), complete.copy(sharedDir = it).problems())
            assertFalse(it, complete.copy(sharedDir = it).canShare())
        }
    }

    @Test
    fun `every valid shared folder can be saved with the settings`() {
        val longest = "/" + "a".repeat(254)
        listOf("/photos", "//photos/", "/onze foto's/\ud83d\ude00", longest).forEach {
            assertTrue(it, complete.copy(sharedDir = it).canShare())
            assertEquals(it, ConfigSnapshot.from(complete.copy(sharedDir = it), AppLanguage.NL, true).sharedDir)
        }
    }

    @Test
    fun `nothing is shared while a backup folder is invalid`() {
        val s = complete.copy(sharedDir = "/photos")
        assertFalse(s.copy(photoBaseDir = "/photo/../photos").canShare())
        assertFalse(s.copy(folderBaseDir = "docs").canShare())
    }
}
