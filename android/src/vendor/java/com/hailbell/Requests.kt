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
    /** "anonymous" or "first": how the server names users. The server applies it; kept for reference. */
    val names: String? = null,
    /**
     * The first name this person's requests would show, when the board shows names and they have
     * one. Null otherwise, and from a server that doesn't send it. While it is set, the new request
     * form offers to post without it. It is never saved on the phone: it comes with each session.
     */
    val postAs: String? = null,
) {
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
            return RequestsConfig(mode, label, o.opt("names") as? String, postAs)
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
    }
}

/**
 * The first name a new request would show for the person using the app, as far as the SDK knows.
 * It comes with each session and is never saved, so it is not known when the app starts, and not
 * known again when another person takes over, until their session answers. While it is not known
 * the new request form does not post: a request sent then could not carry "Post anonymously", and
 * would show the name of someone who chose to hide it.
 */
internal class PostingName {
    sealed interface State

    /** No session has answered for this person yet. */
    data object Unknown : State

    /** The server's answer: [name], or null when their requests show no name (nothing to hide). */
    data class Known(val name: String?) : State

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

    /** The newest session answered: [postAs] is `requests.postAs`, null when absent. */
    fun sessionAnswered(postAs: String?) { state.value = Known(postAs) }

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
) {
    /** "You", the team's name (the app's when the server sent none), the user's name, or "Anonymous". */
    fun displayName(appName: String): String = when {
        you -> L10n.text("you")
        name != null -> name
        team && appName.isNotEmpty() -> appName
        else -> L10n.text("anonymous")
    }

    fun json(): JSONObject = JSONObject().putOpt("name", name).put("team", team).put("you", you)

    companion object {
        fun parse(value: Any?): RequestAuthor {
            val o = value as? JSONObject ?: return RequestAuthor()
            return RequestAuthor(o.string("name")?.trim()?.takeIf { it.isNotEmpty() }, o.bool("team"), o.bool("you"))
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
