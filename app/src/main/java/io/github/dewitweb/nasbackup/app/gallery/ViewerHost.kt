package io.github.dewitweb.nasbackup.app.gallery

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.core.media.MediaKind

/** Full-screen viewer for a phone or NAS item, wired to the locks of the tab it was opened from. */
@Composable
fun ViewerHost(
    request: ViewerRequest,
    phone: PhoneGalleryViewModel,
    nas: NasGalleryViewModel,
    nasImages: NasImageStore,
    openNasVideo: () -> NasVideoConnection,
    onClose: () -> Unit,
) {
    val phoneState by phone.state.collectAsStateWithLifecycle()
    val nasState by nas.state.collectAsStateWithLifecycle()
    MediaViewer(
        request,
        onClose = onClose,
        lookupTakenAt = { item -> (item.image as? NasImage)?.takeIf { item.kind == MediaKind.IMAGE }?.let { nasImages.takenAt(it) } },
        locked = when (request.lockScope) {
            LockScope.PHONE -> phoneState.lockedKeys
            LockScope.NAS -> nasState.locked
        },
        onToggleLock = { item ->
            when (request.lockScope) {
                LockScope.PHONE -> phone.toggleLock(item.id)
                LockScope.NAS -> nas.toggleLock(item.id)
            }
        },
        videoPlayer = { source, modifier -> ExoVideoPlayer(source, openNasVideo, modifier) },
    )
}
