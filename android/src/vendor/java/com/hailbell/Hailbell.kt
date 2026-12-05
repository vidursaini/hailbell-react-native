package com.hailbell

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Interceptor
import java.io.IOException

/**
 * In-app support chat. Replies come from Discord or the Hailbell dashboard.
 *
 *     Hailbell.configure(context, appId = "app_...")
 *     Hailbell.open(activity)
 */
@SuppressLint("StaticFieldLeak") // holds the application context only
object Hailbell {
    /**
     * The version of this SDK. It goes to the server with each session, which uses it to know the
     * chat can show bug report request buttons.
     */
    const val SDK_VERSION = "1.6.0"

    /**
     * What the app is built with: "native", "flutter" or "react-native". It goes to the server with
     * each session, so the inbox shows it next to the SDK version. The Flutter and React Native
     * packages set it before [configure]; your app doesn't need to.
     */
    @JvmStatic
    var framework = "native"

    private val _unreadCount = MutableStateFlow(0)

    /** Replies the user has not read yet. Use it for a badge on your support button. */
    val unreadCount: StateFlow<Int> = _unreadCount.asStateFlow()

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val chat = ChatModel()
    internal var client: Client? = null
        private set
    internal lateinit var context: Context
        private set

    /** False until [configure]. Calls that read [context] before then must check it. */
    internal val isConfigured: Boolean get() = ::context.isInitialized
    private var identity = Identity()
    private var pushToken: String? = null
    private var placements: List<String> = emptyList()
    private var retryJob: Job? = null
    private var retryDelay = 2L

    /**
     * Opens a paywall when the user taps an offer you sent in the chat. Call `purchased` if they buy,
     * so you can see which offers worked. With Superwall:
     *
     *     Hailbell.onPaywall = { placement, purchased ->
     *         Superwall.instance.register(placement, handler = PaywallPresentationHandler().apply {
     *             onDismiss { _, result -> if (result is PaywallResult.Purchased) purchased() }
     *         })
     *     }
     */
    var onPaywall: ((placement: String, purchased: () -> Unit) -> Unit)? = null

    /**
     * Deprecated: set the photo in the dashboard instead (Profile, per app), which you can change
     * without an app release. A photo bundled here shows only until the chat first hears from
     * Hailbell, and after that only while the dashboard has no photo of its own for this app. It
     * never shows once the app signs replies as the team, turns photos off, or picks a photo (or no
     * photo) for this app in the dashboard.
     */
    var teamPhoto: Bitmap? = null

    /**
     * After the customer's first message, the chat offers to turn on notifications if they're off,
     * so they see the reply. Set to false if your app asks for notification permission itself.
     */
    var asksForNotifications = true

    /**
     * Whether the chat is dark. Null (the default) follows the phone's setting. Set it when your app
     * has its own fixed look, so the chat matches the app rather than the system: an always-dark app
     * sets true.
     */
    var darkMode: Boolean? = null

    /**
     * Off by default. When true, shaking the phone while one of your activities is on screen opens
     * the report screen, the same as [reportBug]. The accelerometer is only listened to while this is
     * on and your app is on screen. Set it on the main thread.
     */
    var shakeToReport: Boolean = false
        set(value) {
            field = value
            if (isConfigured) BugReports.updateShake()
        }

    /** Call once at launch, from `Application.onCreate`, before anything else. */
    @JvmStatic
    @JvmOverloads
    fun configure(context: Context, appId: String, baseUrl: String = "https://api.hailbell.com") {
        this.context = context.applicationContext
        client = Client(this.context, appId, baseUrl)
        chat.attach()
        HailbellPush.createChannel(this.context)
        BugReports.watch(this.context)
        scope.launch { refreshSession() }
    }

    /**
     * Tells Hailbell who the user is. Pass `identityToken` (an HS256 JWT from your backend, signed with
     * the app's identity secret) to link the chat to the account across devices. Without it the name and
     * email are shown to you but the chat stays tied to this install.
     */
    @JvmStatic
    @JvmOverloads
    fun identify(userId: String? = null, name: String? = null, email: String? = null, identityToken: String? = null) {
        identity = identity.copy(userId = userId, name = name, email = email, identityToken = identityToken, firebaseIdToken = null)
        scope.launch { refreshSession() }
    }

