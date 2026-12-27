package io.github.dewitweb.nasbackup.app.restore

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker.Result
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RestoreWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun `finished restores succeed, an unreachable NAS is retried a few times and login problems are not`() {
        assertTrue(RestoreWorker.toResult(RestoreReport(1, 1, listOf("/x.jpg")), attempt = 0) is Result.Success)
        val unreachable = RestoreReport(0, 0, emptyList(), listOf("/x.jpg"), RemoteFsException("timeout"))
        assertTrue(RestoreWorker.toResult(unreachable, attempt = 0) is Result.Retry)
        assertTrue(RestoreWorker.toResult(unreachable, attempt = 10) is Result.Failure)
        val wrongPassword = unreachable.copy(stoppedBy = AuthenticationFailedException("no"))
        assertTrue(RestoreWorker.toResult(wrongPassword, attempt = 0) is Result.Failure)
    }

    @Test
    fun `the summary counts files that were not restored as failed`() {
        val text = RestoreWorker.summaryText(context, RestoreReport(3, 2, listOf("/a.jpg"), listOf("/b.jpg"), RemoteFsException("x")))
        assertTrue(text, text.contains("3") && text.contains("2") && text.contains("Mislukt: 2"))
    }
}
