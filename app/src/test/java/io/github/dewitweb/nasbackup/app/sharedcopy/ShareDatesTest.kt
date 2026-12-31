// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class ShareDatesTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val now = Instant.parse("2026-12-31T18:00:00Z")

    private fun day(name: String, embedded: String?) = ShareDates.certain(name, embedded?.let(Instant::parse)?.let { EmbeddedDate(it.atZone(zone).toLocalDate(), it) }, zone, now)

    private fun embedded(day: String, at: String) = EmbeddedDate(LocalDate.parse(day), Instant.parse(at))

    private fun file(name: String) = ScannedFile("media:1", "media", "content://media/1", name, name, 1, 1, 1)

    @Test
    fun `the EXIF day is the local one, the moment uses the offset when there is one`() {
        assertEquals(embedded("2026-12-31", "2026-12-31T22:30:00Z"), ShareDates.exif("2026:12:31 23:30:00", null, zone))
        assertEquals(embedded("2026-06-30", "2026-06-30T21:30:00Z"), ShareDates.exif("2026:06:30 23:30:00", "  ", zone))
        val away = ShareDates.exif("2026:12:30 23:30:00", "-05:00", zone)
        assertEquals(embedded("2026-12-30", "2026-12-31T04:30:00Z"), away)
        assertEquals(LocalDate.of(2026, 12, 30), ShareDates.certain("a.jpg", away, zone, now)!!.day)
        assertEquals(embedded("2026-12-31", "2026-12-31T22:30:00Z"), ShareDates.exif("2026:12:31 23:30:00", "   :  ", zone))
    }

    @Test
    fun `EXIF dates that do not exist are no date`() {
        for (text in listOf(null, "", "0000:00:00 00:00:00", "    :  :     :  :  ", "2026:02:30 10:00:00", "2026:13:01 10:00:00", "2026-12-31")) {
            assertNull(text, ShareDates.exif(text, null, zone))
        }
    }

    @Test
    fun `a video date is UTC, so the day can be the next one in the zone`() {
        val at = ShareDates.video("20261230T233000.000Z", zone)
        assertEquals(embedded("2026-12-31", "2026-12-30T23:30:00Z"), at)
        assertEquals(LocalDate.of(2026, 12, 31), ShareDates.certain("clip.mp4", at, zone, now)!!.day)
        for (text in listOf(null, "", "2026", "20260230T100000.000Z", "20261231T100000")) assertNull(text, ShareDates.video(text, zone))
    }

    @Test
    fun `an implausible date in the file is not used, the file name is`() {
        for (wrong in listOf("1904-01-01T00:00:00Z", "1970-01-01T00:00:00Z", "1980-01-01T00:00:00Z", "2027-01-02T00:00:00Z", "2099-01-01T00:00:00Z")) {
            assertNull(wrong, day("holiday.jpg", wrong))
            assertEquals(ShareDate(LocalDate.of(2026, 12, 24), Instant.parse("2026-12-24T09:15:30Z"), ShareDateOrigin.FILE_NAME), day("IMG_20261224_101530.jpg", wrong))
        }
        assertNull(day("IMG_20991231_101530.jpg", null))
        assertNull(day("IMG_19700101_000000.jpg", null))
    }

    @Test
    fun `the date in the file goes before the name, and a name with only a day gives noon`() {
        assertEquals(
            ShareDate(LocalDate.of(2026, 5, 1), Instant.parse("2026-05-01T08:00:00Z"), ShareDateOrigin.FILE),
            day("IMG-20260612-WA0001.jpg", "2026-05-01T08:00:00Z"),
        )
        assertEquals(
            ShareDate(LocalDate.of(2026, 6, 12), Instant.parse("2026-06-12T10:00:00Z"), ShareDateOrigin.FILE_NAME),
            day("IMG-20260612-WA0001.jpg", null),
        )
    }

    @Test
    fun `reads the original date of a photo and only the recording date of a video`() {
        val content = mutableMapOf<String, ByteArray>()
        val reader = PhoneEmbeddedDates(
            openPhoto = { ByteArrayInputStream(content[it.name] ?: throw FileNotFoundException(it.name)) },
            videoText = { if (it.name == "a.mp4") "20261231T120000.000Z" else null },
        )
        content["a.jpg"] = jpeg(0x9003 to "2026:12:31 23:30:00")
        content["offset.jpg"] = jpeg(0x9003 to "2026:12:31 23:30:00", 0x9011 to "+03:00")
        content["scan.jpg"] = jpeg(0x9004 to "2026:12:31 23:30:00")
        content["damaged.jpg"] = jpeg(0x9003 to "2026:12:31 23:30:00").copyOf(30)
        content["text.jpg"] = "no photo".toByteArray()

        assertEquals(embedded("2026-12-31", "2026-12-31T22:30:00Z"), reader.read(file("a.jpg"), zone))
        assertEquals(embedded("2026-12-31", "2026-12-31T20:30:00Z"), reader.read(file("offset.jpg"), zone))
        for (name in listOf("scan.jpg", "damaged.jpg", "text.jpg", "b.mp4")) assertNull(name, reader.read(file(name), zone))
        assertEquals(embedded("2026-12-31", "2026-12-31T12:00:00Z"), reader.read(file("a.mp4"), zone))
        assertTrue(runCatching { reader.read(file("gone.jpg"), zone) }.exceptionOrNull() is FileNotFoundException)
    }

    /** A JPEG without a picture, with these text tags in its Exif folder. */
    private fun jpeg(vararg tags: Pair<Int, String>): ByteArray {
        val texts = tags.map { (it.second + "\u0000").toByteArray() }
        val dataStart = 8 + 18 + 2 + tags.size * 12 + 4
        val tiff = ByteBuffer.allocate(dataStart + texts.sumOf { it.size }).order(ByteOrder.LITTLE_ENDIAN)
        tiff.put("II".toByteArray()).putShort(42).putInt(8)
        tiff.putShort(1).putShort(0x8769.toShort()).putShort(4).putInt(1).putInt(26).putInt(0)
        tiff.putShort(tags.size.toShort())
        var at = dataStart
        tags.forEachIndexed { i, (tag, _) ->
            tiff.putShort(tag.toShort()).putShort(2).putInt(texts[i].size).putInt(at)
            at += texts[i].size
        }
        tiff.putInt(0)
        texts.forEach(tiff::put)
        val segment = "Exif\u0000\u0000".toByteArray() + tiff.array()
        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte()))
            write(ByteBuffer.allocate(2).putShort((segment.size + 2).toShort()).array())
            write(segment)
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
    }
}
