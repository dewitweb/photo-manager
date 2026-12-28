// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.YearMonth

class ViewerItemsTest {
    @Test
    fun `phone viewer runs through all months and starts at the tapped item`() {
        fun item(n: Int) = PhoneItem("media:$n", "content://$n", "$n.jpg", MediaKind.IMAGE, BackupStatus.DONE)
        val state = PhoneGalleryState(
            loading = false,
            months = listOf(MonthGroup(YearMonth.of(2026, 12), listOf(item(1), item(2))), MonthGroup(YearMonth.of(2026, 11), listOf(item(3)))),
        )
        val request = state.viewerRequest(item(3))
        assertTrue(request.showNasPresence)
        assertEquals(listOf("media:1", "media:2", "media:3"), request.items.map { it.id })
        assertEquals(2, request.startIndex)
        assertEquals("content://3", request.items[2].image)
        val video = PhoneItem("media:4", "content://4", "4.mp4", MediaKind.VIDEO, BackupStatus.DONE)
        val videoState = PhoneGalleryState(loading = false, months = listOf(MonthGroup(YearMonth.of(2026, 12), listOf(video))))
        assertEquals(LocalVideo("content://4"), videoState.viewerRequest(video).items.single().video)
    }

    @Test
    fun `NAS viewer loads the full photo and starts at the tapped item`() {
        val a = NasMedia(RemoteEntry("/p/a.jpg", "a.jpg", 10, false, Instant.ofEpochMilli(5)), MediaKind.IMAGE)
        val b = NasMedia(RemoteEntry("/p/b.mp4", "b.mp4", 20, false, Instant.ofEpochMilli(6)), MediaKind.VIDEO)
        val state = NasGalleryState(root = "/p", path = "/p", loading = false, folder = NasFolder("/p", emptyList(), listOf(a, b)))
        val request = state.viewerRequest(b)
        assertEquals(false, request.showNasPresence)
        assertEquals(1, request.startIndex)
        assertEquals(NasImage("/p/a.jpg", 10, 5), request.items[0].image)
        assertEquals(NasThumbnail("/p/b.mp4", 20, 6, MediaKind.VIDEO), request.items[1].preview)
        assertEquals(null, request.items[0].video)
        assertEquals(NasVideo("/p/b.mp4", 20), request.items[1].video)
    }

    @Test
    fun `regression - a NAS video is never downloaded whole for the viewer`() {
        val video = NasMedia(RemoteEntry("/p/b.mp4", "b.mp4", 2_000_000_000, false, null), MediaKind.VIDEO)
        val state = NasGalleryState(root = "/p", path = "/p", loading = false, folder = NasFolder("/p", emptyList(), listOf(video)))
        val item = state.viewerRequest(video).items.single()
        assertTrue(item.image !is NasImage)
    }

    @Test
    fun `viewer shows the folder and the capture date`() {
        val phone = PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, null, folder = "DCIM/Camera", capturedAtMillis = 0)
        val item = PhoneGalleryState(loading = false, months = listOf(MonthGroup(YearMonth.of(1970, 1), listOf(phone)))).viewerRequest(phone).items.single()
        assertEquals("DCIM / Camera", item.folder)
        assertEquals(Instant.EPOCH.atZone(java.time.ZoneId.systemDefault()).toLocalDateTime(), item.takenAt)

        val nas = NasMedia(RemoteEntry("/p/Camera/2026/12/a.jpg", "a.jpg", 1, false, null), MediaKind.IMAGE)
        val state = NasGalleryState(root = "/p", path = "/p/Camera/2026/12", loading = false, folder = NasFolder("/p/Camera/2026/12", emptyList(), listOf(nas)))
        val nasItem = state.viewerRequest(nas).items.single()
        assertEquals("Camera / 2026 / 12", nasItem.folder)
        assertEquals(YearMonth.of(2026, 12), nasItem.fallbackMonth)
    }

    @Test
    fun `month is only taken from year and month folders`() {
        assertEquals(YearMonth.of(2025, 9), monthFromFolder("/p/Camera/2025/09/a.jpg"))
        assertEquals(null, monthFromFolder("/p/Camera/a.jpg"))
        assertEquals(null, monthFromFolder("/p/2025/13/a.jpg"))
    }

    @Test
    fun `EXIF dates are parsed and blanks are ignored`() {
        assertEquals(java.time.LocalDateTime.of(2026, 12, 24, 14, 32, 5), parseExifDate("2026:12:24 14:32:05"))
        assertEquals(null, parseExifDate("    :  :     :  :  "))
        assertEquals(null, parseExifDate(null))
    }

    @Test
    fun `capture date is written out in the phone's language`() {
        assertEquals(
            "do 24 december 2026, 14:32",
            formatTakenAt(java.time.LocalDateTime.of(2026, 12, 24, 14, 32), java.util.Locale.forLanguageTag("nl")),
        )
    }

    @Test
    fun `video time is shown as minutes and seconds, with hours from one hour`() {
        assertEquals("0:00", formatDuration(-1))
        assertEquals("1:05", formatDuration(65_400))
        assertEquals("1:02:03", formatDuration(3_723_000))
    }
}
