// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.testing.FakeNas
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NasBrowserTest {
    private val nas = FakeNas()

    @Test
    fun `lists year and month folders newest first, named folders alphabetically after them`() {
        listOf("/p/2024", "/p/2026", "/p/2025", "/p/whatsApp", "/p/Camera").forEach { nas.connect().use { c -> c.mkdirs(it) } }
        val folder = nas.connect().use { NasBrowser().list(it, "/p") }
        assertEquals(listOf("2026", "2025", "2024", "Camera", "whatsApp"), folder.folders.map { it.name })
    }

    @Test
    fun `lists only photos and videos and skips Synology folders, hidden files, unfinished uploads and database backups`() {
        nas.put("/p/a.jpg", byteArrayOf(1))
        nas.put("/p/b.MP4", byteArrayOf(1))
        nas.put("/p/notes.txt", byteArrayOf(1))
        nas.put("/p/.hidden.jpg", byteArrayOf(1))
        nas.put("/p/.c.jpg.part", byteArrayOf(1))
        nas.put("/p/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(1))
        nas.put("/p/#recycle/old.jpg", byteArrayOf(1))
        nas.put("/p/photomanager backup/photomanager-20260101T000000Z-0123abcd.db", byteArrayOf(1))

        val folder = nas.connect().use { NasBrowser().list(it, "/p") }

        assertEquals(emptyList<String>(), folder.folders.map { it.name })
        assertEquals(listOf("b.MP4" to MediaKind.VIDEO, "a.jpg" to MediaKind.IMAGE), folder.media.map { it.name to it.kind })
    }

    @Test
    fun `recognises media by extension`() {
        assertEquals(MediaKind.IMAGE, MediaTypes.kindOf("IMG.HEIC"))
        assertEquals(MediaKind.VIDEO, MediaTypes.kindOf("clip.mov"))
        assertNull(MediaTypes.kindOf("README"))
    }

    @Test
    fun `reads the best available Synology thumbnail, or none`() {
        nas.put("/p/@eaDir/a.jpg/SYNOPHOTO_THUMB_XL.jpg", byteArrayOf(7))
        nas.connect().use { remote ->
            assertEquals(listOf<Byte>(7), SynologyThumbnails.read(remote, "/p/a.jpg", SynologyThumbnails.Size.MEDIUM)?.toList())
            assertNull(SynologyThumbnails.read(remote, "/p/b.jpg", SynologyThumbnails.Size.MEDIUM))
        }
    }

    @Test
    fun `Synology thumbnail candidates start with the requested size`() {
        assertEquals(
            listOf(
                "/p/2026/12/@eaDir/a b.jpg/SYNOPHOTO_THUMB_M.jpg",
                "/p/2026/12/@eaDir/a b.jpg/SYNOPHOTO_THUMB_XL.jpg",
                "/p/2026/12/@eaDir/a b.jpg/SYNOPHOTO_THUMB_SM.jpg",
            ),
            SynologyThumbnails.candidates("/p/2026/12/a b.jpg", SynologyThumbnails.Size.MEDIUM),
        )
    }
}
