// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.EXCLUDED_GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupQuestionTest {
    private val complete = NasSettings(photoBaseDir = "/photo")
    private val folder = BackupFolder("content://tree/docs", "Docs")

    @Test
    fun `the question is about files on the phone of a source that is backed up, also those seen before, and not excluded ones`() {
        fun row(key: String, status: BackupStatus = BackupStatus.NAS_GONE, source: String = "media", seen: String? = null) =
            BackupFileEntity(key, source, "u", key, "DCIM/$key/a.jpg", 1, 1, 1, status, "s", "/photo/$key", lastError = seen)
        val rows = listOf(
            row("new"), row("seen", seen = GONE_ACKNOWLEDGED), row("seenExcluded", seen = EXCLUDED_GONE_ACKNOWLEDGED), row("excluded"),
            row("both", BackupStatus.BOTH_GONE), row("phone", BackupStatus.PHONE_GONE), row("folder", source = folder.source),
        )
        val rules = MediaExclusions(folders = setOf("DCIM/excluded"))
        fun ask(rows: List<BackupFileEntity>, settings: NasSettings, rules: MediaExclusions?) =
            BackupQuestion.of(rows, rules) { it.backupBlock(settings, canReadImages = true, canReadVideos = true) }

        assertEquals(BackupQuestion(listOf("new", "seen", "seenExcluded")), ask(rows, complete, rules))
        assertEquals(
            BackupQuestion(listOf("new", "seen", "seenExcluded", "folder")),
            ask(rows, complete.copy(folders = listOf(folder)), rules),
        )
        assertNull(ask(rows.filter { it.key in setOf("excluded", "both", "phone", "folder") }, complete, rules))
        assertTrue(ask(rows, complete, null)!!.blocked)
    }

    @Test
    fun `a new backup is blocked with the reason the user can act on`() {
        fun block(name: String, source: String = "media", videos: Boolean = true, images: Boolean = true, movies: Boolean = true) =
            BackupFileEntity("k", source, "u", name, name, 1, 1, 1).backupBlock(complete.copy(includeVideos = videos), images, movies)
        assertEquals(listOf(null, null), listOf(block("a.jpg"), block("a.mp4")))
        assertEquals(listOf(null, MissingBlock.VIDEOS_OFF), listOf("a.jpg", "a.mp4").map { block(it, videos = false) })
        assertEquals(listOf(null, MissingBlock.NO_ACCESS), listOf("a.jpg", "a.mp4").map { block(it, movies = false) })
        assertEquals(MissingBlock.NO_ACCESS, block("a.jpg", images = false))
        assertEquals(MissingBlock.FOLDER_REMOVED, block("a.mp4", source = folder.source, videos = false))
    }
}
