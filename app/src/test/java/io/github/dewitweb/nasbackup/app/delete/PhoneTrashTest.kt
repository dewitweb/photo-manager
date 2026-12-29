// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneTrashTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val trash = PhoneTrash(context, timeoutMillis = 1_000) {
        PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE).intentSender
    }

    @Test
    fun `regression - a confirmation without answer counts as cancelled and later deletes still work`() = runTest {
        val first = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        val lost = trash.requests.first()
        advanceTimeBy(1_001)
        assertFalse(first.await())
        assertFalse(trash.launching(lost))

        val second = async { trash.trash(listOf("content://media/2")) }
        runCurrent()
        val request = trash.requests.first()
        assertTrue(trash.launching(request))
        trash.onResult(request.id, true)
        assertTrue(second.await())
    }

    @Test
    fun `regression - a confirmation answered long after it was shown is still applied`() = runTest {
        val deleting = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        val request = trash.requests.first()
        assertTrue(trash.launching(request))
        advanceTimeBy(600_000)
        assertFalse(deleting.isCompleted)
        trash.onResult(request.id, true)
        assertTrue(deleting.await())
    }

    @Test
    fun `regression - a stale dialog result does not complete a newer request`() = runTest {
        val first = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        val old = trash.requests.first()
        trash.launching(old)
        trash.onResult(old.id, false)
        assertFalse(first.await())

        val second = async { trash.trash(listOf("content://media/2")) }
        runCurrent()
        val request = trash.requests.first()
        trash.launching(request)
        trash.onResult(old.id, true)
        runCurrent()
        assertFalse(second.isCompleted)
        trash.onResult(request.id, false)
        assertFalse(second.await())
    }

    @Test
    fun `regression - closing the activity while its dialog is shown cancels and later deletes still work`() = runTest {
        val first = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        val shown = trash.requests.first()
        assertTrue(trash.launching(shown))
        trash.abandonShown()
        assertFalse(first.await())
        trash.onResult(shown.id, true)

        val second = async { trash.trash(listOf("content://media/2")) }
        runCurrent()
        val request = trash.requests.first()
        assertTrue(trash.launching(request))
        trash.onResult(request.id, true)
        assertTrue(second.await())
    }

    @Test
    fun `regression - an old dialog answered after any delay completes only its own request`() = runTest {
        val first = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        val old = trash.requests.first()
        assertTrue(trash.launching(old))

        val second = async { trash.trash(listOf("content://media/2")) }
        advanceTimeBy(3_600_000)
        assertNull(withTimeoutOrNull(1) { trash.requests.first() })
        assertFalse(first.isCompleted)

        trash.onResult(old.id, true)
        assertTrue(first.await())
        runCurrent()
        val next = trash.requests.first()
        assertTrue(trash.launching(next))
        trash.onResult(old.id, true)
        runCurrent()
        assertFalse(second.isCompleted)
        trash.onResult(next.id, false)
        assertFalse(second.await())
    }

    @Test
    fun `a dialog shown just before the launch timeout waits for the answer`() = runTest {
        val deleting = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        val request = trash.requests.first()
        advanceTimeBy(999)
        assertTrue(trash.launching(request))
        advanceTimeBy(5_000)
        assertFalse(deleting.isCompleted)
        trash.onResult(request.id, true)
        assertTrue(deleting.await())
    }

    @Test
    fun `regression - an activity destroyed to be recreated keeps the shown request for its result`() = runTest {
        val deleting = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        val request = trash.requests.first()
        assertTrue(trash.launching(request))

        trash.onActivityDestroyed(finishing = false)
        runCurrent()
        assertFalse(deleting.isCompleted)
        trash.onResult(request.id, true)
        assertTrue(deleting.await())
    }

    @Test
    fun `a finishing activity cancels the shown request`() = runTest {
        val deleting = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        assertTrue(trash.launching(trash.requests.first()))
        trash.onActivityDestroyed(finishing = true)
        assertFalse(deleting.await())
    }

    @Test
    fun `declined, then granted clears the decline, then revoked asks again`() {
        var declined = true
        assertFalse(ManageMediaPrompt.shouldAsk(declined, granted = true))

        declined = ManageMediaPrompt.declinedAfter(declined, granted = true)
        assertFalse(declined)

        assertTrue(ManageMediaPrompt.shouldAsk(declined, granted = false))
    }

    @Test
    fun `declined without access stays declined and is not asked again`() {
        val declined = ManageMediaPrompt.declinedAfter(true, granted = false)
        assertTrue(declined)
        assertFalse(ManageMediaPrompt.shouldAsk(declined, granted = false))
    }

    @Test
    fun `regression - Files URIs from the scanner become Images or Video URIs for the trash request`() {
        val file = "content://media/external/file/42"
        assertEquals("content://media/external/images/media/42", TrashUris.forTrash(file, MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE))
        assertEquals("content://media/external/video/media/42", TrashUris.forTrash(file, MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO))
        assertEquals(file, TrashUris.forTrash(file, null))
        val image = "content://media/external/images/media/42"
        assertEquals(image, TrashUris.forTrash(image, MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE))
    }

    @Test
    fun `a request built ahead is shown only when its step runs`() = runTest {
        var created = 0
        val counted = PhoneTrash(context, timeoutMillis = 1_000) {
            created++
            PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE).intentSender
        }
        val ask = counted.request("r-1", listOf("content://media/1"))
        assertEquals(1, created)
        runCurrent()
        assertNull(withTimeoutOrNull(1) { counted.requests.first() })

        val answer = async { ask() }
        runCurrent()
        val request = counted.requests.first()
        assertEquals("r-1", request.id)
        assertTrue(counted.launching(request))
        // A result for another request (a stale dialog, or one of a process that died) is not this request's answer.
        assertFalse(counted.onResult("r-0", false))
        assertTrue(counted.onResult(request.id, true))
        assertTrue(answer.await())
        assertFalse(counted.onResult(request.id, true))
    }

    @Test
    fun `visible only while requests are collected, also when a new activity starts before the old one stops`() = runTest {
        assertFalse(trash.visible.value)
        val old = launch { trash.requests.collect {} }
        runCurrent()
        assertTrue(trash.visible.value)
        val new = launch { trash.requests.collect {} }
        runCurrent()
        old.cancelAndJoin()
        assertTrue(trash.visible.value)
        new.cancelAndJoin()
        assertFalse(trash.visible.value)

        // Stopped while a confirmation waits for its answer.
        val asking = launch { trash.requests.collect { it.awaitDone() } }
        val deleting = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        assertTrue(trash.visible.value)
        asking.cancelAndJoin()
        assertFalse(trash.visible.value)
        assertFalse(deleting.await())
    }
}
