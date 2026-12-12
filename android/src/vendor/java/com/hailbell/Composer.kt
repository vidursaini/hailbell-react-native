package com.hailbell

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private const val MAX_IMAGES = 4
/** One line of text and the send button share this height, so both sit centred in the field. */
private val FIELD_HEIGHT = 36.dp
private val SEND_SIZE = 28.dp
private val FIELD = RoundedCornerShape(18.dp)

/**
 * The field at the bottom: a photo button, the text, and send, styled like the iOS 26 chat. Picked
 * photos wait above the field until sent, each with a button to remove it.
 */
@Composable
internal fun Composer(
    placeholder: String, allowsPhotos: Boolean, theme: ChatTheme,
    onTyping: () -> Unit, onSend: (String, List<Bitmap>, VideoEncoder.Prepared?) -> Unit, onFocus: (Boolean) -> Unit,
    replying: ReplyTo? = null, replyName: String? = null, onCancelReply: () -> Unit = {},
    videos: VideoLimits? = null,
) {
    val context = LocalContext.current
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // Picking a message to reply to puts the cursor in the field, ready to answer it.
    LaunchedEffect(replying?.id) {
        if (replying != null) runCatching { focus.requestFocus(); keyboard?.show() }
    }
    var draft by remember { mutableStateOf("") }
    val images = remember { mutableStateListOf<Bitmap>() }
    // At most one video, compressed as soon as it is picked. Removing it cancels the work.
    val scope = rememberCoroutineScope()
    var video by remember { mutableStateOf<VideoDraft?>(null) }
    // Leaving the chat with a video still in the field: stop compressing and delete the file.
    DisposableEffect(Unit) { onDispose { video?.discard() } }
    val videosOn = allowsPhotos && videos != null
    val attachments = images.size + (if (video != null) 1 else 0)
    // A video still compressing (or refused) holds the send button back until it is ready or removed.
    val videoReady = video.let { it == null || it.prepared != null }
    val canSend = (draft.isNotBlank() || images.isNotEmpty() || video != null) && videoReady
    val pick = { uris: List<android.net.Uri> ->
        uris.forEach { uri ->
            val room = MAX_IMAGES - images.size - (if (video != null) 1 else 0)
            if (room <= 0) return@forEach
            val isVideo = context.contentResolver.getType(uri)?.startsWith("video/") == true
            if (isVideo) {
                if (videos != null && video == null) video = VideoDraft.start(context, uri, videos, scope)
            } else {
                ImageEncoder.load(context, uri)?.let(images::add)
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES)) { pick(it) }

    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (replying != null) ReplyBar(replying, replyName ?: "", theme, onCancelReply)
        if (images.isNotEmpty() || video != null) {
            Previews(images, video, theme) { video?.discard(); video = null }
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (allowsPhotos) {
                val enabled = attachments < MAX_IMAGES
                Box(
                    glass(Modifier.size(FIELD_HEIGHT), CircleShape, theme)
                        .clickable(enabled, onClick = tapped {
                            val kind = if (videosOn) ActivityResultContracts.PickVisualMedia.ImageAndVideo else ActivityResultContracts.PickVisualMedia.ImageOnly
                            picker.launch(PickVisualMediaRequest(kind))
                        })
                        .semantics { contentDescription = L10n.text(if (videosOn) "attachMedia" else "attach") },
                    Alignment.Center,
                ) {
                    Icon(Icons.Filled.Add, null, Modifier.size(22.dp), tint = theme.primary.copy(alpha = if (enabled) 1f else 0.3f))
                }
            }
            Row(
                glass(Modifier.weight(1f).heightIn(min = FIELD_HEIGHT), FIELD, theme)
                    .padding(start = 12.dp, end = if (canSend) 4.dp else 12.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Box(Modifier.weight(1f).padding(vertical = 7.dp)) {
                    if (draft.isEmpty()) Text(placeholder, style = ChatType.body, color = theme.secondary.copy(alpha = 0.5f), maxLines = 1)
                    BasicTextField(
                        draft,
                        { draft = it; if (it.isNotEmpty()) onTyping() },
                        Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { onFocus(it.isFocused) },
                        textStyle = ChatType.body.copy(color = theme.primary),
                        cursorBrush = SolidColor(theme.accent),
                        maxLines = 5,
                    )
                }
                // Like Messages, the send button only shows once there is something to send.
                AnimatedVisibility(canSend, enter = fadeIn() + scaleIn(), exit = fadeOut() + scaleOut()) {
                    Box(
                        Modifier.padding(start = 6.dp, bottom = (FIELD_HEIGHT - SEND_SIZE) / 2).size(SEND_SIZE)
                            .clip(CircleShape).background(theme.accent)
                            .clickable(onClick = tapped {
                                if (!canSend) return@tapped
                                onSend(draft, images.toList(), video?.prepared)
                                draft = ""
                                images.clear()
                                // The file now belongs to the message being sent.
                                video = null
                            })
                            .semantics { contentDescription = L10n.text("send") },
                        Alignment.Center,
                    ) {
                        Icon(Icons.Filled.ArrowUpward, null, Modifier.size(18.dp), tint = theme.onAccent)
                    }
                }
            }
        }
    }
}

/** The frosted look of iOS 26 controls: a light fill, a hairline edge and a soft shadow. */
internal fun glass(modifier: Modifier, shape: androidx.compose.ui.graphics.Shape, theme: ChatTheme): Modifier =
    modifier.shadow(if (theme.dark) 0.dp else 6.dp, shape, ambientColor = Color.Black.copy(alpha = 0.08f), spotColor = Color.Black.copy(alpha = 0.12f))
        .clip(shape)
        .background(if (theme.dark) Color(0xFF2C2C2E) else Color(0xFFFBFBFD))
        .border(0.5.dp, theme.separator, shape)

@Composable
private fun Previews(images: MutableList<Bitmap>, video: VideoDraft?, theme: ChatTheme, onRemoveVideo: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (video != null) {
                Box(Modifier.size(64.dp)) {
                    VideoDraftThumb(video, theme)
                    RemoveButton(Modifier.align(Alignment.TopEnd), L10n.text("removeVideo"), onRemoveVideo)
                }
            }
            images.forEachIndexed { i, image ->
                Box(Modifier.size(64.dp)) {
                    Image(image.asImageBitmap(), null, Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop)
                    RemoveButton(Modifier.align(Alignment.TopEnd), L10n.text("removeImage")) { images.removeAt(i) }
                }
            }
        }
        val status = video?.error ?: if (video != null && video.prepared == null) L10n.text("preparingVideo") else null
        if (status != null) {
            Text(
                status, style = ChatType.footnote,
                color = if (video?.error != null) Color(0xFFFF3B30) else theme.secondary,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
    }
}

@Composable
private fun RemoveButton(modifier: Modifier, label: String, onClick: () -> Unit) {
    Box(
        modifier.padding(3.dp).size(20.dp).clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.6f)).clickable(onClick = tapped(onClick = onClick))
            .semantics { contentDescription = label },
        Alignment.Center,
    ) { Icon(Icons.Filled.Close, null, Modifier.size(13.dp), tint = Color.White) }
}

