package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import org.junit.Assert.assertEquals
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
        assertEquals(listOf("media:1", "media:2", "media:3"), request.items.map { it.id })
        assertEquals(2, request.startIndex)
        assertEquals("content://3", request.items[2].image)
    }

    @Test
    fun `NAS viewer loads the full photo and starts at the tapped item`() {
        val a = NasMedia(RemoteEntry("/p/a.jpg", "a.jpg", 10, false, Instant.ofEpochMilli(5)), MediaKind.IMAGE)
        val b = NasMedia(RemoteEntry("/p/b.mp4", "b.mp4", 20, false, Instant.ofEpochMilli(6)), MediaKind.VIDEO)
        val state = NasGalleryState(root = "/p", path = "/p", loading = false, folder = NasFolder("/p", emptyList(), listOf(a, b)))
        val request = state.viewerRequest(b)
        assertEquals(1, request.startIndex)
        assertEquals(NasImage("/p/a.jpg", 10, 5), request.items[0].image)
        assertEquals(NasThumbnail("/p/b.mp4", 20, 6, MediaKind.VIDEO), request.items[1].preview)
    }
}
