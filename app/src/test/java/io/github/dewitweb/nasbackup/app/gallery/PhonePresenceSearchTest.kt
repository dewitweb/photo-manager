// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PhonePresenceSearchTest {
    private val nasBytes = "abc".toByteArray()
    private val entry = RemoteEntry("/p/a.jpg", "a.jpg", nasBytes.size.toLong(), false, Instant.ofEpochSecond(100))
    private val media = NasMedia(entry, MediaKind.IMAGE)
    private val fullAccess = PhoneAccess(canReadImages = true, canReadVideos = true, includeVideos = true, canReadOriginals = true, storageMounted = true)

    private fun file(id: Int, size: Long = 3) = ScannedFile("media:$id", "media", "content://media/$id", "f$id.jpg", "DCIM/", size, 1_000, 1_000)

    private class FakePhone(
        val content: Map<String, ByteArray>,
        var scan: PhoneScan,
        var epoch: Any = 1,
    ) : PhoneMedia {
        var afterScan: () -> Unit = {}
        var open: (ScannedFile) -> InputStream = { ByteArrayInputStream(content.getValue(it.key)) }

        override fun epoch(): Any = epoch
        override fun scan(includeVideos: Boolean): PhoneScan = scan.also { afterScan() }
        override fun current(file: ScannedFile): ScannedFile? = scan.files.firstOrNull { it.key == file.key }
        override fun openOriginal(file: ScannedFile): InputStream = open(file)
    }

    private class FakeRemote(var entry: RemoteEntry?, val stream: () -> InputStream) : RemoteFs {
        var opened = 0
        val closed = CountDownLatch(1)

        override fun stat(path: String) = entry
        override fun list(path: String) = emptyList<RemoteEntry>()
        override fun mkdirs(path: String) {
            throw UnsupportedOperationException()
        }
        override fun openWrite(path: String, offset: Long): OutputStream = throw UnsupportedOperationException()
        override fun openRead(path: String, offset: Long): InputStream = stream().also { opened++ }
        override fun rename(from: String, to: String) {
            throw UnsupportedOperationException()
        }
        override fun delete(path: String) {
            throw UnsupportedOperationException()
        }
        override fun close() = closed.countDown()
    }

    /** Reads nothing until the connection closes, then fails like a closed SSH channel. */
    private class StalledStream(val remote: () -> FakeRemote) : InputStream() {
        val started = CountDownLatch(1)
        override fun read(): Int {
            started.countDown()
            remote().closed.await(10, TimeUnit.SECONDS)
            throw IOException("closed")
        }
    }

    private val saved = mutableListOf<FoundMatch>()

    private fun search(
        phone: FakePhone,
        remote: FakeRemote = FakeRemote(entry) { ByteArrayInputStream(nasBytes) },
        access: PhoneAccess = fullAccess,
        save: SaveResult = SaveResult.SAVED,
        stallMillis: Long = PhoneSearch.STALL_MS,
        unseenStorage: Boolean = false,
    ) = PhoneSearch(
        access = { access },
        phone = phone,
        connect = { remote },
        scanEpoch = { 7 },
        save = { saved += it; save },
        unseenStorage = { unseenStorage },
        stallMillis = stallMillis,
    )

    private fun phoneWith(vararg files: Pair<ScannedFile, String>, skipped: Int = 0, pending: Int? = 0) = FakePhone(
        files.associate { (f, c) -> f.key to c.toByteArray() },
        PhoneScan(files.map { it.first }, skipped, pending),
    )

    @Test
    fun `same size with other content is not found, and nothing is saved`() = runBlocking {
        val result = search(phoneWith(file(1) to "abd")).search(media)

        assertEquals(PhoneSearchResult(PhonePresence.ABSENT, PresenceReason.NOT_FOUND), result)
        assertEquals(emptyList<FoundMatch>(), saved)
    }

    @Test
    fun `without a file of the same size it is not found and no NAS bytes are read`() = runBlocking {
        val remote = FakeRemote(entry) { ByteArrayInputStream(nasBytes) }
        val result = search(phoneWith(file(1, size = 4) to "abcd"), remote).search(media)

        assertEquals(PhoneSearchResult(PhonePresence.ABSENT, PresenceReason.NOT_FOUND), result)
        assertEquals(0, remote.opened)
    }

    @Test
    fun `one match is saved and shown as found`() = runBlocking {
        val result = search(phoneWith(file(1) to "abd", file(2) to "abc")).search(media)

        assertEquals(PhoneSearchResult(PhonePresence.PRESENT, PresenceReason.FOUND), result)
        assertEquals(listOf("media:2"), saved.map { it.file.key })
        assertEquals("/p/a.jpg", saved.single().remotePath)
        assertEquals(PhonePresence.PRESENT, search(phoneWith(file(1) to "abc"), save = SaveResult.NOT_SAVED).search(media).presence)
        assertEquals(
            PhoneSearchResult(PhonePresence.UNKNOWN, PresenceReason.PHONE_CHANGED),
            search(phoneWith(file(1) to "abc"), save = SaveResult.CHANGED).search(media),
        )
        assertEquals(
            PhoneSearchResult(PhonePresence.UNKNOWN, PresenceReason.NAS_CHANGED),
            search(phoneWith(file(1) to "abc"), save = SaveResult.NAS_CHANGED).search(media),
        )
        assertEquals(
            PhoneSearchResult(PhonePresence.UNKNOWN, PresenceReason.NAS_ERROR),
            search(phoneWith(file(1) to "abc"), save = SaveResult.NAS_ERROR).search(media),
        )
    }

    @Test
    fun `several matches are present but not saved`() = runBlocking {
        val result = search(phoneWith(file(1) to "abc", file(2) to "abc")).search(media)

        assertEquals(PhoneSearchResult(PhonePresence.PRESENT, PresenceReason.FOUND_NOT_SAVED), result)
        assertEquals(emptyList<FoundMatch>(), saved)
    }

    @Test
    fun `an incomplete view of the phone is unknown, never not found`() = runBlocking {
        fun unknown(reason: PresenceReason) = PhoneSearchResult(PhonePresence.UNKNOWN, reason)
        val wrong = file(1) to "abd"

        assertEquals(unknown(PresenceReason.SCAN_FAILED), search(phoneWith(wrong, skipped = 1)).search(media))
        assertEquals(unknown(PresenceReason.SCAN_FAILED), search(phoneWith(wrong, pending = null)).search(media))
        assertEquals(unknown(PresenceReason.PENDING), search(phoneWith(wrong, pending = 1)).search(media))
        assertEquals(unknown(PresenceReason.NOT_MOUNTED), search(phoneWith(wrong), access = fullAccess.copy(storageMounted = false)).search(media))
        assertEquals(unknown(PresenceReason.NO_ACCESS), search(phoneWith(wrong), access = fullAccess.copy(canReadImages = false)).search(media))
        assertEquals(unknown(PresenceReason.NO_ORIGINAL), search(phoneWith(wrong), access = fullAccess.copy(canReadOriginals = false)).search(media))
        assertEquals(
            unknown(PresenceReason.VIDEOS_OFF),
            search(phoneWith(wrong), access = fullAccess.copy(includeVideos = false)).search(media.copy(kind = MediaKind.VIDEO)),
        )
        val unreadable = phoneWith(wrong).apply { open = { throw IOException("gone") } }
        assertEquals(unknown(PresenceReason.UNREADABLE), search(unreadable).search(media))
        val truncated = phoneWith(wrong).apply { open = { ByteArrayInputStream("ab".toByteArray()) } }
        assertEquals(unknown(PresenceReason.UNREADABLE), search(truncated).search(media))
        // A known phone file on a memory card that is gone: an empty or other scan proves nothing.
        assertEquals(unknown(PresenceReason.NOT_MOUNTED), search(phoneWith(), unseenStorage = true).search(media))
        assertEquals(unknown(PresenceReason.NOT_MOUNTED), search(phoneWith(wrong), unseenStorage = true).search(media))
        assertEquals(emptyList<FoundMatch>(), saved)
    }

    @Test
    fun `a change on the phone or the NAS during the search gives no result`() = runBlocking {
        val phone = phoneWith(file(1) to "abc").apply { afterScan = { epoch = 2 } }
        assertEquals(PhoneSearchResult(PhonePresence.UNKNOWN, PresenceReason.PHONE_CHANGED), search(phone).search(media))

        val remote = FakeRemote(entry) { ByteArrayInputStream(nasBytes) }
        val nasEdit = phoneWith(file(1) to "abc").apply { afterScan = { remote.entry = entry.copy(modifiedAt = Instant.ofEpochSecond(200)) } }
        assertEquals(PhoneSearchResult(PhonePresence.UNKNOWN, PresenceReason.NAS_CHANGED), search(nasEdit, remote).search(media))

        val changedBefore = FakeRemote(entry.copy(size = 4)) { ByteArrayInputStream(nasBytes) }
        assertEquals(PhoneSearchResult(PhonePresence.UNKNOWN, PresenceReason.NAS_CHANGED), search(phoneWith(file(1) to "abc"), changedBefore).search(media))
        assertEquals(emptyList<FoundMatch>(), saved)
    }

    @Test
    fun `cancelling closes the NAS connection`() = runBlocking {
        lateinit var remote: FakeRemote
        val stalled = StalledStream { remote }
        remote = FakeRemote(entry) { stalled }
        val job = launch(kotlinx.coroutines.Dispatchers.Default) { search(phoneWith(file(1) to "abc"), remote).search(media) }
        assertTrue(stalled.started.await(5, TimeUnit.SECONDS))

        withTimeout(5_000) { job.cancelAndJoin() }

        assertEquals(0L, remote.closed.count)
        assertEquals(emptyList<FoundMatch>(), saved)
    }

    @Test
    fun `a stalled read ends the search, a slow read that progresses does not`() = runBlocking {
        lateinit var remote: FakeRemote
        remote = FakeRemote(entry) { StalledStream { remote } }
        val stalled = search(phoneWith(file(1) to "abc"), remote, stallMillis = 200).search(media)
        assertEquals(PhoneSearchResult(PhonePresence.UNKNOWN, PresenceReason.NAS_ERROR), stalled)

        val big = ByteArray(20) { it.toByte() }
        val slow = object : InputStream() {
            var at = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (at == big.size) return -1
                Thread.sleep(60)
                b[off] = big[at++]
                return 1
            }
        }
        val bigEntry = entry.copy(size = big.size.toLong())
        val phone = FakePhone(mapOf("media:1" to big), PhoneScan(listOf(file(1, size = 20)), 0, 0))
        val result = search(phone, FakeRemote(bigEntry) { slow }, stallMillis = 200).search(NasMedia(bigEntry, MediaKind.IMAGE))

        assertEquals(PhoneSearchResult(PhonePresence.PRESENT, PresenceReason.FOUND), result)
    }
}
