package com.hailbell

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

// Requests: a public board where an app's users post feature requests, vote and comment, and the
// team answers. This file holds the data and the pure rules, the same as the iOS SDK's
// Requests.swift; the store is RequestsStore.kt and the screens are Requests*Screen.kt.

/** A screen `Hailbell.open(activity, surface)` can open directly. */
enum class HailbellSurface {
    /** The public board of feature requests. */
    REQUESTS,

    /** The private chat with the team. */
    CHAT,
}

/**
 * Marks parts of Hailbell that apps should not call yet: they are used by Hailbell's own packages
 * and tests, and may change in any release.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "Not part of Hailbell's public API yet. It may change in any release.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CLASS)
annotation class InternalHailbellApi

/**
 * What the dashboard chose for Requests, from the `requests` field of the session. Null means the
 * app is chat only.
 */
internal data class RequestsConfig(
    val mode: Mode,
    /** The owner's word for "Requests", used in titles and the search field. */
    val label: String? = null,
    /**
     * "anonymous", "first" or "profile" (the app's own public names and pictures, [PublicProfile]):
     * how the server names users. The server applies it; kept for reference.
     */
    val names: String? = null,
    /**
     * The name this person's requests would show (their public name on a "profile" board, else
     * their first name), when the board shows names and they have one. Null otherwise, and from a
     * server that doesn't send it. While it is set, the new request form offers to post without it.
     * It is never saved on the phone: it comes with each session.
     */
    val postAs: String? = null,
    /** The picture that goes with [postAs], an https address. Null when there is none. Never saved either. */
    val postAsPhoto: String? = null,
    val moderation: Moderation? = null,
) {
    data class Moderation(val provider: String, val revision: String)

    enum class Mode(val raw: String) {
        /** `open()` shows the board; a button opens the chat. */
        REQUESTS_FIRST("requests_first"),

        /** `open()` shows the chat; a button in its header opens the board. */
        CHAT_FIRST("chat_first"),

        /** The board alone. No chat button anywhere. */
        REQUESTS("requests"),
    }

    val hasChat: Boolean get() = mode != Mode.REQUESTS

    /** The board's title: the owner's label, or "Requests" in the user's language. */
    val title: String get() = title(label)

    fun json(): JSONObject = JSONObject().put("mode", mode.raw).putOpt("label", label).putOpt("names", names)

    companion object {
        /**
         * Only `mode` must be one this SDK knows. Anything else wrong with the field is dropped, and a
         * value that is not an object with a known mode is null: chat only, never a failed session.
         */
        fun parse(value: Any?): RequestsConfig? {
            val o = value as? JSONObject ?: return null
            val raw = o.opt("mode") as? String ?: return null
            val mode = Mode.entries.firstOrNull { it.raw == raw } ?: return null
            val label = (o.opt("label") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val postAs = (o.opt("postAs") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            // A picture only ever goes with a name: without one the form has no row to show it in.
            val photo = postAs?.let { PublicProfile.https(o.opt("postAsPhoto")) }
            val moderation = o.optJSONObject("moderation")?.let {
                val provider = it.opt("provider") as? String
                val revision = it.opt("revision") as? String
                if (provider.isNullOrBlank() || revision.isNullOrBlank()) null else Moderation(provider, revision)
            }
            return RequestsConfig(mode, label, o.opt("names") as? String, postAs, photo, moderation)
        }

        fun title(label: String?): String = label ?: L10n.text("requests")

        fun searchPrompt(label: String?): String =
            label?.let { L10n.text("searchLabel", mapOf("label" to it)) } ?: L10n.text("searchRequests")

        // The copy kept on the phone: the last value the server sent for this app, so `open()` knows
        // the first screen before the network answers. Nothing saved means chat only.

        fun key(appId: String) = "requests.$appId"

        /** What [encode] wrote, read back. A value this SDK can't read (a mode added later) is chat only. */
        fun decode(saved: String?): RequestsConfig? {
            if (saved.isNullOrEmpty()) return null
            return parse(runCatching { JSONObject(saved) }.getOrNull())
        }

        fun encode(config: RequestsConfig?): String? = config?.json()?.toString()
    }
}

/**
 * "Post anonymously" in the new request form, as the person last left it: kept on the phone for
 * their next request, and off until they turn it on. [load] and [save] read and write the phone's
 * copy.
 */
internal class AnonymousChoice(load: () -> Boolean, private val save: (Boolean) -> Unit) {
    val on = MutableStateFlow(runCatching(load).getOrDefault(false))

    fun set(value: Boolean) {
        on.value = value
        runCatching { save(value) }
    }

    companion object {
        /** Kept per App ID, like the iOS SDK and the web widget: two apps never share the choice. */
        fun key(appId: String) = "requests.anonymous.$appId"

        /**
         * Whether a request goes out without the name: the switch is on, and the form showed it
         * ([postAs] is the name the board would show; with none there is nothing to leave off).
         */
        fun sends(on: Boolean, postAs: String?): Boolean = on && postAs != null

        /** The picture the form shows before "Shown as …": [photo] while the switch is off, none once it is on. */
        fun shownPhoto(on: Boolean, photo: String?): String? = photo.takeIf { !on }
    }
}

/**
 * The public name and picture the app gave for the person using it (`Hailbell.setProfile`): what a
 * Requests board set to "Names and pictures from your app" shows on their requests and comments.
 */
internal data class PublicProfile(val name: String? = null, val photoUrl: String? = null) {
    val isEmpty: Boolean get() = name == null && photoUrl == null

    /** The session's `profile` field. Both keys always go, null included: the server replaces both. */
    fun json(): JSONObject = JSONObject().put("name", name ?: JSONObject.NULL).put("photoUrl", photoUrl ?: JSONObject.NULL)

    companion object {
        /**
         * What the app passed, tidied the way the server would: a name without outer spaces (empty
         * is none), and a picture only when its address is https.
         */
        fun clean(name: String?, photoUrl: String?): PublicProfile =
            PublicProfile(name?.trim()?.takeIf { it.isNotEmpty() }, https(photoUrl))

        /** The server's limit on a picture's address. */
        const val MOST_ADDRESS = 500

        /**
         * [value] when it is an address a picture may be loaded from, else null: see
         * [photoProblem]. The screens load pictures only from addresses that passed here.
         */
        fun https(value: Any?): String? = if (photoProblem(value) == null) (value as String).trim() else null

        /**
         * Why [value] is not an address a picture may be loaded from, or null when it is one. The
         * rule is the server's (`cleanPhotoUrl` in worker/src/requests.js), read from the text
         * itself: `https://`, at most 500 characters, no space or character that a real address
         * has percent-encoded, no user name or password, and a normal public host name (a dot, no
         * IP address of either kind, no private network suffix, no trailing dot).
         */
        fun photoProblem(value: Any?): String? {
            val text = (value as? String)?.trim() ?: return "it is not text"
            if (text.isEmpty()) return "it is empty"
            if (text.length > MOST_ADDRESS) return "it is longer than $MOST_ADDRESS characters"
            if (!text.startsWith("https://", ignoreCase = true)) return "it does not start with https://"
            text.firstOrNull { it.isWhitespace() || it in UNSAFE || it.code < 0x20 || it.code in 0x7f..0x9f }?.let {
                return if (it.isWhitespace() || it.isISOControl()) "it has a space or a control character in it" else "it has the character $it in it, which an address has percent-encoded"
            }
            val end = text.indexOfAny(charArrayOf('/', '?', '#'), 8).let { if (it == -1) text.length else it }
            val authority = text.substring(8, end)
            if ('@' in authority) return "it has a user name or password before the host"
            return hostProblem(authority)
        }

        /** Characters the server refuses anywhere in an address: they could end an HTML attribute, a CSS url() or a Markdown link. */
        private const val UNSAFE = "\"'<>`\\(){}|^"
        private val HOST_LABEL = Regex("[a-z0-9_-]{1,63}")
        private val HOST_TLD = Regex("[a-z]{2,63}|xn--[a-z0-9-]{1,59}")
        private val PRIVATE_SUFFIXES = listOf("local", "localhost", "internal", "lan", "home.arpa")

        /** Why the host (with its port, if any) between `https://` and the path is not a normal public host name, or null. */
        private fun hostProblem(authority: String): String? {
            if (authority.startsWith("[")) return "its host is an IP address"
            val colon = authority.lastIndexOf(':')
            if (colon != -1 && !authority.substring(colon + 1).let { it.length <= 5 && it.all(Char::isDigit) }) return "its port is not a number"
            val typed = if (colon == -1) authority else authority.substring(0, colon)
            if (typed.isEmpty()) return "it has no host"
            if (typed.endsWith(".")) return "its host ends in a dot"
            // A name in another script is the same host as its punycode form, which is what the server keeps.
            val host = (if (typed.all { it.code < 0x80 }) typed else runCatching { java.net.IDN.toASCII(typed) }.getOrNull() ?: return "its host is not a public host name")
                .lowercase(java.util.Locale.ROOT)
            if (host.length > 253) return "its host is too long"
            val labels = host.split('.')
            if (labels.size < 2) return "its host has no dot in it"
            if (labels.all { l -> l.isNotEmpty() && l.all(Char::isDigit) } || labels.last().let { it.isNotEmpty() && (it.all(Char::isDigit) || it.startsWith("0x")) }) return "its host is an IP address"
            PRIVATE_SUFFIXES.firstOrNull { host == it || host.endsWith(".$it") }?.let { return "its host ends in .$it, a private network name" }
            if (!labels.all(HOST_LABEL::matches) || !HOST_TLD.matches(labels.last())) return "its host is not a public host name"
            return null
        }

        /** Kept per App ID, like the anonymous choice. */
        fun key(appId: String) = "requests.profile.$appId"

        /** What [json] wrote, read back and tidied again. Null when nothing (readable) was saved. */
        fun decode(saved: String?): PublicProfile? {
            if (saved.isNullOrEmpty()) return null
            val o = runCatching { JSONObject(saved) }.getOrNull() ?: return null
            return clean(o.opt("name") as? String, o.opt("photoUrl") as? String)
        }
    }
}

/**
 * Who a saved profile was set for, kept with it on the phone. Null is someone who was not signed
 * in; a profile saved without one counts as that. `u:<id>` is a user named by `userId` or by the
 * `sub` of an identity token. [FIREBASE] is a Firebase user and [UNREADABLE] an identity token
 * whose user the phone can't read: the phone never learns who either is, so it cannot tell one
 * such person from the next.
 */
internal object ProfileOwner {
    const val FIREBASE = "fb"
    const val UNREADABLE = "?"

    /** Who [identity] is, as an owner. */
    fun of(identity: Identity): String? = when {
        identity.firebaseIdToken != null -> FIREBASE
        else -> Sessions.person(identity)?.let { "u:$it" } ?: identity.identityToken?.let { UNREADABLE }
    }

    /**
     * True when an `identify` as [now] puts another person in [owner]'s place, as far as the phone
     * can tell. Signing in (the owner was not signed in) is the same person getting an account.
     * One Firebase user after another, or one unreadable identity token after another, is not
     * counted: the phone can't see whose they are, and an app that identifies at every resume
     * must keep its profile.
     */
    fun another(owner: String?, now: String?): Boolean = owner != null && owner != now

    /** The owner saved with a profile ([ProfileMemory]'s copy on the phone). */
    fun decode(saved: String?): String? =
        runCatching { JSONObject(saved ?: return null).opt("owner") as? String }.getOrNull()?.takeIf { it.isNotEmpty() }
}

/**
 * What this phone has to tell the server about the profile. Null when there is nothing to say (the
 * app never set one, it was another person's, or the app cleared it and the server has heard): the
 * session then leaves `profile` out, and the server keeps what it has. A profile the app set goes
 * with every session of the person it was set for ([owner], saved with it, so the rule holds
 * across launches too). An empty one is a clear waiting to be said once: the app asked for it with
 * `setProfile(null, null)`. [attach] gives it the phone's storage at `configure`; what happened
 * before that waits in memory and is judged against the saved copy then.
 */
internal class ProfileMemory {
    /** Writes the saved copy; null removes it. */
    private var save: ((String?) -> Unit)? = null

    /** Set or forgotten before [attach]. */
    private var early = false

    /** Forgotten before [attach]: the saved copy was the last person's, whatever it holds. */
    private var forgot = false

    var current: PublicProfile? = null
        private set

    /** Who [current] was set for ([ProfileOwner]). Means something only while there is one. */
    var owner: String? = null
        private set

    /**
     * The app set new values before saying who is here, on a phone whose saved profile was a
     * signed-in person's (they were signed in when the app last closed). Until `identify`, the
     * sessions of this launch are for nobody and leave it out: it is most likely for the person
     * about to be named, not for the install's signed-out chat. Not saved: if nobody signs in,
     * the next launch sends it as a signed-out profile.
     */
    private var awaitsIdentify = false

    /**
     * [now] is who the app has identified already, if it called `identify` before `configure`.
     * True when the saved profile was another person's and was forgotten.
     */
    fun attach(load: () -> String?, save: (String?) -> Unit, now: String? = null): Boolean {
        this.save = save
        val text = runCatching(load).getOrNull()
        val saved = PublicProfile.decode(text).takeIf { !forgot }
        val savedOwner = saved?.let { ProfileOwner.decode(text) }
        val said = current.takeIf { early }
        early = false
        forgot = false
        if (said != null && said != (saved ?: PublicProfile())) {
            // New values, set before `configure`: they win over the saved copy.
            if (savedOwner != null && now == null) awaitsIdentify = true
            write()
            return false
        }
        // Nothing new was said: the saved copy stands, with whose it is.
        current = saved
        owner = savedOwner
        if (saved == null && text != null) write()
        // With nobody identified yet it waits as it is: `identify` judges it when it comes.
        return now != null && identified(now)
    }

    /**
     * `setProfile` while [now] is using the app. False, with nothing to send, when [profile] is
     * what the phone holds already, whoever is signed in at this moment: many apps call it at
     * every launch, often before `identify`, and the saved profile keeps its owner so `identify`
     * can still tell whose it is. An app with no profile to give says nothing new by passing
     * nulls. A change is [now]'s from here on. It is also false, with the change saved, when it
     * waits for `identify` ([awaitsIdentify]): that session carries it.
     */
    fun set(profile: PublicProfile, now: String? = null): Boolean {
        if (save == null) {
            // Before `configure` the saved copy is not known: `attach` compares the two.
            if (early && profile == current) return false
            current = profile
            owner = now
            early = true
            return true
        }
        val had = current
        if (profile == (had ?: PublicProfile())) return false
        if (had != null && owner != null && now == null) awaitsIdentify = true
        current = profile
        owner = now
        write()
        return !awaitsIdentify
    }

    /**
     * `identify` as [now], also the first one after a launch, when [owner] is all that says whose
     * the saved profile is. Another person than the owner: forgotten, true. Otherwise it stays,
     * and someone who was not signed in until now takes it with them.
     */
    fun identified(now: String?): Boolean {
        awaitsIdentify = false
        if (current == null) return false
        if (ProfileOwner.another(owner, now)) {
            forget()
            return true
        }
        own(now)
        return false
    }

    /**
     * Another person takes over (`reset()`, `deleteData()`, `identify` as someone else): the name
     * and picture were the last person's, so they are forgotten here and nothing is said to the
     * server about them. That includes a set or a clear the server has not answered yet: it was
     * made for the person before, and never rides on the next person's session. True when there
     * was something to forget.
     */
    fun forget(): Boolean {
        val had = current != null
        current = null
        owner = null
        awaitsIdentify = false
        if (save == null) {
            early = true
            forgot = true
        } else if (had) write()
        return had
    }

    /**
     * What a session for [now] carries. Nothing when the profile is someone else's: a signed-in
     * person's never goes with the anonymous session `configure` starts before the app's
     * `identify`, and new values that wait for `identify` don't either.
     */
    fun forSession(now: String?): PublicProfile? = current?.takeIf { !awaitsIdentify && owner == now }

    /**
     * A session carried [sent]. A cleared profile needs saying once: after that sessions leave the
     * field out, so nothing here overwrites a profile set from another device.
     */
    fun sent(sent: PublicProfile?) {
        if (sent == null || !sent.isEmpty || current != sent) return
        current = null
        owner = null
        write()
    }

    private fun own(next: String?) {
        if (next == owner) return
        owner = next
        if (save != null) write()
    }

    private fun write() {
        runCatching { save?.invoke(current?.let { it.json().putOpt("owner", owner).toString() }) }
    }
}

/**
 * The session requests that are on their way to the server with a profile. The app starts several
 * sessions close together (`configure`, `identify`, `setProfile`), and the server may hear them in
 * any order: an older one that carries the previous profile could arrive after the newer one and
 * put that profile back, while the app shows the new name. So a session waits for the requests
 * still out with another profile before its own goes. Sessions with the same profile go at once as
 * before. Only the request itself is noted, which the client gives up on after 20 seconds
 * ([Client.http]), never the app's own code that runs before it. Used on one thread (the main one).
 */
internal class ProfileFlights {
    private class Flight(val profile: PublicProfile, val done: kotlinx.coroutines.CompletableJob = kotlinx.coroutines.Job())

    private val out = ArrayList<Flight>()

    /**
     * Returns once no request is out with a profile other than [profile], or after [bound]
     * milliseconds. A request still out by then is stuck: it is no longer waited for, by this
     * session or a later one.
     */
    suspend fun clearFor(profile: PublicProfile?, bound: Long = BOUND) {
        val cleared = kotlinx.coroutines.withTimeoutOrNull(bound) {
            while (true) (out.firstOrNull { it.profile != profile } ?: break).done.join()
            true
        }
        if (cleared == null) out.removeAll { it.profile != profile }
    }

    /** Runs the session request [call], noted as out with [profile] until it answers or fails. */
    suspend fun <T> carry(profile: PublicProfile?, call: suspend () -> T): T {
        val flight = profile?.let(::Flight)?.also(out::add)
        try {
            return call()
        } finally {
            flight?.let {
                out.remove(it)
                it.done.complete()
            }
        }
    }

    companion object {
        /**
         * The longest a session waits for older requests, in milliseconds. Longer than the 20
         * seconds a request may take, so in practice the request ends first and the order holds.
         */
        const val BOUND = 25_000L
    }
}

/**
 * The name (and picture) a new request would show for the person using the app, as far as the SDK
 * knows. It comes with each session and is never saved, so it is not known when the app starts, and
 * not known again when another person takes over or the app changes their public profile, until
 * their session answers. While it is not known
 * the new request form does not post: a request sent then could not carry "Post anonymously", and
 * would show the name of someone who chose to hide it.
 */
internal class PostingName {
    sealed interface State

    /** No session has answered for this person yet. */
    data object Unknown : State

    /**
     * The server's answer: [name], or null when their requests show no name (nothing to hide), and
     * the picture shown with it, if any.
     */
    data class Known(val name: String?, val photo: String? = null) : State

    val state = MutableStateFlow<State>(Unknown)

    /** The name while it is known and there is one: what the switch row shows. */
    val name: String? get() = (state.value as? Known)?.name

    /**
     * `identify`, `reset` or `deleteData` put [now] in place of [was]. The same person again (an
     * app that identifies at every start or resume) keeps the name; anyone else's is forgotten.
     */
    fun identityChanged(was: Identity, now: Identity) {
        if (!same(was, now)) forget()
    }

    fun forget() { state.value = Unknown }

    /** The newest session answered: [postAs] is `requests.postAs` and [photo] `requests.postAsPhoto`, null when absent. */
    fun sessionAnswered(postAs: String?, photo: String? = null) { state.value = Known(postAs, photo.takeIf { postAs != null }) }

    /**
     * What the form's Post button does: [send] with whether the name is left off ([on] is the
     * switch, read at that moment), once the name is known. Not known yet, it waits for the session that is out ([settled] false), or asks
     * for one ([reconnect]) when the last one failed, and then for [answered] to change. False,
     * with nothing sent, when that session fails too: there is still no name to go by.
     */
    suspend fun post(
        on: () -> Boolean, settled: () -> Boolean, reconnect: () -> Unit, answered: kotlinx.coroutines.flow.Flow<Int>, send: (anonymous: Boolean) -> Unit,
    ): Boolean {
        if (state.value is Unknown) {
            if (settled()) reconnect()
            answered.first { state.value is Known || settled() }
        }
        val known = state.value as? Known ?: return false
        send(AnonymousChoice.sends(on(), known.name))
        return true
    }

    companion object {
        /**
         * True when [now] is surely the person [was] was, with the name they had: the same user id
         * and name, and no Firebase token on either side (the SDK can't see whose that is).
         */
        fun same(was: Identity, now: Identity): Boolean =
            was.firebaseIdToken == null && now.firebaseIdToken == null && was.userId == now.userId && was.name == now.name
    }
}

/**
 * Which screen an `open` call shows, decided once when it is called. A screen that is already up
 * keeps the plan it opened with: a new answer from the server applies the next time.
 */
internal data class RequestsLaunch(
    /** False for a chat-only app: the chat opens exactly as it did before Requests existed. */
    val board: Boolean,
    val root: Root,
    /** The chat's header gets a button to the board (the chat is the first screen). */
    val requestsButton: Boolean,
    /** The board gets a floating button to the chat (the board is the first screen). */
    val chatButton: Boolean,
    /** A request to show on top of the board straight away. */
    val requestId: String?,
    val label: String?,
) {
    enum class Root { CHAT, BOARD }

    companion object {
        /**
         * [config] is what the server last said, or the saved copy (null is chat only). [surface] is
         * the screen the app asked for, or null to follow the dashboard's mode. [requestId] is one
         * request to open; a chat-only app ignores it.
         */
        fun resolve(config: RequestsConfig?, surface: HailbellSurface? = null, requestId: String? = null): RequestsLaunch {
            if (config == null) return RequestsLaunch(false, Root.CHAT, requestsButton = false, chatButton = false, requestId = null, label = null)
            val root = when {
                !config.hasChat || requestId != null -> Root.BOARD
                surface != null -> if (surface == HailbellSurface.CHAT) Root.CHAT else Root.BOARD
                else -> if (config.mode == RequestsConfig.Mode.CHAT_FIRST) Root.CHAT else Root.BOARD
            }
            return RequestsLaunch(
                board = true, root = root, requestsButton = root == Root.CHAT,
                chatButton = root == Root.BOARD && config.hasChat, requestId = requestId, label = config.label,
            )
        }
    }
}

// what the server sends

internal enum class RequestStatus(val raw: String, val labelKey: String) {
    IN_REVIEW("in_review", "statusInReview"),
    PLANNED("planned", "statusPlanned"),
    IN_PROGRESS("in_progress", "statusInProgress"),
    COMPLETED("completed", "statusCompleted"),
    NOT_PLANNED("not_planned", "statusNotPlanned");

    /** The Done tab holds these; the Open tab the rest. */
    val isDone: Boolean get() = this == COMPLETED || this == NOT_PLANNED

    companion object {
        /** A status added later reads as "In review" rather than failing the request. */
        fun lenient(raw: Any?): RequestStatus = entries.firstOrNull { it.raw == raw } ?: IN_REVIEW
    }
}

// A field of the wrong type reads as missing, so one odd value never loses the request around it.
private fun JSONObject.string(key: String): String? = opt(key) as? String
private fun JSONObject.bool(key: String): Boolean = opt(key) as? Boolean ?: false
private fun JSONObject.number(key: String): Double? = (opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() }
private fun JSONObject.count(key: String): Int = maxOf(0, Math.round(number(key) ?: 0.0).toInt())

/** Who wrote a request or a comment. The server never sends more about a user than this. */
internal data class RequestAuthor(
    /** Null shows "Anonymous". */
    val name: String? = null,
    val team: Boolean = false,
    val you: Boolean = false,
    /** Their public picture, an https address. Null when they have none, and always for the team. */
    val photoUrl: String? = null,
) {
    /** "You", the team's name (the app's when the server sent none), the user's name, or "Anonymous". */
    fun displayName(appName: String): String = when {
        you -> L10n.text("you")
        name != null -> name
        team && appName.isNotEmpty() -> appName
        else -> L10n.text("anonymous")
    }

    fun json(): JSONObject = JSONObject().putOpt("name", name).put("team", team).put("you", you).putOpt("photoUrl", photoUrl)

    companion object {
        fun parse(value: Any?): RequestAuthor {
            val o = value as? JSONObject ?: return RequestAuthor()
            val name = o.string("name")?.trim()?.takeIf { it.isNotEmpty() }
            val team = o.bool("team")
            // The team's posts keep their badge and no picture, and so does a post without a name
            // (an anonymous one), whatever came with them.
            val photo = if (team || name == null) null else PublicProfile.https(o.opt("photoUrl"))
            return RequestAuthor(name, team, o.bool("you"), photo)
        }
    }
}

internal data class FeatureRequest(
    val id: String,
    val title: String,
    val body: String = "",
    val status: RequestStatus = RequestStatus.IN_REVIEW,
    val votes: Int = 0,
    val comments: Int = 0,
    /** I voted for it. */
    val voted: Boolean = false,
    /** I wrote it. */
    val mine: Boolean = false,
    /** Only I can see it: it waits for the team's review. */
    val pending: Boolean = false,
    /** The team wrote it. */
    val team: Boolean = false,
    val author: RequestAuthor = RequestAuthor(),
    /** ms since 1970 */
    val createdAt: Double = 0.0,
) {
    /** One tap on the vote button: my vote flips and the count follows. */
    fun togglingVote(): FeatureRequest = copy(voted = !voted, votes = maxOf(0, votes + if (voted) -1 else 1))

    fun json(): JSONObject = JSONObject().put("id", id).put("title", title).put("body", body).put("status", status.raw)
        .put("votes", votes).put("comments", comments).put("voted", voted).put("mine", mine).put("pending", pending)
        .put("team", team).put("author", author.json()).put("createdAt", createdAt)

    companion object {
        /**
         * Only `id` and `title` are required. A missing or mistyped field takes its quiet default, so
         * one odd request never loses the whole page. Null when it can't be read at all.
         */
        fun parse(value: Any?): FeatureRequest? {
            val o = value as? JSONObject ?: return null
            val id = o.string("id") ?: return null
            val title = o.string("title") ?: return null
            return FeatureRequest(
                id, title, o.string("body") ?: "", RequestStatus.lenient(o.opt("status")), o.count("votes"), o.count("comments"),
                o.bool("voted"), o.bool("mine"), o.bool("pending"), o.bool("team"), RequestAuthor.parse(o.opt("author")),
                o.number("createdAt") ?: 0.0,
            )
        }
    }
}

internal data class RequestComment(
    val id: String,
    /** The comment this one answers. Null at the top level. */
    val parentId: String? = null,
    val body: String,
    val author: RequestAuthor = RequestAuthor(),
    val pending: Boolean = false,
    val createdAt: Double = 0.0,
) {
    /** Replies go one level deep: answering a reply attaches to that reply's own parent. */
    val parentForReply: String get() = parentId ?: id

    companion object {
        fun parse(value: Any?): RequestComment? {
            val o = value as? JSONObject ?: return null
            val id = o.string("id") ?: return null
            return RequestComment(
                id, o.string("parentId"), o.string("body") ?: "", RequestAuthor.parse(o.opt("author")),
                o.bool("pending"), o.number("createdAt") ?: 0.0,
            )
        }
    }
}

/** A comment with the replies under it, in the order the screen draws them. */
internal data class CommentThread(val comment: RequestComment, val replies: List<RequestComment>) {
    val id: String get() = comment.id

    companion object {
        /**
         * Groups a flat list (oldest first) into top-level comments and their replies. A reply whose
         * parent is itself a reply joins that parent's thread; one whose parent is gone (deleted, or
         * written by someone the user hid) stands on its own rather than vanishing.
         */
        fun build(comments: List<RequestComment>): List<CommentThread> {
            val byId = HashMap<String, RequestComment>()
            for (c in comments) if (c.id !in byId) byId[c.id] = c
            val tops = comments.filter { root(it, byId) == null }
            val replies = LinkedHashMap<String, MutableList<RequestComment>>()
            for (c in tops) replies.getOrPut(c.id) { mutableListOf() }
            for (c in comments) root(c, byId)?.let { replies[it]?.add(c) }
            val seen = HashSet<String>()
            return tops.filter { seen.add(it.id) }.map { CommentThread(it, replies[it.id].orEmpty()) }
        }

        /** The top-level comment [c] sits under, or null when [c] is top-level itself. */
        private fun root(c: RequestComment, byId: Map<String, RequestComment>): String? {
            var parent = c.parentId?.let { byId[it] } ?: return null
            var hops = 0
            while (hops < 8) {
                parent = parent.parentId?.let { byId[it] } ?: break
                hops++
            }
            return parent.id
        }
    }
}

internal enum class RequestsTab(val raw: String) { OPEN("open"), DONE("done") }

internal enum class RequestsSort(val raw: String, val labelKey: String) {
    VOTES("votes", "sortVotes"),
    NEW("new", "sortNew"),
    STATUS("status", "sortStatus"),
}

internal data class RequestCounts(val open: Int = 0, val done: Int = 0) {
    operator fun get(tab: RequestsTab): Int = if (tab == RequestsTab.OPEN) open else done

    fun adding(tab: RequestsTab, n: Int): RequestCounts =
        if (tab == RequestsTab.OPEN) copy(open = maxOf(0, open + n)) else copy(done = maxOf(0, done + n))

    fun json(): JSONObject = JSONObject().put("open", open).put("done", done)

    companion object {
        fun parse(value: Any?): RequestCounts? {
            val o = value as? JSONObject ?: return null
            return RequestCounts(o.count("open"), o.count("done"))
        }
    }
}

/** One page of the list. A request the SDK can't read is skipped, not the page. */
internal data class RequestsPage(val requests: List<FeatureRequest>, val counts: RequestCounts? = null, val next: String? = null) {
    companion object {
        fun parse(o: JSONObject): RequestsPage {
            val list = o.getJSONArray("requests")
            return RequestsPage(
                (0 until list.length()).mapNotNull { FeatureRequest.parse(list.opt(it)) },
                RequestCounts.parse(o.opt("counts")), o.string("next"),
            )
        }
    }
}

internal data class RequestDetail(val request: FeatureRequest, val comments: List<RequestComment>) {
    companion object {
        fun parse(o: JSONObject): RequestDetail {
            val request = FeatureRequest.parse(o.opt("request")) ?: throw org.json.JSONException("No request")
            val list = o.opt("comments") as? JSONArray
            return RequestDetail(request, if (list == null) emptyList() else (0 until list.length()).mapNotNull { RequestComment.parse(list.opt(it)) })
        }
    }
}

/** A request or a comment, for the calls that take either. */
internal sealed class RequestsTarget {
    data class Request(val id: String) : RequestsTarget()
    data class Comment(val id: String) : RequestsTarget()

    fun body(): JSONObject = when (this) {
        is Request -> JSONObject().put("requestId", id)
        is Comment -> JSONObject().put("commentId", id)
    }
}

internal object RequestsLimits {
    const val TITLE = 100
    const val BODY = 2000
    const val COMMENT = 1000
    const val PAGE = 25

    /** Existing requests offered while a new one is typed. */
    const val SIMILAR = 3
}

/** The words and numbers the screens build from the data. No Android classes, so plain tests cover them. */
internal object RequestsFormat {
    /**
     * What `POST /v1/requests` is sent. `anonymous` goes only when it is true, so a request posted
     * with the name is the same call an older SDK makes.
     */
    fun createBody(title: String, body: String, anonymous: Boolean): JSONObject =
        JSONObject().put("title", title).put("body", body).apply { if (anonymous) put("anonymous", true) }

    /** 351 as it is. From 1,000 up, [compact] shortens it ("1.2K") so the vote box stays one width. */
    fun count(n: Int, compact: (Int) -> String = ::plainCompact): String = if (n < 1000) n.toString() else compact(n)

    /** "1.2K", "15K", "3.4M": used when the phone can't format compact numbers itself. */
    fun plainCompact(n: Int): String {
        val (value, unit) = if (n >= 1_000_000) n / 1_000_000.0 to "M" else n / 1000.0 to "K"
        val tenths = Math.floor(value * 10).toLong()
        return if (tenths % 10 == 0L || value >= 100) "${tenths / 10}$unit" else "${tenths / 10}.${tenths % 10}$unit"
    }

    fun votes(n: Int, number: (Int) -> String = Int::toString): String =
        if (n == 1) L10n.text("votesOne") else L10n.text("votesMany", mapOf("n" to number(n)))

    fun comments(n: Int, number: (Int) -> String = Int::toString): String =
        if (n == 1) L10n.text("commentsOne") else L10n.text("commentsMany", mapOf("n" to number(n)))

    /** What TalkBack reads for a vote button: "Vote, 351 votes, voted". */
    fun voteLabel(votes: Int, voted: Boolean, number: (Int) -> String = Int::toString): String =
        (listOf(L10n.text("vote"), votes(votes, number)) + if (voted) listOf(L10n.text("voted").lowercase()) else emptyList()).joinToString(", ")

    /** "Open (74)", or just "Open" until the server has said how many. */
    fun tabTitle(tab: RequestsTab, counts: RequestCounts?, compact: (Int) -> String = ::plainCompact): String {
        val name = L10n.text(if (tab == RequestsTab.OPEN) "tabOpen" else "tabDone")
        return if (counts == null) name else L10n.text("tabCount", mapOf("name" to name, "n" to count(counts[tab], compact)))
    }

    /** An id as one path segment, whatever characters the server puts in it. */
    fun segment(id: String): String = java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")
}

// the list kept on disk

/**
 * The first page of each tab and sort, so the board opens with what it showed last time and still
 * shows it offline. Search results and later pages are never saved.
 */
internal data class RequestsCache(
    val lists: Map<String, List<FeatureRequest>> = emptyMap(),
    val counts: RequestCounts? = null,
    /** Whose board is saved: a hash of the app's user id ([mark]). Null for an install nobody is signed in to. */
    val owner: String? = null,
) {
    fun save(to: File?) {
        to ?: return
        val all = JSONObject()
        lists.forEach { (key, list) -> all.put(key, JSONArray(list.map { it.json() })) }
        val json = JSONObject().put("lists", all).putOpt("counts", counts?.json()).putOpt("owner", owner)
        // Written beside and moved over, so a crash mid-write never leaves half a file.
        runCatching {
            val part = File(to.parentFile, to.name + ".part")
            part.writeText(json.toString())
            if (!part.renameTo(to)) {
                to.writeText(json.toString())
                part.delete()
            }
        }
    }

    companion object {
        /**
         * The owner of a board loaded for a Firebase user, whose id the SDK never sees. Not a
         * SHA-256, so it matches no user id's [mark].
         */
        const val ANYONE = "anyone"

        /** A user id as it is kept in the file: its SHA-256, so the id itself is not on disk. */
        fun mark(userId: String): String =
            MessageDigest.getInstance("SHA-256").digest(userId.toByteArray()).joinToString("") { "%02x".format(it) }

        fun key(tab: RequestsTab, sort: RequestsSort) = "${tab.raw}|${sort.raw}"

        /** Beside the chat's own saved copies, in the app's cache folder. The app id can't leave the folder. */
        fun file(appId: String, folder: File?): File? {
            folder ?: return null
            val safe = appId.filter { it.isLetterOrDigit() || it == '_' }
            return File(folder, "hailbell-requests-$safe.json")
        }

        /** A missing or damaged file is an empty cache. */
        fun load(from: File?): RequestsCache = runCatching {
            val o = JSONObject(from!!.readText())
            val lists = LinkedHashMap<String, List<FeatureRequest>>()
            o.optJSONObject("lists")?.let { all ->
                for (key in all.keys()) {
                    val list = all.optJSONArray(key) ?: continue
                    lists[key] = (0 until list.length()).mapNotNull { FeatureRequest.parse(list.opt(it)) }
                }
            }
            RequestsCache(lists, RequestCounts.parse(o.opt("counts")), o.opt("owner") as? String)
        }.getOrDefault(RequestsCache())

        fun clear(file: File?) {
            file ?: return
            file.delete()
            File(file.parentFile, file.name + ".part").delete()
        }
    }
}
