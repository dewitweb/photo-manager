// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class NasVideoDataSourceTest {
    private val nas = FakeNas()
    private val data = ByteArray(1000) { it.toByte() }
    private val connections = mutableListOf<RemoteFs>()
    private val connection = NasVideoConnection { nas.connect().also { connections += it } }
    private val uri = Uri.parse("nas:///p/v.mp4")

    init {
        nas.put("/p/v.mp4", data)
    }

    private fun source() = NasVideoDataSource(connection, "/p/v.mp4", data.size.toLong())

    private fun NasVideoDataSource.readAll(): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64)
        while (true) {
            val n = read(buffer, 0, buffer.size)
            if (n == C.RESULT_END_OF_INPUT) return out.toByteArray()
            out.write(buffer, 0, n)
        }
    }

    @Test
    fun `reads the whole file to its end`() {
        val source = source()
        assertEquals(1000L, source.open(DataSpec(uri)))
        assertArrayEquals(data, source.readAll())
        assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(8), 0, 8))
        source.close()
    }

    @Test
    fun `seeking opens the file at the requested position and honours the length`() {
        val source = source()
        assertEquals(100L, source.open(DataSpec.Builder().setUri(uri).setPosition(700).setLength(100).build()))
        assertArrayEquals(data.copyOfRange(700, 800), source.readAll())
        source.close()

        assertEquals(50L, source.open(DataSpec.Builder().setUri(uri).setPosition(950).build()))
        assertArrayEquals(data.copyOfRange(950, 1000), source.readAll())
        source.close()
        assertEquals("one connection is reused for every seek", 1, nas.connects)
    }

    @Test
    fun `opening at the end returns no data and beyond the end fails`() {
        val source = source()
        assertEquals(0L, source.open(DataSpec.Builder().setUri(uri).setPosition(1000).build()))
        assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(8), 0, 8))
        source.close()
        assertThrows(IOException::class.java) { source.open(DataSpec.Builder().setUri(uri).setPosition(1001).build()) }
    }

    @Test
    fun `closing the connection releases it and it is not reopened`() {
        val source = source()
        source.open(DataSpec(uri))
        source.close()
        connection.close()
        assertThrows(RemoteFsException::class.java) { connections.single().stat("/p/v.mp4") }
        assertThrows(IOException::class.java) { source.open(DataSpec(uri)) }
        assertEquals(1, nas.connects)
    }

    @Test
    fun `the connection is only made when playback reads the file`() {
        source()
        assertEquals(0, nas.connects)
    }

    @Test
    fun `regression - a dropped connection is replaced once and seeking works again`() {
        val source = source()
        source.open(DataSpec(uri))
        source.close()
        connections.single().close()

        assertEquals(200L, source.open(DataSpec.Builder().setUri(uri).setPosition(800).build()))
        assertArrayEquals(data.copyOfRange(800, 1000), source.readAll())
        source.close()
        assertEquals(2, nas.connects)
    }

    @Test
    fun `regression - a failed login is not retried`() {
        var attempts = 0
        val failing = NasVideoConnection {
            attempts++
            throw AuthenticationFailedException("wrong password")
        }
        val source = NasVideoDataSource(failing, "/p/v.mp4", data.size.toLong())
        assertThrows(AuthenticationFailedException::class.java) { source.open(DataSpec(uri)) }
        assertEquals(1, attempts)
    }
}
