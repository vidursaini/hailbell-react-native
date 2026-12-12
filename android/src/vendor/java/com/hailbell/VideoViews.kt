package com.hailbell

import android.graphics.Bitmap
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val TILE = RoundedCornerShape(14.dp)

/** The tile's size: the video's shape inside 220 by 280, a portrait screen recording by default. */
private fun tileSize(width: Double?, height: Double?): Pair<Dp, Dp> {
    val w = width ?: 0.0
    val h = height ?: 0.0
    if (w <= 0 || h <= 0) return 158.dp to 280.dp
    val scale = minOf(220.0 / w, 280.0 / h)
    return (w * scale).coerceAtLeast(90.0).dp to (h * scale).coerceAtLeast(90.0).dp
}

/**
 * A video in a message: its first frame, a play button and the length. Tapping plays it full screen.
 * An expired video (removed after 30 days) is a quiet tile that says so and does nothing.
 */
@Composable
internal fun VideoTile(attachment: Attachment, url: String, theme: ChatTheme) {
    val (w, h) = tileSize(attachment.width, attachment.height)
    if (attachment.expired) {
        Box(
            Modifier.size(w, minOf(h, 120.dp)).clip(TILE).background(theme.incoming).border(1.dp, theme.primary.copy(alpha = 0.1f), TILE).padding(12.dp),
            Alignment.Center,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Filled.VideocamOff, null, Modifier.size(18.dp), tint = theme.secondary)
                Text(L10n.text("videoUnavailable"), style = ChatType.footnote, color = theme.secondary)
            }
        }
        return
    }
    var poster by remember(attachment.id) { mutableStateOf(VideoPosters.get(attachment.id)) }
    LaunchedEffect(attachment.id) {
        if (poster == null) {
            withContext(Dispatchers.IO) { VideoEncoder.poster(url) }?.let { VideoPosters.put(attachment.id, it); poster = it }
        }
    }
    var playing by remember { mutableStateOf(false) }
    val label = L10n.text("playVideo")
    VideoFrame(poster, attachment.duration, w, h, theme, Modifier.clickable(role = Role.Button, onClick = tapped { playing = true }).semantics { contentDescription = label })
    if (playing) VideoPlayer(url) { playing = false }
}

/** The customer's own video while it uploads, from the compressed file on the phone. */
@Composable
internal fun PendingVideo(video: VideoEncoder.Prepared, faded: Boolean, theme: ChatTheme) {
    val (w, h) = tileSize(video.width.toDouble(), video.height.toDouble())
    VideoFrame(video.poster, video.duration, w, h, theme, Modifier.alpha(if (faded) 0.6f else 1f))
}

@Composable
private fun VideoFrame(poster: Bitmap?, duration: Double?, w: Dp, h: Dp, theme: ChatTheme, modifier: Modifier) {
    Box(
        Modifier.size(w, h).clip(TILE).background(Color.Black).border(1.dp, theme.primary.copy(alpha = 0.1f), TILE).then(modifier),
        Alignment.Center,
    ) {
        if (poster != null) Image(poster.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        Box(Modifier.size(44.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.5f)), Alignment.Center) {
            Icon(Icons.Filled.PlayArrow, null, Modifier.size(28.dp), tint = Color.White)
        }
        if (duration != null) {
            Text(
                VideoEncoder.formatDuration(duration), style = ChatType.caption2, color = Color.White,
                modifier = Modifier.align(Alignment.BottomStart).padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(6.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
    }
}

/** Plays [url] full screen with sound and the standard controls. The file endpoint answers range requests, so it streams. */
@OptIn(UnstableApi::class)
@Composable
internal fun VideoPlayer(url: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val player = remember(url) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(url))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        this.player = player
                        setShowNextButton(false)
                        setShowPreviousButton(false)
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = { it.player = null },
            )
            val close = L10n.text("closeVideo")
            Box(
                Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(12.dp).size(36.dp).clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.5f)).clickable(onClick = tapped(onClick = onClose)).semantics { contentDescription = close },
                Alignment.Center,
            ) { Icon(Icons.Filled.Close, null, Modifier.size(20.dp), tint = Color.White) }
        }
    }
}
