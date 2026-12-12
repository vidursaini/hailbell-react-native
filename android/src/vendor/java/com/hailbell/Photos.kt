package com.hailbell

import android.content.Context
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * How people's public pictures are loaded. Their addresses come from other users of the app, so
 * they are fetched with a loader of Hailbell's own and never with the host app's (Coil's shared
 * one, which an app may have given its own client, with its cookies, interceptors and sign-in
 * headers). This one sends no cookies and no headers of the app's, keeps its own small caches,
 * never follows a redirect from https to http, and gives up on a download over [MOST_BYTES].
 */
internal object Photos {
    /** The largest download taken for a picture that is drawn 22dp wide. */
    const val MOST_BYTES = 5L * 1024 * 1024

    /** The server answered, and what it sent is not a picture Hailbell takes (too big, or not over https). */
    class Refused(why: String) : IOException(why)

    @Volatile private var shared: ImageLoader? = null

    fun loader(context: Context): ImageLoader = shared ?: synchronized(this) {
        shared ?: ImageLoader.Builder(context.applicationContext)
            .okHttpClient { http() }
            // Its own folder: Coil's default one is shared with the host app's loader.
            .diskCache { DiskCache.Builder().directory(context.applicationContext.cacheDir.resolve("hailbell_photos")).maxSizeBytes(20L * 1024 * 1024).build() }
            .memoryCache { MemoryCache.Builder(context.applicationContext).maxSizeBytes(4 * 1024 * 1024).build() }
            .build()
            .also { shared = it }
    }

    /** A client with nothing of the app's in it: no cookies, no interceptors but [guard], https only. */
    fun http(): OkHttpClient = OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        // A redirect that changes between https and http is not followed: it comes back as the
        // answer, which is an error status, so there is no picture.
        .followSslRedirects(false)
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS))
        .callTimeout(20, TimeUnit.SECONDS)
        .addInterceptor(guard)
        .build()

    val guard = Interceptor { chain -> capped(chain.proceed(chain.request())) }

    /**
     * [response] with its body cut off at [most] bytes: refused at once when it says it is longer,
     * and while it is read when it doesn't say (or says less than it sends). An error status is
     * passed on as it is.
     */
    fun capped(response: Response, most: Long = MOST_BYTES): Response {
        val body = response.body
        if (!response.isSuccessful || body == null) return response
        if (!response.request.isHttps) {
            response.close()
            throw Refused("The picture did not come over https")
        }
        val length = body.contentLength()
        if (length > most) {
            response.close()
            throw Refused("The picture is larger than $most bytes")
        }
        val counted = object : ForwardingSource(body.source()) {
            private var total = 0L
            override fun read(sink: Buffer, byteCount: Long): Long {
                val read = super.read(sink, byteCount)
                if (read > 0) {
                    total += read
                    if (total > most) throw Refused("The picture is larger than $most bytes")
                }
                return read
            }
        }
        return response.newBuilder().body(counted.buffer().asResponseBody(body.contentType(), length)).build()
    }
}

/**
 * Addresses the server said have no picture, so a row drawn again (a scroll, a new screen) doesn't
 * flash an empty circle. Only a real answer is remembered ([remembers]); a picture that failed
 * because the phone was offline is tried again the next time its row is drawn. Everything is
 * forgotten when a session starts and when the board or a request is pulled to refresh, so a
 * picture that works again comes back.
 */
internal object FailedPhotos {
    private const val MOST = 200
    private val urls = LinkedHashSet<String>()

    /** Goes up each time [clear] forgot something, so rows on screen try their picture again. */
    val forgotten = MutableStateFlow(0)

    @Synchronized fun has(url: String): Boolean = url in urls

    /** [url] failed to load with [error]. True when it is remembered as having no picture. */
    fun failed(url: String, error: Throwable): Boolean {
        if (!remembers(error)) return false
        synchronized(this) {
            // The oldest go first: a picture that was broken long ago gets another try.
            if (urls.size >= MOST) urls.iterator().let { it.next(); it.remove() }
            urls.add(url)
        }
        return true
    }

    fun clear() {
        synchronized(this) {
            if (urls.isEmpty()) return
            urls.clear()
        }
        forgotten.value++
    }

    /**
     * Whether [error] is the server's own answer that there is no picture: an error status, a
     * download Hailbell refuses ([Photos.Refused]), or a body that is not an image (the decoder's
     * error). Not a failure to reach it (offline, a timeout, a dropped connection) and not a load
     * that was cancelled: those say nothing about the picture.
     */
    fun remembers(error: Throwable): Boolean = when (error) {
        is kotlinx.coroutines.CancellationException -> false
        is Photos.Refused, is coil.network.HttpException -> true
        is IOException -> false
        else -> error is Exception
    }
}
