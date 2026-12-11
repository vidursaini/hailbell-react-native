package com.hailbell

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Who is using the app, as far as a tapped push cares. [count] goes up when another person takes
 * over: a sign-out, another account, deleted data. A push about a request tapped before that was
 * the last person's and does not open. The same rules as the iOS SDK (`Hailbell.person`):
 *
 * - `identify` for the user who is already signed in, or for the first user of an install nobody
 *   was signed in to, changes nobody. So an app that identifies at every start keeps the tap.
 * - `reset` while nobody is signed in changes nobody either. An app may call it at every start.
 * - One Firebase user after another can't be told apart at `identify` (the SDK sees only a token),
 *   so the chat the session answers with tells them apart.
 *
 * Called on the main thread.
 */
internal class Person(private val changed: () -> Unit = {}) {
    var count = 0
        private set

    /** The chat of the Firebase user the last session was for. */
    private var firebaseChat: String? = null

    /** `identify(userId, …)`, with the identity that was in place before it. */
    fun identified(was: Identity, userId: String?) {
        firebaseChat = null
        // Another account than the one in place, without reset() in between.
        if (was.firebaseIdToken != null || (was.userId != null && was.userId != userId)) change()
    }

    /** `identify` with a Firebase token, with the identity that was in place before it. */
    fun identifiedWithFirebase(was: Identity) {
        // An account named by userId or an identity token is replaced by a Firebase one.
        if (was.userId != null || was.identityToken != null) change()
    }

    /** A session started for [now], in the chat [conversationId]. */
    fun sessionServed(now: Identity, conversationId: String) {
        if (now.firebaseIdToken == null) return
        firebaseChat?.let { if (it != conversationId) change() }
        firebaseChat = conversationId
    }

    /**
     * `reset`. [boardOwned]: the saved board was a signed-in person's, in this run or the app's
     * last one.
     */
    fun signedOut(was: Identity, boardOwned: Boolean) {
        firebaseChat = null
        if (was.userId != null || was.identityToken != null || was.firebaseIdToken != null || boardOwned) change()
    }

    /** `deleteData`: whoever comes next is not the person whose data went. */
    fun deleted() {
        firebaseChat = null
        change()
    }

    /** `identify` named a user and the saved board turned out to be someone else's. */
    fun boardWasAnothers() = change()

    private fun change() {
        count++
        changed()
    }
}

/** Two reports of one tap, [RequestTaps.SAME_TAP] apart at most, are one tap. */
internal class SameTap(private val now: () -> Long) {
    private var last: Pair<String, Long>? = null

    /** True when [key] was reported a moment ago. Notes this report otherwise. */
    fun again(key: String): Boolean {
        val at = now()
        last?.let { (same, before) -> if (same == key && at - before < RequestTaps.SAME_TAP) return true }
        last = key to at
        return false
    }

    fun forget() { last = null }
}

/**
 * What a tap on a push about a request does: the rules, without Android. A request push is a
 * Hailbell push whose `hb` also names a request (`{"n":"rqn_…","request":"req_…"}`). The same rules
 * as the iOS SDK's RequestPushRouter.
 *
 * The tap opens the board on that request once Hailbell knows two things: whether the app's board
 * is on, and whose session it is. Both come with the session, so a tap that starts the app shows
 * the app and waits for the newest session to answer, [PATIENCE] at most; after that, or when the
 * session fails, the copy of the board's setting saved on the phone decides, and the request's
 * screen offers its own retry. With the board off, the tap does what any other Hailbell push
 * does: its link opens, or the app.
 *
 * A waiting tap is dropped when another person takes over the app ([Person]), and when it could
 * not open within [LIMIT].
 *
 * Called on one thread (the main thread).
 */
internal class RequestTaps(private val host: Host) {
    interface Host {
        /** `Hailbell.configure` has run. */
        val configured: Boolean

        /** The newest session has answered: it started, or it failed. */
        val settled: Boolean