/** The picked video in the field: its first frame once ready, with progress while it compresses. */
@Composable
private fun VideoDraftThumb(video: VideoDraft, theme: ChatTheme) {
    val shape = RoundedCornerShape(12.dp)
    Box(Modifier.size(64.dp).clip(shape).background(Color.Black), Alignment.Center) {
        val ready = video.prepared
        val poster = ready?.poster
        if (poster != null) Image(poster.asImageBitmap(), null, Modifier.size(64.dp), contentScale = ContentScale.Crop)
        when {
            video.error != null -> Icon(Icons.Filled.ErrorOutline, null, Modifier.size(22.dp), tint = Color.White)
            ready == null -> CircularProgressIndicator(
                progress = { video.progress }, modifier = Modifier.size(26.dp), color = Color.White, strokeWidth = 2.5.dp,
                trackColor = Color.White.copy(alpha = 0.25f),
            )
            else -> {
                // Dark backings keep the play glyph and length readable on a light first frame.
                Box(Modifier.size(30.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.5f)), Alignment.Center) {
                    Icon(Icons.Filled.PlayArrow, null, Modifier.size(20.dp), tint = Color.White)
                }
                Text(
                    VideoEncoder.formatDuration(ready.duration), style = ChatType.caption2, color = Color.White,
                    modifier = Modifier.align(Alignment.BottomStart).padding(4.dp)
                        .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(5.dp)).padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }
    }
}

/** A video picked in the composer: compressing, ready, or refused with a reason to show. */
@Stable
internal class VideoDraft private constructor() {
    var progress by mutableFloatStateOf(0f)
    var prepared by mutableStateOf<VideoEncoder.Prepared?>(null)
    var error by mutableStateOf<String?>(null)
    private var job: Job? = null

    /** Stops compressing and deletes the file. Not after sending: the message owns the file then. */
    fun discard() {
        job?.cancel()
        prepared?.file?.delete()
    }

    companion object {
        fun start(context: Context, uri: Uri, limits: VideoLimits, scope: CoroutineScope): VideoDraft {
            val draft = VideoDraft()
            draft.job = scope.launch {
                try {
                    draft.prepared = VideoEncoder.prepare(context.applicationContext, uri, limits) { draft.progress = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VideoEncoder.Refused) {
                    draft.error = e.message
                } catch (e: Exception) {
                    draft.error = L10n.text("videoFailed")
                }
            }
            return draft
        }
    }
}
