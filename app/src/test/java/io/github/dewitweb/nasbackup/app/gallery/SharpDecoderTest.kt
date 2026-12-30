// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.imageDecoderEnabled
import coil3.request.ErrorResult
import coil3.request.SuccessResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharpDecoderTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    // Robolectric has no working ImageDecoder; BitmapFactory gets the same size.
    private val loader = ImageLoader.Builder(context).imageDecoderEnabled(false).build()

    private fun photo(width: Int, height: Int) = tmp.newFile().also { file ->
        file.outputStream().use { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun sizeOf(file: java.io.File) = runBlocking {
        val result = loader.execute(sharpRequest(context, file))
        if (result is ErrorResult) throw result.throwable
        val image = (result as SuccessResult).image
        image.width to image.height
    }

    @Test
    fun a_photo_is_decoded_larger_than_the_screen_but_never_above_the_limit() {
        assertEquals(3000 to 30, sizeOf(photo(3000, 30)))
        assertEquals(2500 to 20, sizeOf(photo(5000, 40)))
        assertEquals(20 to 2500, sizeOf(photo(40, 5000)))
        assertEquals("not kept in memory", 0, loader.memoryCache?.size?.toInt() ?: 0)
    }

    @Test
    fun a_file_without_a_readable_size_is_not_decoded() {
        val result = runBlocking { loader.execute(sharpRequest(context, tmp.newFile().apply { writeText("no photo") })) }
        assertTrue(result is ErrorResult)
        assertNull(result.image)
    }
}
