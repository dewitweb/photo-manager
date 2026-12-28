// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import io.github.dewitweb.nasbackup.app.gallery.PhonePresence
import io.github.dewitweb.nasbackup.app.gallery.PhoneSearchResult
import io.github.dewitweb.nasbackup.app.gallery.PresenceReason
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

class NasIndexPhoneMatchTest {
    private var bytes = "abc".toByteArray()
    private var access = true
    private val time = Instant.ofEpochSecond(1)
    private val remote = object : RemoteFs {
        override fun lstat(path: String) = if (path == "/photos/a.jpg") {
            RemoteNode(RemoteNodeType.FILE, bytes.size.toLong(), time)
        } else {
            RemoteNode(RemoteNodeType.DIRECTORY, 0, time)
        }
        override fun stat(path: String): RemoteEntry? = error("not used")
        override fun list(path: String): List<RemoteEntry> = error("not used")
        override fun openRead(path: String, offset: Long): InputStream = ByteArrayInputStream(bytes)
        override fun mkdirs(path: String): Unit = error("read only")
        override fun openWrite(path: String, offset: Long): OutputStream = error("read only")
        override fun rename(from: String, to: String): Unit = error("read only")
        override fun delete(path: String): Unit = error("read only")
        override fun close() = Unit
    }
    private val scan = NasIndexScan(remote, NasIndexBinding("scope", "/photos", "/photos", 1), { true })

    @Test fun `absence requires complete access throughout`() = runBlocking {
        val match = NasIndexPhoneMatch(scan, { access }, { 1 }) {
            PhoneSearchResult(PhonePresence.ABSENT, PresenceReason.NOT_FOUND)
        }
        assertEquals(PhonePresence.ABSENT, match.check("/photos/a.jpg"))
        access = false
        assertEquals(PhonePresence.UNKNOWN, match.check("/photos/a.jpg"))
    }

    @Test fun `changed NAS bytes or incomplete phone search remain unknown`() = runBlocking {
        val changed = NasIndexPhoneMatch(scan, { access }, { 1 }) {
            bytes = "xyz".toByteArray()
            PhoneSearchResult(PhonePresence.ABSENT, PresenceReason.NOT_FOUND)
        }
        assertEquals(PhonePresence.UNKNOWN, changed.check("/photos/a.jpg"))
        val incomplete = NasIndexPhoneMatch(scan, { access }, { 1 }) {
            PhoneSearchResult(PhonePresence.UNKNOWN, PresenceReason.UNREADABLE)
        }
        assertEquals(PhonePresence.UNKNOWN, incomplete.check("/photos/a.jpg"))
    }

    @Test fun `phone changes during NAS recheck invalidate absence`() = runBlocking {
        var epoch = 1
        val match = NasIndexPhoneMatch(scan, { access }, { epoch }) {
            epoch++
            PhoneSearchResult(PhonePresence.ABSENT, PresenceReason.NOT_FOUND)
        }
        assertEquals(PhonePresence.UNKNOWN, match.check("/photos/a.jpg"))
    }
}