        /** The app's board is on: the server's last answer, or the copy saved on the phone. */
        val boardOn: Boolean

        /** Goes up when another person takes over the app ([Person.count]). */
        val person: Int

        /** Milliseconds that only go up. */
        fun now(): Long

        /** Shows the board on this request. */
        fun open(requestId: String)

        /** The board is off: what a tap on any other Hailbell push does. [appShown]: the app is already in front. */
        fun otherwise(link: String?, appShown: Boolean)

        /** Brings the app to the front, as a tap on its icon does. */
        fun showApp()

        /** Calls [work] in about [ms] milliseconds. */
        fun later(ms: Long, work: () -> Unit)
    }

    private class Waiting(val requestId: String, val link: String?, val since: Long, val person: Int) {
        /** The wait for a slow session counts from here: the tap, or `configure` when that came later. */
        var patienceFrom = since

        /** Found the app not configured yet: its wait for the session starts when one is asked for. */
        var beforeConfigure = false
    }

    private var waiting: Waiting? = null
    private var held = false
    private val same = SameTap(host::now)

    /** True while a tap waits for its session. For tests. */
    val isWaiting: Boolean get() = waiting != null

    /**
     * Flutter and React Native: the app's own code (Dart, JS) has not run yet in this process, so
     * the session that is out may not be the signed-in person's. Taps wait for [release], at most
     * [PATIENCE] after the tap.
     */
    fun hold() { held = true }

    /** The app's own code has run. A waiting tap goes on once the session it started has answered. */
    fun release() {
        held = false
        changed()
    }

    /**
     * A request push was tapped. [notificationId] is the push's own id (`n`), and [link] the link it
     * carries, if any, for a board that is off.
     */
    fun tapped(requestId: String, notificationId: String? = null, link: String? = null) {
        // One tap can be reported twice: by the SDK's own notification and by the app's push library
        // through HailbellPush.handleTap. It opens once.
        if (same.again("${notificationId.orEmpty()}|$requestId")) return
        val wait = Waiting(requestId, link, host.now(), host.person)
        if (ready(wait)) {
            waiting = null
            act(wait, appShown = false)
            return
        }
        // One tap waits at a time: a second one replaces the first, so only one screen opens.
        waiting = wait
        host.showApp()
        host.later(PATIENCE) { changed() }
    }

    /**
     * A session was asked for. A tap that arrived before `configure` starts its wait for the
     * session here, not at the tap: the time until `configure` is the app's, not the network's.
     */
    fun sessionAsked() {
        val wait = waiting ?: return
        if (!wait.beforeConfigure) return
        wait.beforeConfigure = false
        wait.patienceFrom = host.now()
        host.later(PATIENCE) { changed() }
    }

    /** Something a waiting tap waits for changed: a session answered, or its patience ran out. */
    fun changed() {
        val wait = waiting ?: return
        // Signed out, or another person signed in, since the tap: it was the last person's.
        if (wait.person != host.person) {
            waiting = null
            return
        }
        if (host.now() - wait.since >= LIMIT) {
            // Too long ago (an app that configures Hailbell only after its own sign-in screen): the
            // person has moved on, and a screen opening now would surprise them.
            waiting = null
            return
        }
        if (!ready(wait)) return
        waiting = null
        act(wait, appShown = true)
    }

    /** Another person took over the app: nothing that was tapped before it opens after it. */
    fun personChanged() {
        waiting = null
        same.forget()
    }

    private fun ready(wait: Waiting): Boolean {
        // Without configure there is no App ID, so not even the saved setting can be read.
        if (!host.configured) {
            wait.beforeConfigure = true
            return false
        }
        // A tap from before `configure` has no session to be patient with until one is asked for.
        if (!wait.beforeConfigure && host.now() - wait.patienceFrom >= PATIENCE) {
            // Waited long enough, for the app's own code and for the session: go on with what is saved.
            held = false
            return true
        }
        return !held && host.settled
    }

