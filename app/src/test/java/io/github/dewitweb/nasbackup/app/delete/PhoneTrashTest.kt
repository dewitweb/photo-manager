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
    private val trash = PhoneTrash(context, timeoutMillis = 1_000) {
        PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE).intentSender
    }

    @Test
    fun `regression - a confirmation without answer counts as cancelled and later deletes still work`() = runTest {
        val first = async { trash.trash(listOf("content://media/1")) }
        runCurrent()
        val lost = trash.requests.first()
        trash.launching(lost)
        advanceTimeBy(1_001)
        assertFalse(first.await())
        assertFalse(lost.pending)

        val second = async { trash.trash(listOf("content://media/2")) }
        runCurrent()
        val request = trash.requests.first()
        assertTrue(request.pending)
        trash.launching(request)
        trash.onResult(true)
        assertTrue(second.await())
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
}