    /**
     * Links the chat to a Firebase Auth user, so it follows them to a reinstall or a new phone. Hailbell
     * checks the token against Google's keys and the Firebase project set in the dashboard's push
     * settings, and the Firebase uid becomes the user's id. Pass a function such as
     * `{ Firebase.auth.currentUser?.getIdToken(false)?.await()?.token }`: ID tokens last an hour, so
     * Hailbell asks for a fresh one each time it starts a session. Call [reset] on sign-out.
     */
    fun identify(name: String? = null, email: String? = null, firebaseIdToken: suspend () -> String?) {
        identity = identity.copy(userId = null, identityToken = null, name = name, email = email, firebaseIdToken = firebaseIdToken)
        scope.launch { refreshSession() }
    }

    /** Extra context shown next to the conversation, e.g. mapOf("plan" to "free"). */
    @JvmStatic
    fun setMetadata(metadata: Map<String, String>) {
        identity = identity.copy(metadata = identity.metadata + metadata)
        scope.launch { refreshSession() }
    }

    /** Clears the identity, for example on sign-out. The next session starts as this install's anonymous chat. */
    @JvmStatic
    fun reset() {
        identity = Identity()
        chat.reset()
        scope.launch { refreshSession() }
    }

    /**
     * Deletes this user's chat, images and details from Hailbell, for example when they delete their
     * account in your app. It also clears [identify], so the next session starts a fresh, empty,
     * anonymous chat. Call [identify] again if the person stays signed in to a new account.
     */
    suspend fun deleteData() {
        val client = client ?: return
        client.deleteData()
        // Forget who they were too. Otherwise the next session signs the same person straight back in
        // and recreates the contact, name and email that were just deleted.
        identity = Identity(metadata = identity.metadata)
        chat.reset()
        refreshSession()
    }

    /** Records a signal such as "paywall_decline". Signals show next to the chat and drive nudges later. */
    @JvmStatic
    @JvmOverloads
    fun track(event: String, properties: Map<String, String> = emptyMap()) {
        scope.launch { runCatching { client?.track(event, properties) } }
    }

    /** The paywall placements an offer can open, so you can pick them by name in the dashboard and Discord. */
    @JvmStatic
    fun setPaywallPlacements(placements: List<String>) {
        this.placements = placements
        scope.launch { runCatching { client?.reportPlacements(placements) } }
    }

    /** Pass the token from `FirebaseMessagingService.onNewToken`, and the current one at launch. */
    @JvmStatic
    fun setPushToken(token: String) {
        pushToken = token
        scope.launch {
            runCatching { client?.registerPush(token) }
            HailbellPush.subscribe(token)
        }
    }

    /**
     * Sends [text] into the user's chat as their own message, without opening the chat screen: for a
     * "Report this" or "Send feedback" button that only needs a confirmation. Waits for the session
     * when it hasn't started yet. Throws when Hailbell isn't configured or the message can't be sent
     * (offline, a server error); on success the message is in the chat like one they typed.
     */
    suspend fun sendMessage(text: String) {
        require(text.isNotBlank()) { "Empty message" }
        if (!isConfigured) throw ApiError(0, "Hailbell is not configured")
        if (client?.token == null) refreshSession()
        chat.sendText(text)
    }

    /** Opens the chat over the given activity. */
    @JvmStatic
    fun open(activity: Activity) {
        activity.startActivity(Intent(activity, ChatActivity::class.java))
    }

    /**
     * Remembers the screen the user is on, such as "Settings". A bug report carries the last 10, so
     * you can see how they got there. Kept in memory only, and sent only with a report.
     */
    @JvmStatic
    fun trackScreen(name: String) = BugReports.track(name)

