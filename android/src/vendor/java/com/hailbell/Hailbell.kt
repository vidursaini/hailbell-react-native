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
import kotlinx.coroutines.withContext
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
    const val SDK_VERSION = "1.12.0"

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

    /** The Requests board's data (RequestsStore.kt). */
    internal val requests = RequestsStore(scope, RequestsDisk.Background())

    /** Who is using the app: a request push tapped before another person takes over does not open (PushTaps.kt). */
    internal val person: Person = Person { PushTaps.requests.personChanged() }

    /**
     * What the dashboard chose for Requests: the server's last answer, or the copy saved on the phone
     * until it answers. Null is chat only.
     */
    internal val requestsConfig = MutableStateFlow<RequestsConfig?>(null)

    /** "Post anonymously" in the new request form, as it was last left on this phone. */
    internal var anonymous = AnonymousChoice({ false }, {})
        private set

    /** Who is using the app, their public profile, and the sessions that tell the server (Sessions.kt). */
    internal val sessions = Sessions { client?.let(::SessionHost) }

    /** The name a new request would show, once a session has answered for the person using the app. */
    internal val postingName: PostingName get() = sessions.postingName

    /** The public name and picture the app gave with [setProfile], as this phone remembers them. */
    internal val profile: ProfileMemory get() = sessions.profile
    internal var client: Client? = null
        private set
    internal lateinit var context: Context
        private set

    /** False until [configure]. Calls that read [context] before then must check it. */
    internal val isConfigured: Boolean get() = ::context.isInitialized
    private val identity: Identity get() = sessions.identity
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
     * Whether Hailbell's screens (the chat, Requests and the bug report) are dark. Set it when your
     * app has its own fixed look, so they match the app rather than the system: an always-dark app
     * sets true. Null (the default) leaves it to the dashboard's chat design when that says light or
     * dark, and otherwise to the screen that opens Hailbell: its light or dark look at that moment
     * (the phone's setting, or your activity's own night mode), kept until Hailbell's screen closes.
     */
    var darkMode: Boolean? = null

    /** Decorative background for chat and Requests. Set before opening. Null uses the dashboard.
     * The argument is the resolved dark appearance. Do not capture an Activity here. */
    var supportBackground: (@androidx.compose.runtime.Composable (Boolean) -> Unit)? = null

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
        // The mode saved from the last session, so open() knows its first screen before the network answers.
        val prefs = Client.prefs(this.context)
        requestsConfig.value = RequestsConfig.decode(prefs.getString(RequestsConfig.key(appId), null))
        anonymous = AnonymousChoice(
            { prefs.getBoolean(AnonymousChoice.key(appId), false) },
            { prefs.edit().putBoolean(AnonymousChoice.key(appId), it).apply() },
        )
        // Before the first session is asked for, so it carries the profile. One set before this call wins.
        sessions.attachProfile(
            { prefs.getString(PublicProfile.key(appId), null) },
            { saved -> prefs.edit().apply { if (saved == null) remove(PublicProfile.key(appId)) else putString(PublicProfile.key(appId), saved) }.apply() },
        )
        requests.attach(appId, this.context.cacheDir)
        requests.api = { client?.let(::ClientRequestsApi) }
        requests.reconnect = ::reconnectNow
        requests.ownerChanged = person::boardWasAnothers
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
        // On the main thread, in the order the app called, whatever thread it called from: the board
        // is emptied for a new person before their session is asked for, and no older session that
        // answers late can show its rows as theirs.
        scope.launch {
            person.identified(identity, userId)
            // The same user again (an app that identifies at every start or resume) keeps their name
            // and public profile; another user than the one in place takes neither over.
            sessions.identified(userId, name, email, identityToken)
            // A different user than the saved board's, without reset() in between: empty it as reset() does.
            requests.adopt(userId)
            refreshSession()
        }
    }

    /**
     * Links the chat to a Firebase Auth user, so it follows them to a reinstall or a new phone. Hailbell
     * checks the token against Google's keys and the Firebase project set in the dashboard's push
     * settings, and the Firebase uid becomes the user's id. Pass a function such as
     * `{ Firebase.auth.currentUser?.getIdToken(false)?.await()?.token }`: ID tokens last an hour, so
     * Hailbell asks for a fresh one each time it starts a session. Call [reset] on sign-out.
     */
    fun identify(name: String? = null, email: String? = null, firebaseIdToken: suspend () -> String?) {
        scope.launch {
            person.identifiedWithFirebase(identity)
            sessions.identifiedWithFirebase(name, email, firebaseIdToken)
            // Only the server learns who the token is for, so this may be another person: the board
            // (votes, "mine", hidden authors) is emptied and loads again with their session.
            requests.adoptAnyone()
            refreshSession()
        }
    }

    /**
     * The person's public name and picture in your app, such as a username and an avatar. A Requests
     * board set to "Names and pictures from your app" in the dashboard shows them on that person's
     * requests and comments, in place of their first name; people without a profile show their first
     * name and no picture. The form's "Post anonymously" switch still leaves both off.
     *
     * Call it whenever you know them: before or after [configure] and [identify], for people who
     * are not signed in too, and at every launch if that is simplest (the same values again do
     * nothing). Null clears that field, and both null tells Hailbell this person has no profile
     * any more. [photoUrl] must be an `https` address of at most 500 characters on a public host
     * name; anything else counts as no picture, and logcat says why. The profile is remembered on
     * the phone together with who it was set for: [reset], [deleteData] and [identify] as another
     * user than that person (also the first [identify] after a relaunch) forget it without
     * touching what Hailbell holds for either person, so call this after those, for the next
     * person. Signing in (an [identify] when nobody was identified) keeps it.
     *
     * One case the phone cannot see: a Firebase user, or one named only by an identity token the
     * phone can't read, replaced by another one without [reset] in between. The phone never
     * learns who they are, so the profile stays and goes to the new person's account until you
     * call this for them. So call [reset] at sign-out, and call this after [identify] whenever
     * the signed-in user changes.
     *
     * Everyone on the board can see it, so pass only what is already public in your app.
     */
    @JvmStatic
    fun setProfile(name: String?, photoUrl: String?) {
        if (!photoUrl.isNullOrBlank()) PublicProfile.photoProblem(photoUrl)?.let { why ->
            android.util.Log.w("Hailbell", "setProfile: no picture is shown for this photoUrl, because $why")
        }
        scope.launch {
            // The name their next request would show changes with it: Post waits for the session's answer.
            if (!sessions.setProfile(PublicProfile.clean(name, photoUrl)) || !isConfigured) return@launch
            refreshSession()
        }
    }

    /** Extra context shown next to the conversation, e.g. mapOf("plan" to "free"). */
    @JvmStatic
    fun setMetadata(metadata: Map<String, String>) {
        scope.launch {
            sessions.addMetadata(metadata)
            refreshSession()
        }
    }

    /** Clears the identity, for example on sign-out. The next session starts as this install's anonymous chat. */
    @JvmStatic
    fun reset() {
        scope.launch {
            // An app may call this at every start while nobody is signed in. That changes nobody: a
            // request push tapped to open the app still opens. It is dropped when someone was
            // signed in, here or (by the saved board) when the app last ran.
            val was = identity
            requests.owned { owned -> person.signedOut(was, owned) }
            // Their public name and picture go with them: forgotten here, and nothing is sent about them.
            sessions.reset()
            chat.reset()
            requests.reset()
            refreshSession()
        }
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
        withContext(Dispatchers.Main.immediate) {
            sessions.deleted()
            chat.reset()
            requests.reset()
            person.deleted()
            refreshSession()
        }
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

    /**
     * Opens Hailbell over the given activity. For a chat-only app that is the chat, as a sheet. With
     * Requests on in the dashboard it is the screen the dashboard puts first, full screen: the board
     * of requests (with a button to the chat) or the chat (with a button to the board).
     */
    @JvmStatic
    fun open(activity: Activity) = show(activity, null, null)

    /**
     * Opens one screen directly: [HailbellSurface.REQUESTS] for the board, [HailbellSurface.CHAT] for
     * the chat. When the dashboard has that one off, the one that is on opens instead.
     */
    @JvmStatic
    fun open(activity: Activity, surface: HailbellSurface) = show(activity, surface, null)

    /**
     * Opens the board on one request. Not part of the public API yet. A tapped push about a request
     * needs no call from the app: the SDK opens it (HailbellPush.handleTap for a notification the
     * app showed itself).
     */
    @InternalHailbellApi
    @JvmStatic
    fun openRequest(activity: Activity, requestId: String) = show(activity, HailbellSurface.REQUESTS, requestId)

    /**
     * The new request form's Post button: [send] is called with whether the name is left off, once
     * the SDK knows the name this person's request would show ([PostingName.post]). False when the
     * session that would say could not be had.
     */
    internal suspend fun postWhenNameKnown(on: () -> Boolean, send: (anonymous: Boolean) -> Unit): Boolean =
        postingName.post(on, { sessionSettled }, ::reconnectNow, sessions.answers, send)

    /** Takes the server's answer about Requests and saves it for the next launch. */
    internal fun applyRequests(config: RequestsConfig?, appId: String) {
        requestsConfig.value = config
        Client.prefs(context).edit().apply {
            val saved = RequestsConfig.encode(config)
            if (saved == null) remove(RequestsConfig.key(appId)) else putString(RequestsConfig.key(appId), saved)
        }.apply()
    }

    private fun show(activity: Activity, surface: HailbellSurface?, requestId: String?) {
        val launch = RequestsLaunch.resolve(requestsConfig.value, surface, requestId)
        // Chat only: the chat sheet, exactly as before Requests existed.
        if (!launch.board) {
            activity.startActivity(Look.from(activity, Intent(activity, ChatActivity::class.java)))
            return
        }
        // singleTop: with the screen already up, it keeps the plan it opened with and only moves to
        // what was asked for (RequestsActivity.onNewIntent) instead of stacking a second one.
        activity.startActivity(Look.from(activity, RequestsActivity.intent(activity, surface, requestId)))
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

    /**
     * Configured, and no session is on its way: the newest one has answered. A tapped push about a
     * request waits for this, so it opens for the person who is signed in now (PushTaps.kt).
     */
    internal val sessionSettled: Boolean get() = isConfigured && sessions.settled

    internal fun setUnread(count: Int) { _unreadCount.value = count }

    /** Runs on the main thread, where the chat and the Requests board keep their data. */
    internal suspend fun refreshSession(): Unit = withContext(Dispatchers.Main.immediate) { sessions.refresh() }

    /** What a session does to the app around it; the rules are in [Sessions]. */
    private class SessionHost(private val client: Client) : Sessions.Host {
        override fun asked(): Int {
            val board = requests.sessionStarting()
            PushTaps.requests.sessionAsked()
            return board
        }

        override suspend fun start(identity: Identity, profile: PublicProfile?, idToken: String?): Session =
            client.startSession(identity, profile, idToken)

        override fun started(session: Session, identity: Identity, board: Int) {
            client.token = session.token
            _unreadCount.value = session.unread
            // A screen that is already up keeps the plan it opened with; this applies from the next open.
            applyRequests(session.requests, client.appId)
            chat.sessionStarted(session)
            requests.sessionStarted(board)
            // Before a waiting tap goes on: another Firebase user than the last session's drops it.
            person.sessionServed(identity, session.conversationId)
        }

        override fun failed(error: Exception, board: Int) {
            // The one place a session failure shows up in logcat, for example a 401 for a Firebase
            // token from the wrong project.
            android.util.Log.w("Hailbell", "Session failed: ${(error as? ApiError)?.status ?: error.javaClass.simpleName} ${error.message}", error.cause)
            chat.failed(error)
            requests.sessionFailed(board)
            scheduleRetry(error)
        }

        override fun answered() = PushTaps.requests.changed()

        override suspend fun served() {
            pushToken?.let { token ->
                runCatching { client.registerPush(token) }
                HailbellPush.subscribe(token)
            }
            if (placements.isNotEmpty()) runCatching { client.reportPlacements(placements) }
            retryDelay = 2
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