    private fun act(wait: Waiting, appShown: Boolean) {
        if (host.boardOn) host.open(wait.requestId) else host.otherwise(wait.link, appShown)
    }

    companion object {
        /** How long a tap waits for a session (and for Dart or JS) before it goes on with what is saved. */
        const val PATIENCE = 4_000L

        /** Two reports of one tap this close together are one tap. */
        const val SAME_TAP = 2_000L

        /** A tap that could not open within this time is dropped. */
        const val LIMIT = 60_000L
    }
}

/**
 * Flutter and React Native: when a tapped push about a request stops waiting for the app's own code
 * (Dart, JS), which signs the person in. The rules, without Android; [hold] is told true once and
 * false once.
 *
 * - `configure` from that code is not the end of the wait: `identify` usually follows it, in a
 *   later turn of the main thread. So the wait ends [AFTER_CONFIGURE] after `configure`, or at
 *   `identify`, whichever comes first.
 * - Code that runs with no screen (a background task woken by a push) does not end the wait: the
 *   code that signs the person in runs when the app's screen starts. A tap later in that process
 *   still waits for it.
 * - Code that never says anything ends the wait [FALLBACK] after it started, or after the app's
 *   first screen when it started without one.
 *
 * Called on the main thread.
 */
internal class AppCodeHold(private val hold: (Boolean) -> Unit, private val later: (ms: Long, work: () -> Unit) -> Unit) {
    private var started = false
    private var screen = false
    private var over = false

    /** The process started and Hailbell is configured from what was saved: taps wait for the app's code. */
    fun processStarted() {
        if (!over) hold(true)
    }

    /** The app's own code is up (the React Native module was created). */
    fun codeStarted() {
        started = true
        later(FALLBACK) { end() }
    }

    /** One of the app's activities was created. */
    fun screenCreated() {
        if (screen) return
        screen = true
        // The code was up before any screen (a background task): it has until now plus FALLBACK.
        if (started) later(FALLBACK) { end() }
    }

    /** The app's code called `configure`. */
    fun configured() = later(AFTER_CONFIGURE) { end() }

    /** The app's code called `identify`. */
    fun identified() = end()

    private fun end() {
        if (over || !screen) return
        over = true
        hold(false)
    }

    companion object {
        /** `identify` gets this long after `configure` before a waiting tap goes on. */
        const val AFTER_CONFIGURE = 600L

        /** Code that neither configures nor identifies is waited for this long. */
        const val FALLBACK = 2_000L
    }
}

/** What a tapped push's data is, for [HailbellPush.handleTap]. */
internal sealed class TappedPush {
    /** Not Hailbell's, or nothing in it can be read: the app handles it. */
    object NotOurs : TappedPush()

    /** A chat reply. */
    object Reply : TappedPush()

    /** A campaign or a push about a request, with its `hb`. */
    class Push(val hb: JSONObject) : TappedPush()

    companion object {
        fun of(data: Map<String, String>): TappedPush {
            Campaigns.parse(data)?.let { return Push(it) }
            // `hb` that is not JSON, or names no notification, is nobody's: opening the chat for it
            // would be a guess. Only the reply marker opens the chat.
            return if (data.containsKey("hailbell")) Reply else NotOurs
        }
    }
}

/** Taps on Hailbell's pushes: a campaign opens its link, a push about a request opens that request. */
internal object PushTaps {
    private lateinit var app: Context
    private val main by lazy { Handler(Looper.getMainLooper()) }

    val requests: RequestTaps = RequestTaps(object : RequestTaps.Host {
        override val configured: Boolean get() = Hailbell.isConfigured
        override val settled: Boolean get() = Hailbell.sessionSettled
        override val boardOn: Boolean get() = Hailbell.requestsConfig.value != null
        override val person: Int get() = Hailbell.person.count
        override fun now(): Long = android.os.SystemClock.elapsedRealtime()
        override fun open(requestId: String) = openRequest(app, requestId)
        override fun otherwise(link: String?, appShown: Boolean) {
            if (link != null || !appShown) openLink(app, link)
        }
        override fun showApp() = openLink(app, null)
        override fun later(ms: Long, work: () -> Unit) { main.postDelayed(work, ms) }
    })

