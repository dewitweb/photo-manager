// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.MediaKind.IMAGE
import io.github.dewitweb.nasbackup.core.media.MediaKind.VIDEO
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneFoldersTest {
    private fun folder(path: String, kind: MediaKind = IMAGE) =
        PhoneFolders.forNasPath("/photo/Telefoon", path, kind)

    @Test
    fun `camera photos and photos without a category go back to the camera folder`() {
        assertEquals("DCIM/Camera/", folder("/photo/Telefoon/Camera/2026/03/a.jpg"))
        assertEquals("DCIM/Camera/", folder("/photo/Telefoon/camera/2026/03/v.mp4", VIDEO))
        assertEquals("DCIM/Camera/", folder("/photo/Telefoon/2026/03/a.jpg"))
        assertEquals("DCIM/Camera/", folder("/photo/Telefoon/a.jpg"))
    }

    @Test
    fun `screenshots go to Pictures and other categories to Pictures or Movies by kind`() {
        assertEquals("Pictures/Screenshots/", folder("/photo/Telefoon/Screenshots/2026/03/s.png"))
        assertEquals("Pictures/WhatsApp/", folder("/photo/Telefoon/WhatsApp/2026/03/w.jpg"))
        assertEquals("Movies/WhatsApp/", folder("/photo/Telefoon/WhatsApp/2026/03/w.mp4", VIDEO))
    }

    @Test
    fun `a category named after a standard folder is not nested in itself`() {
        assertEquals("Pictures/", folder("/photo/Telefoon/Pictures/2026/03/p.jpg"))
        assertEquals("Movies/", folder("/photo/Telefoon/Movies/2026/03/m.mp4", VIDEO))
        assertEquals("Pictures/Movies/", folder("/photo/Telefoon/Movies/2026/03/m.jpg"))
        assertEquals("DCIM/", folder("/photo/Telefoon/DCIM/2026/03/d.jpg"))
    }

    @Test
    fun `regression - a file of an earlier NAS folder keeps a well-known app folder, and any other folder name is not guessed`() {
        assertEquals(folder("/photo/Telefoon/Screenshots/2025/01/x.png"), folder("/old/Screenshots/2025/01/x.png"))
        assertEquals("Movies/WhatsApp/", folder("/photo/Telefoon2/WhatsApp/2025/01/w.mp4", VIDEO))
        assertEquals("DCIM/Camera/", folder("/old/Camera/2025/01/a.jpg"))
        // "Backup" can be the earlier NAS folder itself.
        assertEquals("DCIM/Camera/", folder("/home/Backup/2025/01/a.jpg"))
        assertEquals("DCIM/Camera/", folder("/old/Screenshots/x.png"))
        // Inside the folder set now its first subfolder decides, as before.
        assertEquals("Pictures/Trips/", folder("/photo/Telefoon/Trips/Screenshots/2025/01/x.png"))
    }
}
