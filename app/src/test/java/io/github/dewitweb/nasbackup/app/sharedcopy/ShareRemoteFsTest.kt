// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.core.backup.ProtectedOriginalException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class ShareRemoteFsTest {
    private val f = ShareFixture()
    private val part = ShareRemoteFs.partName("own")
    private val day = ShareFixture.DAY
    private val fs: RemoteFs = ShareRemoteFs(f.HookedFs(f.nas.connect()), "/photos", part, StopCheck { true }) { null }

    @After
    fun tearDown() = f.db.close()

    @Test
    fun `only the own part is written, renamed or removed and only below the shared folder`() {
        f.nas.put("$day/$part", byteArrayOf(1))
        f.nas.put("$day/a.jpg", byteArrayOf(2))
        f.nas.put("/photo/$part", byteArrayOf(3))
        val before = f.nas.files.keys.toSet() to f.nas.dirs.toSet()
        val refused = listOf<() -> Unit>(
            { fs.openWrite("$day/a.jpg") }, { fs.openWrite("$day/.nas-backup-other.part") }, { fs.openWrite("/photo/$part") },
            { fs.delete("$day/a.jpg") }, { fs.removeFile("$day/a.jpg") }, { fs.setModifiedAt("$day/a.jpg", Instant.EPOCH) },
            { fs.setModifiedAt("/photo/$part", Instant.EPOCH) }, { fs.delete("/photo/$part") }, { fs.delete("$day/../$part") },
            { fs.rename("$day/a.jpg", "$day/b.jpg") }, { fs.rename("$day/$part", "/photo/b.jpg") }, { fs.rename("$day/$part", "$day/.b.jpg") },
            { fs.mkdirs("/photo/new") }, { fs.mkdirs("/photos/.hidden/x") }, { fs.mkdirs("/photos") }, { fs.mkdirs("/photosx") },
        )
        refused.forEachIndexed { i, call -> assertTrue("$i", runCatching(call).exceptionOrNull() is ProtectedOriginalException) }
        assertEquals(before, f.nas.files.keys.toSet() to f.nas.dirs.toSet())

        fs.setModifiedAt("$day/$part", Instant.ofEpochSecond(5))
        fs.rename("$day/$part", "$day/b.jpg")
        assertEquals(Instant.ofEpochSecond(5), f.nas.modifiedTimes["$day/b.jpg"])
    }
}
