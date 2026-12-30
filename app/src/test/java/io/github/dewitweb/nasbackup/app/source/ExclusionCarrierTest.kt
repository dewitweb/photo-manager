// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import org.junit.Assert.assertEquals
import org.junit.Test

class ExclusionCarrierTest {
    private val photo = file(1)
    private val excluded = ExcludedPhoto.of(photo)

    private fun file(id: Int, path: String = "DCIM/Camera/a.jpg") =
        ScannedFile("media:$id", "media", "u$id", path.substringAfterLast('/'), path, 10, 20, 30)

    private fun row(file: ScannedFile, sha: String? = null) = BackupFileEntity(
        file.key, "media", file.uri, file.name, file.relativePath, file.size, file.modifiedAt, file.capturedAt, sha256 = sha,
    )

    private fun carried(vararg scanned: ScannedFile, known: List<BackupFileEntity> = listOf(row(photo)), covers: Boolean = true) =
        setOf(excluded).carried(scanned.toList(), known) { covers }

    private fun to(file: ScannedFile) = mapOf(excluded to ExcludedPhoto.of(file))

    @Test
    fun `an unchanged photo needs no change, an edited or moved one is refreshed`() {
        assertEquals(emptyMap<Any, Any>(), carried(photo))
        val edited = photo.copy(size = 11, modifiedAt = 21)
        assertEquals(to(edited), carried(edited))
        val moved = file(1, "Pictures/a.jpg")
        assertEquals(to(moved), carried(moved))
    }

    @Test
    fun `a photo never backed up is followed to the one new file that looks the same`() {
        val moved = file(9, "Pictures/a.jpg")
        assertEquals(to(moved), carried(moved, file(8, "DCIM/Camera/b.jpg")))
        // Also when its key was given to another file at once.
        assertEquals(to(moved), carried(moved, file(1, "DCIM/Camera/b.jpg")))
    }

    @Test
    fun `two files that look the same are never guessed between`() {
        assertEquals(emptyMap<Any, Any>(), carried(file(8, "Pictures/a.jpg"), file(9, "Download/a.jpg")))
    }

    @Test
    fun `a file known before that looks the same is another photo`() {
        val copy = file(2, "Pictures/a.jpg")
        assertEquals(emptyMap<Any, Any>(), carried(copy, known = listOf(row(photo), row(copy))))
        // The other one may be the photo that moved.
        assertEquals(emptyMap<Any, Any>(), carried(file(9, "Download/a.jpg"), known = listOf(row(photo), row(copy))))
    }

    @Test
    fun `nothing moves for another date, a known content, an unseen storage or a photo without a record`() {
        val moved = file(9, "Pictures/a.jpg")
        assertEquals(emptyMap<Any, Any>(), carried(moved.copy(modifiedAt = 21)))
        assertEquals(emptyMap<Any, Any>(), carried(moved, known = listOf(row(photo, sha = "s"))))
        assertEquals(emptyMap<Any, Any>(), carried(moved, covers = false))
        assertEquals(emptyMap<Any, Any>(), carried(moved, known = emptyList()))
    }

    @Test
    fun `regression - a backed-up photo whose key was given to another file is followed to the one that looks the same`() {
        val moved = file(9)
        val reused = file(1, "DCIM/Camera/b.jpg")
        val known = listOf(row(photo, sha = "s"))
        assertEquals(to(moved), carried(moved, reused, known = known))
        assertEquals(emptyMap<Any, Any>(), carried(moved, file(8, "Pictures/a.jpg"), reused, known = known))
    }

    @Test
    fun `a key given to another file earlier does not follow anything`() {
        val other = file(1, "DCIM/Camera/b.jpg")
        assertEquals(emptyMap<Any, Any>(), carried(other, file(9, "Pictures/a.jpg"), known = listOf(row(other))))
    }

    @Test
    fun `regression - a photo whose NAS copy the user deleted is followed by its look, as the scan drops its record`() {
        val moved = file(9)
        val excludedRow = row(photo, sha = "s").copy(status = BackupStatus.EXCLUDED)
        assertEquals(to(moved), carried(moved, known = listOf(excludedRow)))
        assertEquals(emptyMap<Any, Any>(), carried(moved, known = listOf(excludedRow), covers = false))
    }
}
