package com.hailbell

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Shrinks a picked video before it is sent (mostly screen recordings for bug reports): H.264 at most
 * 1280 pixels on the long side and 30 frames a second, AAC audio at 64 kbps, at a bitrate that keeps
 * even the longest allowed video under the server's cap. Media3 Transformer does the work on the
 * phone's hardware encoder.
 */
internal object VideoEncoder {
    /** A compressed MP4 ready to upload. [width] and [height] are the size it plays at, after rotation. */
    class Prepared(val file: File, val width: Int, val height: Int, val duration: Double, val poster: Bitmap?)

    /** A reason to show the customer, from the checks before or after compressing. */
    class Refused(message: String) : Exception(message)

    const val LONG_SIDE = 1280
    const val MAX_FPS = 30f
    const val AUDIO_BITRATE = 64_000

    /** The contract's video bitrate: at most 1.5 Mbps, less for long videos so they fit in 18 MB with audio. */
    fun bitrate(durationSeconds: Double): Int {
        if (durationSeconds <= 0) return 1_500_000
        val fit = floor(18_000_000.0 * 8 / durationSeconds).toLong() - AUDIO_BITRATE
        return fit.coerceIn(150_000, 1_500_000).toInt()
    }

    /** [width] by [height] scaled so the long side is at most [limit], never up, both sides even. */
    fun targetSize(width: Int, height: Int, limit: Int = LONG_SIDE): Pair<Int, Int> {
        val longest = max(width, height)
        val scale = if (longest > limit) limit.toDouble() / longest else 1.0
        fun even(v: Double) = max(2, (v / 2).roundToInt() * 2)
        return even(width * scale) to even(height * scale)
    }

    /** "0:42", "2:00", "1:02:03". */
    fun formatDuration(seconds: Double?): String {
        val total = max(0, (seconds ?: 0.0).roundToInt())
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(java.util.Locale.ROOT, "%d:%02d", m, s)
    }

    /** "Videos can be up to 2 minutes…", in seconds when the limit isn't whole minutes. */
    fun tooLongText(maxSeconds: Double, lang: String = L10n.language): String {
        val secs = maxSeconds.roundToInt()
        return if (secs >= 60 && secs % 60 == 0) {
            val minutes = secs / 60
            L10n.text(if (minutes == 1) "videoTooLongMinute" else "videoTooLongMinutes", mapOf("n" to minutes.toString()), lang)
        } else {
            L10n.text("videoTooLongSeconds", mapOf("n" to secs.toString()), lang)
        }
    }

    private class Source(val width: Int, val height: Int, val duration: Double)

    private fun probe(context: Context, uri: Uri): Source? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            source(r)
        } finally {
            r.release()
        }
    }.getOrNull()

    private fun probe(file: File): Source? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.absolutePath)
            source(r)
        } finally {
            r.release()
        }
    }.getOrNull()

    private fun source(r: MediaMetadataRetriever): Source? {
        val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
        val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
        val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
        val turned = rotation % 180 != 0
        return Source(if (turned) h else w, if (turned) w else h, ms / 1000.0)
    }

    /**
     * Checks the length, compresses into the cache folder and checks the size. [onProgress] gets 0..1.
     * Throws [Refused] with the customer's message; cancelling the coroutine stops the export and
     * deletes the partial file.
     */
    @OptIn(UnstableApi::class)
    suspend fun prepare(context: Context, uri: Uri, limits: VideoLimits, onProgress: (Float) -> Unit = {}): Prepared {
        val source = withContext(Dispatchers.IO) { probe(context, uri) } ?: throw Refused(L10n.text("videoFailed"))
        if (source.duration > limits.maxSeconds + 0.5) throw Refused(tooLongText(limits.maxSeconds))
        val (w, h) = targetSize(source.width, source.height)
        val out = File(dir(context), "video-${UUID.randomUUID()}.mp4")
        try {
            export(context, uri, out, w, h, bitrate(source.duration), onProgress)
            if (out.length() > limits.maxBytes) throw Refused(L10n.text("videoTooLarge"))
            val result = withContext(Dispatchers.IO) { probe(out) }
            val poster = withContext(Dispatchers.IO) { poster(out) }
            return Prepared(out, result?.width ?: w, result?.height ?: h, result?.duration ?: source.duration, poster)
        } catch (e: Throwable) {
            out.delete()
            throw e
        }
    }

    @OptIn(UnstableApi::class)
    private suspend fun export(context: Context, uri: Uri, out: File, width: Int, height: Int, bitrate: Int, onProgress: (Float) -> Unit) =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val encoders = DefaultEncoderFactory.Builder(context.applicationContext)
                    .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                    .setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder().setBitrate(AUDIO_BITRATE).build())
                    .setEnableFallback(true)
                    .build()
                val transformer = Transformer.Builder(context.applicationContext)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(encoders)
                    .setLooper(Looper.getMainLooper())
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (cont.isActive) cont.resume(Unit)
                        }

                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            if (cont.isActive) cont.resumeWithException(Refused(L10n.text("videoFailed")))
                        }
                    })
                    .build()
                val item = EditedMediaItem.Builder(MediaItem.fromUri(uri))
                    .setEffects(
                        Effects(
                            emptyList(),
                            listOf(
                                FrameDropEffect.createDefaultFrameDropEffect(MAX_FPS),
                                Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT),
                            ),
                        ),
                    )
                    .build()
                transformer.start(item, out.absolutePath)
                // Progress is polled; the transformer has no progress callback.
                val handler = Handler(Looper.getMainLooper())
                val holder = ProgressHolder()
                val poll = object : Runnable {
                    override fun run() {
                        if (!cont.isActive) return
                        if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress / 100f)
                        handler.postDelayed(this, 250)
                    }
                }
                handler.post(poll)
                cont.invokeOnCancellation {
                    handler.removeCallbacks(poll)
                    handler.post { runCatching { transformer.cancel() }; out.delete() }
                }
            }
        }

    /** The first frame, for the tile while it uploads and after. */
    fun poster(file: File): Bitmap? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.absolutePath)
            frame(r)
        } finally {
            r.release()
        }
    }.getOrNull()

    /** The first frame of a video at an absolute URL. The retriever reads only the parts it needs. */
    fun poster(url: String): Bitmap? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(url, emptyMap())
            frame(r)
        } finally {
            r.release()
        }
    }.getOrNull()

    private fun frame(r: MediaMetadataRetriever): Bitmap? {
        val f = r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
        // Small enough to keep a few in memory.
        val longest = max(f.width, f.height)
        if (longest <= 480) return f
        val s = 480f / longest
        return Bitmap.createScaledBitmap(f, (f.width * s).roundToInt().coerceAtLeast(1), (f.height * s).roundToInt().coerceAtLeast(1), true)
            .also { if (it !== f) f.recycle() }
    }

    private fun dir(context: Context) = File(context.cacheDir, "hailbell-videos").apply { mkdirs() }

    /** Leftovers from a run that ended before it could clean up (the app was killed mid-upload). */
    fun clearLeftovers(context: Context) {
        dir(context).listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 60 * 60 * 1000) it.delete() }
    }
}

/** Posters of videos in the chat, by attachment id, so scrolling doesn't fetch them again. */
internal object VideoPosters {
    private val cache = android.util.LruCache<String, Bitmap>(24)

    fun get(id: String): Bitmap? = cache.get(id)

    fun put(id: String, bitmap: Bitmap) { cache.put(id, bitmap) }
}
