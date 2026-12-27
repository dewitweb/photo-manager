package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.core.media.NasBrowser
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NasGalleryViewModelTest {
    private val nas = FakeNas()
    private var root: String? = "/photo/Phone/"
    private var failure: Exception? = null

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = NasGalleryViewModel(
        rootDir = { root },
        browse = { path -> failure?.let { throw it } ?: nas.connect().use { NasBrowser().list(it, path) } },
    )

    @Test
    fun `starts in the photo folder and navigates into folders and back up`() = runTest {
        nas.put("/photo/Phone/Camera/2026/12/a.jpg", byteArrayOf(1))
        val vm = vm()
        assertEquals("/photo/Phone", vm.state.value.path)
        assertFalse(vm.state.value.canGoUp)
        assertEquals(listOf("Camera"), vm.state.value.folder!!.folders.map { it.name })

        vm.open("/photo/Phone/Camera/2026/12")
        assertEquals("Camera/2026/12", vm.state.value.title)
        assertEquals(listOf("a.jpg"), vm.state.value.folder!!.media.map { it.name })

        vm.up()
        assertEquals("/photo/Phone/Camera/2026", vm.state.value.path)
        vm.up()
        vm.up()
        vm.up()
        assertEquals("/photo/Phone", vm.state.value.path)
    }

    @Test
    fun `reports missing settings, an unreachable NAS and login problems`() = runTest {
        root = ""
        assertEquals(NasError.NOT_CONFIGURED, vm().state.value.error)

        root = "/photo"
        failure = NasNotConfiguredException()
        assertEquals(NasError.NOT_CONFIGURED, vm().state.value.error)
        failure = AuthenticationFailedException("wrong password")
        assertEquals(NasError.NEEDS_USER, vm().state.value.error)
        failure = RemoteFsException("timeout")
        val vm = vm()
        assertEquals(NasError.UNREACHABLE, vm.state.value.error)

        failure = null
        nas.put("/photo/a.jpg", byteArrayOf(1))
        vm.retry()
        assertEquals(null, vm.state.value.error)
        assertTrue(vm.state.value.folder!!.media.isNotEmpty())
    }
}
