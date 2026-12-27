package io.github.dewitweb.nasbackup.app.delete

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneTrashTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val trash = PhoneTrash(context, timeoutMillis = 1_000, shownTimeoutMillis = 900_000) {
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
    fun `a shown dialog without any answer is cancelled after the safety timeout`() = runTest {
        val deleting = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        val request = trash.requests.first()
        assertTrue(trash.launching(request))
        advanceTimeBy(900_001)
        assertFalse(deleting.await())
        trash.onResult(request.id, true)
        assertFalse(trash.launching(request))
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
}