    /**
     * Takes a screenshot of [activity] and opens the report screen over it, for a "Report a problem"
     * button. The user can mark up or remove the screenshot, describe the problem and send it. The
     * report lands in the chat inbox with the app version, device, OS version, language, the last
     * screens from [trackScreen], and the lines from [log] and failed requests from [logRequest].
     * Nothing is sent until they tap Send.
     */
    @JvmStatic
    fun reportBug(activity: Activity) {
        if (!isConfigured) {
            android.util.Log.w("Hailbell", "reportBug before Hailbell.configure")
            return
        }
        BugReports.open(activity)
    }

    /**
     * Adds a line to the app's log for bug reports, such as "Restore tapped". Opt-in, and callable from
     * any thread. The last 50 lines are kept, with the time of each, in memory only: they stay on the
     * phone and are sent only when the user sends a bug report. Addresses lose their query strings, and
     * passwords, tokens, keys and other secret-looking parts are removed before the line is kept.
     */
    @JvmStatic
    fun log(message: String) = BugReports.log(message)

    /**
     * Records a network request for bug reports, if it failed: [status] 0 means no answer (offline,
     * timed out), and 400 or more is an error. Successful requests are ignored. The last 10 failures
     * are kept, in memory only, and sent only with a bug report. Only the method, the address and the
     * status are kept, never bodies or headers, and the address loses its query string and any
     * secret-looking parts. Callable from any thread. With OkHttp, add [networkInterceptor] instead.
     */
    @JvmStatic
    fun logRequest(method: String, url: String, status: Int) = BugReports.logRequest(method, url, status)

    /**
     * An OkHttp interceptor that calls [logRequest] for each response of 400 or more, and records
     * status 0 when a request gets no answer (the error is passed on unchanged). It never reads bodies
     * or headers. Add it to your app's client:
     *
     *     OkHttpClient.Builder().addInterceptor(Hailbell.networkInterceptor).build()
     */
    @JvmStatic
    val networkInterceptor: Interceptor = Interceptor { chain ->
        val request = chain.request()
        val response = try {
            chain.proceed(request)
        } catch (e: IOException) {
            logRequest(request.method, request.url.toString(), 0)
            throw e
        }
        if (response.code >= 400) logRequest(request.method, request.url.toString(), response.code)
        response
    }

    // internal

    private val sessionGeneration = java.util.concurrent.atomic.AtomicInteger()

    internal fun setUnread(count: Int) { _unreadCount.value = count }

    internal suspend fun refreshSession() {
        val client = client ?: return
        // configure, setMetadata and identify each start a session, often in the same instant at launch.
        // Only the newest may win: an older anonymous session finishing last would send the signed-in
        // person's messages to the install's anonymous chat.
        val generation = sessionGeneration.incrementAndGet()
        try {
            val session = client.startSession(identity)
            if (generation != sessionGeneration.get()) return
            client.token = session.token
            _unreadCount.value = session.unread
            chat.sessionStarted(session)
            pushToken?.let { token ->
                runCatching { client.registerPush(token) }
                HailbellPush.subscribe(token)
            }
            if (placements.isNotEmpty()) runCatching { client.reportPlacements(placements) }
            retryDelay = 2
        } catch (e: Exception) {
            if (generation != sessionGeneration.get()) return
            // The one place a session failure shows up in logcat, for example a 401 for a Firebase
            // token from the wrong project.
            android.util.Log.w("Hailbell", "Session failed: ${(e as? ApiError)?.status ?: e.javaClass.simpleName} ${e.message}", e.cause)
            chat.failed(e)
            scheduleRetry(e)
        }
    }

    /** The chat opened while offline: try now instead of waiting for the next retry. */
    internal fun reconnectNow() {
        retryJob?.cancel()
        retryJob = null
        retryDelay = 2
        scope.launch { refreshSession() }
    }

    /**
     * Offline or the server is down: try again after 2, 4, 8… up to 60 seconds. A request the server
     * refused (a wrong App ID, a blocked user) is not retried.
     */
    private fun scheduleRetry(error: Exception) {
        if (error is ApiError && error.status in 400..499 && error.status != 408 && error.status != 429) return
        if (retryJob != null) return
        val wait = retryDelay
        retryDelay = minOf(retryDelay * 2, 60)
        retryJob = scope.launch {
            delay(wait * 1000)
            retryJob = null
            refreshSession()
        }
    }
}