    /** For Hailbell's React Native package: when taps stop waiting for JS. Main thread. */
    val appCode = AppCodeHold(
        hold = { held -> if (held) requests.hold() else requests.release() },
        later = { ms, work -> main.postDelayed(work, ms) },
    )

    /** A campaign tap reported twice (the SDK's own notification, and the app's push library) counts once. */
    private val campaigns = SameTap { android.os.SystemClock.elapsedRealtime() }

    /** The request a push is about, or null for any other push. */
    fun requestId(hb: JSONObject?): String? = hb?.optString("request")?.takeIf { it.isNotEmpty() }

    /**
     * A tapped campaign or request push, with its `hb`. A campaign's open is counted and its link
     * opens (the app, with no link). A request push opens the request and is not counted: the
     * server keeps no numbers for those.
     */
    fun tapped(context: Context, hb: JSONObject?) {
        app = context.applicationContext
        val request = requestId(hb)
        val link = hb?.optString("u")?.takeIf { it.isNotEmpty() }
        if (hb != null && request != null) {
            // On the main thread, where the session and the board's data live.
            Hailbell.scope.launch { requests.tapped(request, hb.optString("n"), link) }
            return
        }
        if (hb != null) {
            // The same campaign from PushOpenActivity and from HailbellPush.handleTap: one open is
            // counted and its link opens once.
            val twice = synchronized(campaigns) { campaigns.again(hb.optString("n")) }
            if (twice) return
            Hailbell.scope.launch { runCatching { Hailbell.client?.request("POST", "/v1/push/opened", Campaigns.ping(hb), authorized = false) } }
        }
        openLink(app, link)
    }

    /** A push's link, in the app when it takes the link, else wherever Android opens it; with no link, the app. */
    private fun openLink(context: Context, link: String?) {
        val next = link?.let { Intent(Intent.ACTION_VIEW, Uri.parse(it)).setPackage(context.packageName).takeIf { i -> i.resolveActivity(context.packageManager) != null } }
            ?: link?.let { Intent(Intent.ACTION_VIEW, Uri.parse(it)) }
            ?: context.packageManager.getLaunchIntentForPackage(context.packageName)
        next?.let { runCatching { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }

    /**
     * How the Requests screen is started for a push. In the app's task ([Intent.FLAG_ACTIVITY_NEW_TASK],
     * as the start comes from no activity). A Requests screen that is already up comes to the front
     * and moves to the request, instead of a second one stacking
     * ([Intent.FLAG_ACTIVITY_REORDER_TO_FRONT], and [Intent.FLAG_ACTIVITY_SINGLE_TOP] when it is on
     * top). Never [Intent.FLAG_ACTIVITY_CLEAR_TOP]: that would destroy what the app opened above
     * the Requests screen, such as a paywall in the middle of a purchase. Those screens stay where
     * they are, under the request.
     */
    const val OPEN_REQUEST_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP

    /**
     * The board on one request, over whatever the app shows. A chat sheet that is up closes, so
     * back from the request is the board's list and then the app.
     *
     * Android refuses to start a screen for an app that is in the background (Android 10 and
     * later, stricter from 12), and says so only in logcat: the tap is then lost. A tap on a
     * notification is exempt, and so is an app that is in front, which is why
     * [HailbellPush.handleTap] must be called from the tapped notification's activity or with the
     * app in front.
     */
    private fun openRequest(context: Context, requestId: String) {
        val chat = ChatActivity.current?.get()?.takeIf { !it.isFinishing }
        val intent = RequestsActivity.intent(context, HailbellSurface.REQUESTS, requestId, fromPush = true).addFlags(OPEN_REQUEST_FLAGS)
        if (runCatching { context.startActivity(intent) }.isFailure) return
        chat?.finish()
    }
}
