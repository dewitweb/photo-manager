package io.github.dewitweb.nasbackup.app.share

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareControllerTest {
    private val media = listOf(NasMedia(RemoteEntry("/p/v.mp4", "v.mp4", 100, false, null), MediaKind.VIDEO))

    @Test
    fun `a NAS download survives a recreated activity and its share is delivered once`() = runTest {
        val downloaded = CompletableDeferred<Unit>()
        val send = Intent(Intent.ACTION_SEND)
        val controller = ShareController(
            phoneIntent = { error("not used") },
            nasIntent = { _, onProgress ->
                onProgress(ShareProgress(50, 100))
                downloaded.await()
                send
            },
            scope = backgroundScope,
        )
        val first = mutableListOf<ShareEvent>()
        val firstActivity = launch(UnconfinedTestDispatcher(testScheduler)) { controller.events.collect { first += it } }

        controller.shareNas(media)
        testScheduler.runCurrent()
        assertEquals(ShareProgress(50, 100), controller.progress.value)
        firstActivity.cancel()

        val second = mutableListOf<ShareEvent>()
        val secondActivity = launch(UnconfinedTestDispatcher(testScheduler)) { controller.events.collect { second += it } }
        downloaded.complete(Unit)
        testScheduler.runCurrent()

        assertEquals(emptyList<ShareEvent>(), first)
        assertEquals(1, second.size)
        @Suppress("DEPRECATION")
        assertEquals(Intent.ACTION_SEND, (second.single() as ShareEvent.Ready).chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.action)
        assertNull(controller.progress.value)
        secondActivity.cancel()
    }
}
