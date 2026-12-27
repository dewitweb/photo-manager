// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.state.rememberPlayPauseButtonState
import androidx.media3.ui.compose.state.rememberProgressStateWithTickInterval
import java.util.Locale
import kotlin.concurrent.thread

/** Where a viewer video is played from. */
sealed interface VideoSource

/** A video on the phone, played from its content URI. */
data class LocalVideo(val uri: String) : VideoSource

/** A video on the NAS, streamed from [path] (never downloaded whole). */
data class NasVideo(val path: String, val size: Long) : VideoSource

/** Plays [source] inline in a viewer page; the caller removes it from composition to stop and release it. */
typealias VideoPlayerContent = @Composable (source: VideoSource, modifier: Modifier) -> Unit

/** Media3 player for one video; its NAS connection (if any) is opened by the player and closed when it is released. */
@OptIn(UnstableApi::class)
@Composable
fun ExoVideoPlayer(source: VideoSource, openNas: () -> NasVideoConnection, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val playback = remember(source) { Playback.start(context, source, openNas) }
    DisposableEffect(playback) { onDispose { playback.release() } }
    Box(modifier) {
        ContentFrame(playback.player, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        Controls(playback.player, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun Controls(player: Player, modifier: Modifier) {
    val playPause = rememberPlayPauseButtonState(player)
    val progress = rememberProgressStateWithTickInterval(player, tickIntervalMs = PROGRESS_TICK_MS)
    val duration = progress.durationMs.coerceAtLeast(0)
    // Seek once when the drag ends: every seek reopens the stream, which is slow over the NAS connection.
    var dragged by remember { mutableStateOf<Float?>(null) }
    Row(
        modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).navigationBarsPadding().padding(horizontal = 8.dp)
            .testTag("videoControls"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = playPause::onClick, enabled = playPause.isEnabled) {
            Icon(if (playPause.showPlay) Icons.Default.PlayArrow else Icons.Default.Pause, null, tint = Color.White)
        }
        Slider(
            value = dragged ?: if (duration > 0) progress.currentPositionMs.toFloat() / duration else 0f,
            onValueChange = { dragged = it },
            onValueChangeFinished = {
                dragged?.let { if (duration > 0) player.seekTo((it * duration).toLong()) }
                dragged = null
            },
            modifier = Modifier.weight(1f),
        )
        Text(
            "${formatDuration(progress.currentPositionMs)} / ${formatDuration(duration)}",
            color = Color.White,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** `m:ss`, or `h:mm:ss` from one hour. */
fun formatDuration(ms: Long): String {
    val total = ms.coerceAtLeast(0) / 1000
    val (h, m, s) = Triple(total / 3600, total / 60 % 60, total % 60)
    return if (h > 0) "%d:%02d:%02d".format(Locale.ROOT, h, m, s) else "%d:%02d".format(Locale.ROOT, m, s)
}

@OptIn(UnstableApi::class)
private class Playback(val player: ExoPlayer, private val connection: NasVideoConnection?) {
    fun release() {
        player.release()
        // Closing the SSH connection does network I/O, which is not allowed on the main thread.
        connection?.let { thread(name = "nas-video-close") { runCatching { it.close() } } }
    }

    companion object {
        fun start(context: Context, source: VideoSource, openNas: () -> NasVideoConnection): Playback {
            val builder = ExoPlayer.Builder(context)
            var connection: NasVideoConnection? = null
            val item = when (source) {
                is LocalVideo -> MediaItem.fromUri(source.uri)
                is NasVideo -> {
                    val nas = openNas().also { connection = it }
                    builder.setMediaSourceFactory(ProgressiveMediaSource.Factory(NasVideoDataSource.Factory(nas, source.path, source.size)))
                    MediaItem.fromUri(Uri.Builder().scheme("nas").path(source.path).build())
                }
            }
            val player = builder.build().apply {
                setMediaItem(item)
                prepare()
                playWhenReady = true
            }
            return Playback(player, connection)
        }
    }
}

private const val PROGRESS_TICK_MS = 500L
