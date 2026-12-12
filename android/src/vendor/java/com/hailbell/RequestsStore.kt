package com.hailbell

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** The server calls the board makes. [ClientRequestsApi] is the real one; tests pass their own. */
internal interface RequestsApi {
    suspend fun requests(tab: RequestsTab, sort: RequestsSort, query: String, cursor: String?): RequestsPage
    suspend fun request(id: String): RequestDetail
    /** [anonymous]: this request shows no name, on a board that shows names. */
    suspend fun createRequest(title: String, body: String, anonymous: Boolean = false, consent: String? = null): FeatureRequest
    suspend fun vote(id: String, voted: Boolean): VoteAnswer
    suspend fun comment(requestId: String, body: String, parentId: String?, consent: String? = null): RequestComment
    suspend fun delete(target: RequestsTarget)
    suspend fun report(target: RequestsTarget)
    suspend fun hideAuthor(target: RequestsTarget)
}

/** What the server says after a vote: the request's count and whether my vote is on it. */
internal data class VoteAnswer(val votes: Int, val voted: Boolean)

internal class ClientRequestsApi(private val client: Client) : RequestsApi {
    override suspend fun requests(tab: RequestsTab, sort: RequestsSort, query: String, cursor: String?): RequestsPage {
        // URLEncoder writes "+" as %2B, which a server would otherwise read as a space.
        var search = "tab=${tab.raw}&sort=${sort.raw}"
        if (query.isNotEmpty()) search += "&q=" + URLEncoder.encode(query, "UTF-8")
        if (cursor != null) search += "&cursor=" + URLEncoder.encode(cursor, "UTF-8")
        return RequestsPage.parse(client.request("GET", "/v1/requests?$search"))
    }

    override suspend fun request(id: String): RequestDetail =
        RequestDetail.parse(client.request("GET", "/v1/requests/${RequestsFormat.segment(id)}"))

    override suspend fun createRequest(title: String, body: String, anonymous: Boolean, consent: String?): FeatureRequest {
        val out = client.request("POST", "/v1/requests", RequestsFormat.createBody(title, body, anonymous).putOpt("moderationConsent", consent))
        return FeatureRequest.parse(out.opt("request")) ?: throw org.json.JSONException("No request")
    }

    override suspend fun vote(id: String, voted: Boolean): VoteAnswer {
        val out = client.request("POST", "/v1/requests/${RequestsFormat.segment(id)}/vote", JSONObject().put("voted", voted))
        return VoteAnswer(maxOf(0, out.getInt("votes")), out.getBoolean("voted"))
    }

    override suspend fun comment(requestId: String, body: String, parentId: String?, consent: String?): RequestComment {
        val payload = JSONObject().put("body", body).putOpt("parentId", parentId).putOpt("moderationConsent", consent)
        val out = client.request("POST", "/v1/requests/${RequestsFormat.segment(requestId)}/comments", payload)
        return RequestComment.parse(out.opt("comment")) ?: throw org.json.JSONException("No comment")
    }

    override suspend fun delete(target: RequestsTarget) {
        when (target) {
            is RequestsTarget.Request -> client.request("DELETE", "/v1/requests/${RequestsFormat.segment(target.id)}")
            is RequestsTarget.Comment -> client.request("DELETE", "/v1/requests/comments/${RequestsFormat.segment(target.id)}")
        }
    }

    override suspend fun report(target: RequestsTarget) {
        client.request("POST", "/v1/requests/report", target.body())
    }

    override suspend fun hideAuthor(target: RequestsTarget) {
        client.request("POST", "/v1/requests/hide-author", target.body())
    }
}

/** One list on screen: a tab, a sort and what is typed in the search field. */
internal data class RequestsListKey(
    val tab: RequestsTab = RequestsTab.OPEN,
    val sort: RequestsSort = RequestsSort.VOTES,
    val query: String = "",
) {
    /** Only the plain lists are kept on disk. */
    val cacheKey: String? get() = if (query.isEmpty()) RequestsCache.key(tab, sort) else null
}

/**
 * Where the saved board is read and written: off the main thread, one job at a time, in the order
 * they were asked for.
 */
internal interface RequestsDisk {
    fun run(work: () -> Unit)

    /** Runs [work], then hands what it read to [then] on the thread the store lives on. */
    fun <T> read(work: () -> T, then: (T) -> Unit)

    /** Does the work where it is asked for. For tests, and a store with nothing on disk. */
    object Inline : RequestsDisk {
        override fun run(work: () -> Unit) = work()
        override fun <T> read(work: () -> T, then: (T) -> Unit) = then(work())
    }

    /** One background thread (it ends after a quiet half minute), and the main thread for answers. */
    class Background : RequestsDisk {
        private val thread = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { work ->
            Thread(work, "hailbell-requests-disk").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
        private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

        override fun run(work: () -> Unit) = thread.execute { runCatching(work) }

        override fun <T> read(work: () -> T, then: (T) -> Unit) = thread.execute {
            val value = runCatching(work).getOrNull() ?: return@execute
            main.post { then(value) }
        }
    }
}

/**
 * The board's data, shared by the list and every open request so a vote or a comment shows the same
 * everywhere. Requests live once, by id; lists hold ids. The same rules as the iOS SDK's
 * RequestsStore. Called on one thread (the main thread; [scope] runs its own work there too).
 *
 * Everything that changes the server (a new request, a comment, a vote, a delete, a report, hiding
 * a person) runs in [scope], not in the screen that asked: a screen that rotates or closes while
 * its call is out does not stop it, and the store records the answer either way.
 */
internal class RequestsStore(private val scope: CoroutineScope, private val disk: RequestsDisk = RequestsDisk.Inline) {
    data class ListState(
        val ids: List<String> = emptyList(),
        val next: String? = null,
        /** The server has answered for this list at least once (this launch). */
        val loaded: Boolean = false,
        val loading: Boolean = false,
        val loadingMore: Boolean = false,
        /** The next page failed to load: the list offers a retry instead of loading for good. */
        val moreFailed: Boolean = false,
        /** The last refresh failed: what shows is the saved copy, or nothing. */
        val failed: String? = null,
    )

    data class DetailState(
        val comments: List<RequestComment> = emptyList(),
        val loaded: Boolean = false,
        val loading: Boolean = false,
        val failed: String? = null,
        /** The server answered 404: it was deleted, or its author is hidden. */
        val gone: Boolean = false,
    )

    /** A short line over the screen: an action failed, or thanks for a report. */
    data class Notice(val id: Long, val text: String, val isError: Boolean = true)

    /** What the user was doing when a call failed, for the sentence that tells them. */
    enum class Action { CREATE, COMMENT, OTHER }

    /**
     * A comment or a new request the store is sending, or what became of it, until the screen has
     * seen that. Kept here so a screen that was rebuilt (a rotation) finds its send still out,
     * can't send it again, and clears its field when it lands.
     */
    data class Sending(
        val text: String, val phase: Phase = Phase.SENDING, val error: String? = null,
        /** The server said no (a limit, a blocked author, a bad title), as opposed to never being reached. */
        val refused: Boolean = false,
    ) {
        enum class Phase { SENDING, SENT, FAILED }

        val busy: Boolean get() = phase == Phase.SENDING
        val sent: Boolean get() = phase == Phase.SENT
    }

    val byId = MutableStateFlow<Map<String, FeatureRequest>>(emptyMap())
    val lists = MutableStateFlow<Map<RequestsListKey, ListState>>(emptyMap())
    val details = MutableStateFlow<Map<String, DetailState>>(emptyMap())
    val counts = MutableStateFlow<RequestCounts?>(null)
    val notice = MutableStateFlow<Notice?>(null)

    /** The comment on its way for each request, by the request's id. */
    val commentSends = MutableStateFlow<Map<String, Sending>>(emptyMap())

    /** The new request on its way. */
    val requestSend = MutableStateFlow<Sending?>(null)

    /** Requests the server said were merged into another, by their old id. */
    val merged = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Where the calls go. Null until `Hailbell.configure`. */
    var api: () -> RequestsApi? = { null }

    /** Asks for a session now, when a call found none yet. */
    var reconnect: () -> Unit = {}

    var cacheFile: File? = null
        private set
    private var cache = RequestsCache()

    /** False while the saved board is still being read from disk, after [attach]. */
    private var cacheReady = true

    /** `identify` named a user before the saved board was read: checked against it once it is. */
    private var ownerPending = false

    /** `identify` named a user, and the saved board was someone else's: it was emptied for them. */
    var ownerChanged: () -> Unit = {}

    /** Asked [owned] while the saved board was still being read. */
    private val ownerAsks = ArrayList<(Boolean) -> Unit>()

    /**
     * Whether the saved board is a signed-in person's, from this run or the app's last one.
     * Answered at once, or when the saved board has been read. Ask before [reset], which forgets it.
     */
    fun owned(answer: (Boolean) -> Unit) {
        if (cacheReady) answer(cache.owner != null) else ownerAsks += answer
    }

    /**
     * Goes up each time the saved board is deleted. A write notes it when it is asked for and does
     * nothing if it has moved by the time the disk thread gets to it, so the last person's board
     * can't land on disk after it was cleared.
     */
    @Volatile private var diskEpoch = 0

    /** The newest write asked for: an older one still waiting is skipped. */
    @Volatile private var lastSave = 0

    /** The last value the server confirmed for each request's vote, to go back to when a call fails. */
    private val confirmedVotes = HashMap<String, VoteAnswer>()

    /**
     * Requests with a vote call out. One at a time per request: taps made meanwhile change what is
     * shown, and the call that is out sends again when it returns if the server isn't there yet.
     */
    private val voting = HashSet<String>()

    /**
     * The newest load of each list, request and next page, by its turn. An answer for an older turn
     * is dropped: a newer load replaced it, or the screen that asked left and came back.
     */
    private val listLoads = HashMap<RequestsListKey, Int>()
    private val detailLoads = HashMap<String, Int>()
    private val moreLoads = HashMap<RequestsListKey, Int>()
    private var turns = 0

    /**
     * Goes up each time the board is emptied for another person. Every call notes it before it
     * waits for the server and drops the answer if it has moved: that answer was the last person's.
     */
    internal var generation = 0
        private set

    /**
     * Emptied, and the session for whoever is here now has not started: nothing is asked of the
     * server (the token is still the last person's) until [sessionStarted].
     */
    private var held = false

    /** That session failed to start, so a held screen shows the retry instead of loading for good. */
    private var sessionDown = false

    /**
     * Sessions asked for so far ([sessionStarting]), and how many there were when the board was last
     * emptied. Only a session asked for after that may lift the hold: an older one that answers
     * late carries the last person's token.
     */
    private var sessions = 0
    private var heldSince = 0

    /** Writes the server refused for want of a session, waiting to hear how the new one went. */
    private val sessionWaits = ArrayList<CompletableDeferred<Boolean>>()

    /** The lists and requests on screen, by the screen showing each, so they load again after [reset]. */
    private val watchedLists = HashMap<Any, RequestsListKey>()
    private val watchedDetails = HashMap<Any, String>()

    /**
     * Whose board this is, once `identify` said: [adoptedMark] is their mark ([RequestsCache.mark]),
     * null for an install nobody is signed in to. [adoptedAnyone] is an `identify` that can't say
     * who (a Firebase token): the board is emptied every time.
     */
    private var adopted = false
    private var adoptedMark: String? = null
    private var adoptedAnyone = false
    private var notices = 0L

    // setup

    /** Reads the saved board off the main thread; [load] shows it as soon as it is in. */
    fun attach(appId: String, cacheFolder: File?) {
        val file = RequestsCache.file(appId, cacheFolder)
        cacheFile = file
        cache = RequestsCache()
        if (file == null) return
        cacheReady = false
        // `identify` came before `configure`: check the saved board against that person once it is read.
        ownerPending = adopted
        val epoch = diskEpoch
        disk.read({ RequestsCache.load(file) }) { saved -> cacheRead(saved, epoch) }
    }

    private fun cacheRead(saved: RequestsCache, epoch: Int) {
        cacheReady = true
        // What was on the disk answers, even when the board was emptied while it was being read.
        ownerAsks.toList().also { ownerAsks.clear() }.forEach { it(saved.owner != null) }
        // Emptied while it was being read (a sign-out): what was read is the last person's.
        if (epoch == diskEpoch) {
            // Lists the server already answered for are newer than the saved ones.
            cache = saved.copy(lists = saved.lists + cache.lists, counts = cache.counts ?: saved.counts)
        }
        if (ownerPending) {
            ownerPending = false
            val before = generation
            settleOwner()
            // Emptied for another person with no `identify` behind it to start their session.
            if (generation != before) reconnect()
        }
        if (counts.value == null) counts.value = cache.counts
        // A list that was asked for before the saved copy was in: show it now.
        for ((key, state) in lists.value) {
            val rows = key.cacheKey?.let { cache.lists[it] } ?: continue
            if (state.ids.isNotEmpty() || state.loaded) continue
            byId.value = byId.value + rows.filter { it.id !in byId.value }.associateBy { it.id }
            setList(key, state.copy(ids = rows.map { it.id }))
        }
    }

    /** Writes the saved board, off the main thread. */
    private fun save() {
        val file = cacheFile ?: return
        val snapshot = cache
        val epoch = diskEpoch
        val turn = ++lastSave
        disk.run { if (epoch == diskEpoch && turn == lastSave) snapshot.save(file) }
    }

    /** Deletes the saved board. Writes asked for before this do nothing from here on. */
    private fun forget() {
        diskEpoch++
        val file = cacheFile ?: return
        disk.run { RequestsCache.clear(file) }
    }

    /**
     * Another person signed in or out, or the user's data was deleted: votes, "mine" and hidden
     * authors are theirs, so nothing of the last person's stays. Answers still on their way are
     * dropped, and nothing is asked again until the new session starts.
     */
    fun reset() {
        generation++
        held = true
        heldSince = sessions
        sessionDown = false
        forget()
        cache = RequestsCache()
        byId.value = emptyMap()
        // What is on screen stays asked for, empty, so sessionStarted() loads it again.
        lists.value = watchedLists.values.associateWith { ListState() }
        details.value = watchedDetails.values.associateWith { DetailState() }
        counts.value = null
        confirmedVotes.clear()
        voting.clear()
        listLoads.clear()
        detailLoads.clear()
        moreLoads.clear()
        merged.value = emptyMap()
        notice.value = null
        commentSends.value = emptyMap()
        requestSend.value = null
        answerSessionWaits(false)
    }

    /**
     * `identify` named the app's user (null: nobody). A saved board that belongs to someone else is
     * emptied as [reset] does, for an app that switches accounts without calling it. An install
     * nobody was signed in to keeps its board when its user signs in.
     */
    fun adopt(userId: String?) {
        adopted = true
        adoptedMark = userId?.let(RequestsCache::mark)
        adoptedAnyone = false
        // The saved board is still being read: checked against this person when it is in.
        if (cacheReady) settleOwner() else ownerPending = true
    }

    /**
     * `identify` with a Firebase token: the SDK can't tell whether this is the person the board was
     * loaded for, so it is treated as someone else. Emptied as [reset] does, and loaded again once
     * the session for that token starts.
     */
    fun adoptAnyone() {
        adopted = true
        adoptedMark = RequestsCache.ANYONE
        adoptedAnyone = true
        ownerPending = false
        settleOwner()
    }

    private fun settleOwner() {
        val had = cache.owner
        val another = had != null && had != adoptedMark
        if (adoptedAnyone || another) reset()
        // A Firebase token names nobody here: the session's answer tells one such user from the next.
        if (another && !adoptedAnyone) ownerChanged()
        if (cache.owner == adoptedMark) return
        cache = cache.copy(owner = adoptedMark)
        if (cache.lists.isNotEmpty()) save()
    }

    /**
     * A session is being asked for. The number goes back in [sessionStarted] or [sessionFailed], so
     * the store knows whether that session was asked for before or after the board was last emptied.
     */
    fun sessionStarting(): Int = ++sessions

    /**
     * A session started: load what a screen asked for before there was a token, or while the board
     * waited for this session after [reset]. A session asked for before the board was emptied is
     * the last person's, and changes nothing.
     */
    fun sessionStarted(session: Int = sessionStarting()) {
        if (held && session <= heldSince) return
        held = false
        sessionDown = false
        answerSessionWaits(true)
        for ((key, state) in lists.value) if (!state.loaded && !state.loading) scope.launch { load(key) }
        for ((id, state) in details.value) if (!state.loaded && !state.loading && !state.gone) scope.launch { loadDetail(id) }
    }

    /** The session could not start. Screens waiting for it after [reset] say so, with a retry. */
    fun sessionFailed(session: Int = sessionStarting()) {
        if (held && session <= heldSince) return
        answerSessionWaits(false)
        if (!held) return
        sessionDown = true
        val offline = L10n.text("requestsOffline")
        lists.value = lists.value.mapValues { (_, s) -> if (!s.loaded && s.failed == null) s.copy(failed = offline) else s }
        details.value = details.value.mapValues { (_, s) -> if (!s.loaded && !s.gone && s.failed == null) s.copy(failed = offline) else s }
    }

    // what is on screen

    /** A list screen shows [key]. [viewer] is that screen's own token; a new key replaces its last one. */
    fun watch(key: RequestsListKey, viewer: Any) {
        watchedLists[viewer] = key
        prune()
    }

    /** A request's screen shows [id]. */
    fun watchDetail(id: String, viewer: Any) { watchedDetails[viewer] = id }

    /** The screen left. */
    fun unwatch(viewer: Any) {
        watchedLists.remove(viewer)
        watchedDetails.remove(viewer)
    }

    // reading

    fun requests(key: RequestsListKey): List<FeatureRequest> = lists.value[key]?.ids.orEmpty().mapNotNull { byId.value[it] }

    fun state(key: RequestsListKey): ListState = lists.value[key] ?: ListState()

    fun detail(id: String): DetailState = details.value[resolved(id)] ?: DetailState()

    /** The request to show for this id: itself, or the one it was merged into. */
    fun resolved(id: String): String = merged.value[id] ?: id

    // lists

    /** Pull to refresh on the board: [load], and pictures that failed before get another try. */
    suspend fun refresh(key: RequestsListKey) {
        FailedPhotos.clear()
        load(key)
    }

    /** Pull to refresh on a request: [loadDetail], and pictures that failed before get another try. */
    suspend fun refreshDetail(id: String) {
        FailedPhotos.clear()
        loadDetail(id)
    }

    /** Shows the saved copy at once (the first time), then asks the server for the first page. */
    suspend fun load(key: RequestsListKey) {
        var state = lists.value[key] ?: ListState()
        if (held) {
            // Waiting for the new session; sessionStarted() loads it.
            setList(key, state.copy(failed = null))
            if (sessionDown) reconnect()
            return
        }
        val saved = key.cacheKey?.let { cache.lists[it] }
        if (state.ids.isEmpty() && !state.loaded && saved != null) {
            byId.value = byId.value + saved.filter { it.id !in byId.value }.associateBy { it.id }
            state = state.copy(ids = saved.map { it.id })
        }
        // A next page still on its way belongs to the list this load replaces.
        setList(key, state.copy(loading = true, loadingMore = false, moreFailed = false, failed = null))
        val turn = ++turns
        listLoads[key] = turn
        moreLoads.remove(key)
        val asked = generation
        try {
            val api = api() ?: throw ApiError(0, "")
            val page = api.requests(key.tab, key.sort, key.query, null)
            if (asked != generation || listLoads[key] != turn) return
            absorb(page.requests)
            setList(key, ListState(ids = page.requests.map { it.id }.distinct(), next = page.next, loaded = true))
            if (page.counts != null && key.query.isEmpty()) counts.value = page.counts
            key.cacheKey?.let { cacheKey ->
                cache = cache.copy(lists = cache.lists + (cacheKey to page.requests), counts = counts.value)
                save()
            }
        } catch (e: Exception) {
            if (asked != generation || listLoads[key] != turn) return
            var failed = (lists.value[key] ?: ListState()).copy(loading = false)
            // The screen moved to another tab or sort and dropped this load: not a failure.
            val dropped = isCancellation(e)
            if (!dropped) {
                if (needsSession(e)) reconnect()
                failed = failed.copy(failed = sentence(e))
            }
            setList(key, failed)
            if (dropped) currentCoroutineContext().ensureActive()
        }
    }

    /**
     * The next page, when the last row of this list comes on screen. A call replaces one that is
     * still out (its screen may be gone, with its answer never to be used), so the page is never
     * left waiting on a call nobody hears. A page that fails sets [ListState.moreFailed].
     */
    suspend fun loadMore(key: RequestsListKey) {
        if (held) return
        val state = lists.value[key] ?: return
        val cursor = state.next ?: return
        if (state.loading) return
        val api = api() ?: return
        setList(key, state.copy(loadingMore = true, moreFailed = false))
        val first = listLoads[key]
        val turn = ++turns
        moreLoads[key] = turn
        val asked = generation
        try {
            val page = api.requests(key.tab, key.sort, key.query, cursor)
            val now = lists.value[key]
            if (asked != generation || listLoads[key] != first || moreLoads[key] != turn || now == null) return
            absorb(page.requests)
            setList(key, now.copy(ids = (now.ids + page.requests.map { it.id }).distinct(), next = page.next, loadingMore = false))
        } catch (e: Exception) {
            val now = lists.value[key]
            if (asked != generation || listLoads[key] != first || moreLoads[key] != turn || now == null) return
            // The row scrolled away or the screen left: not a failure. It asks again when it is back.
            val dropped = isCancellation(e)
            setList(key, now.copy(loadingMore = false, moreFailed = !dropped))
            if (dropped) currentCoroutineContext().ensureActive() else notify(sentence(e))
        }
    }

    /** The retry under a list whose next page failed: the row loads it again. */
    fun retryMore(key: RequestsListKey) {
        val state = lists.value[key] ?: return
        if (state.moreFailed) setList(key, state.copy(moreFailed = false))
    }

    /** Up to three requests that match what is being typed as a new request's title. */
    suspend fun similar(title: String): List<FeatureRequest> {
        val q = title.trim()
        val asked = generation
        if (q.length < 3 || held) return emptyList()
        val api = api() ?: return emptyList()
        val page = try {
            api.requests(RequestsTab.OPEN, RequestsSort.VOTES, q, null)
        } catch (e: Exception) {
            if (isCancellation(e)) currentCoroutineContext().ensureActive()
            return emptyList()
        }
        if (asked != generation) return emptyList()
        absorb(page.requests)
        return page.requests.filter { !it.pending }.take(RequestsLimits.SIMILAR)
    }

    // one request

    /**
     * Loads a request and its comments. A call replaces one that is still out, as [load] does: a
     * screen that was left mid-load and opened again loads, instead of waiting on the dropped call.
     */
    suspend fun loadDetail(id: String) {
        val state = details.value[id] ?: DetailState()
        if (held) {
            // Waiting for the new session; sessionStarted() loads it.
            setDetail(id, state.copy(failed = null))
            if (sessionDown) reconnect()
            return
        }
        setDetail(id, state.copy(loading = true, failed = null))
        val turn = ++turns
        detailLoads[id] = turn
        val asked = generation
        try {
            val api = api() ?: throw ApiError(0, "")
            val out = api.request(id)
            if (asked != generation || detailLoads[id] != turn) return
            absorb(listOf(out.request))
            setDetail(out.request.id, DetailState(comments = out.comments, loaded = true))
            if (out.request.id != id) {
                // It was merged into another request: the server answers with that one. The screen
                // follows, and the old one leaves the lists.
                merged.value = merged.value + (id to out.request.id)
                details.value = details.value - id
                drop(id)
            }
        } catch (e: Exception) {
            if (asked != generation || detailLoads[id] != turn) return
            if ((e as? ApiError)?.status == 404) {
                setDetail(id, DetailState(loaded = true, gone = true))
                drop(id)
                return
            }
            var failed = (details.value[id] ?: DetailState()).copy(loading = false)
            // The screen was left before the answer came: not a failure.
            val dropped = isCancellation(e)
            if (!dropped) {
                if (needsSession(e)) reconnect()
                failed = failed.copy(failed = sentence(e))
            }
            setDetail(id, failed)
            if (dropped) currentCoroutineContext().ensureActive()
        }
    }

    // voting

    /**
     * One tap: the count changes at once and the call goes out behind it. If the call fails, the
     * button goes back to what the server last confirmed and a line says so.
     */
    fun toggleVote(id: String) {
        val current = byId.value[id] ?: return
        val api = if (held) null else api()
        if (api == null) {
            notify(L10n.text("requestsOffline"))
            return
        }
        if (id !in confirmedVotes) confirmedVotes[id] = VoteAnswer(current.votes, current.voted)
        put(current.togglingVote())
        // A call is already out for this request: when it returns it sends again if it needs to.
        if (!voting.add(id)) return
        scope.launch { sendVotes(id) }
    }

    /**
     * Brings the server to the vote that is shown, one call at a time, so two quick taps can't
     * arrive out of order and leave the server on the opposite of what the button says.
     */
    private suspend fun sendVotes(id: String) {
        val asked = generation
        var failure: Exception? = null
        var verify = false
        do {
            if (verify) {
                // The count is not this request's own plus my vote. Other people may have voted, or
                // it was merged and the count is the other request's: ask, and a merged row is
                // replaced by the one it went into instead of taking that count.
                verify = false
                loadDetail(id)
                if (asked != generation) return
            }
            while (failure == null) {
                val shown = byId.value[id] ?: break
                val known = confirmedVotes[id] ?: break
                if (shown.voted == known.voted) break
                try {
                    val answer = withSession { it.vote(id, shown.voted) }
                    if (asked != generation) return
                    val before = confirmedVotes[id] ?: known
                    val expected = maxOf(0, before.votes + if (answer.voted == before.voted) 0 else if (answer.voted) 1 else -1)
                    if (answer.votes != expected) verify = true
                    confirmedVotes[id] = answer
                } catch (e: Exception) {
                    if (asked != generation) return
                    failure = e
                }
            }
        } while (verify && failure == null)
        voting.remove(id)
        // The server's last word, whether the calls worked or one failed.
        val known = confirmedVotes.remove(id)
        val shown = byId.value[id]
        if (known != null && shown != null) {
            val r = shown.copy(votes = known.votes, voted = known.voted)
            put(r)
            rememberInCache(r)
        }
        failure?.let { notify(sentence(it, fallback = "voteFailed")) }
    }

    // writing

    /**
     * Runs a write in the store's own scope and waits for it. A caller that goes away (its screen
     * rotated or closed) stops waiting; the write goes on and the store records what came of it.
     */
    private suspend fun <T> write(work: suspend () -> T): T = scope.async { runCatching { work() } }.await().getOrThrow()

    /**
     * One call that changes the server. When the server says there is no session (401), it asks for
     * one, waits to hear how that went, and tries the call once more. The first try changed nothing
     * on the server, so the second can't repeat it.
     */
    private suspend fun <T> withSession(call: suspend (RequestsApi) -> T): T {
        val api = (if (held) null else api()) ?: throw ApiError(0, "")
        try {
            return call(api)
        } catch (e: Exception) {
            if (!needsSession(e)) throw e
            val asked = generation
            val wait = CompletableDeferred<Boolean>()
            sessionWaits += wait
            reconnect()
            val started = withTimeoutOrNull(SESSION_WAIT_MS) { wait.await() } == true
            sessionWaits -= wait
            if (!started || asked != generation || held) throw e
            return call(this.api() ?: throw e)
        }
    }

    private fun answerSessionWaits(started: Boolean) {
        val waits = sessionWaits.toList()
        sessionWaits.clear()
        waits.forEach { it.complete(started) }
    }

    /**
     * Sends a new request for the sheet: [requestSend] says how it goes. False, and nothing is
     * sent, while one is already on its way.
     */
    fun sendRequest(title: String, body: String, anonymous: Boolean = false, consent: String? = null): Boolean {
        if (requestSend.value?.busy == true) return false
        val text = title.take(RequestsLimits.TITLE)
        requestSend.value = Sending(text)
        val asked = generation
        scope.launch {
            val end = try {
                create(title, body, anonymous, consent)
                Sending(text, Sending.Phase.SENT)
            } catch (e: Exception) {
                Sending(text, Sending.Phase.FAILED, (e as? ApiError)?.message ?: L10n.text("requestsOffline"), refused = refused(e))
            }
            // Signed out meanwhile: reset() already forgot this send.
            if (asked == generation) requestSend.value = end
        }
        return true
    }

    /** The sheet saw how its send ended (or its error was dismissed). A send still out stays. */
    fun clearRequestSend() {
        if (requestSend.value?.busy == false) requestSend.value = null
    }

    /**
     * Sends a comment for a request's screen: [commentSends] says how it goes. False, and nothing
     * is sent, while that request already has one on its way.
     */
    fun sendComment(requestId: String, body: String, replyingTo: RequestComment?, consent: String? = null): Boolean {
        if (commentSends.value[requestId]?.busy == true) return false
        commentSends.value = commentSends.value + (requestId to Sending(body))
        val asked = generation
        scope.launch {
            val end = try {
                addComment(requestId, body, replyingTo, consent)
                Sending(body, Sending.Phase.SENT)
            } catch (e: Exception) {
                Sending(body, Sending.Phase.FAILED, (e as? ApiError)?.message ?: L10n.text("requestsOffline"))
            }
            if (asked == generation) commentSends.value = commentSends.value + (requestId to end)
        }
        return true
    }

    /** The request's screen saw how its comment ended (or its error was dismissed). */
    fun clearCommentSend(requestId: String) {
        if (commentSends.value[requestId]?.busy == false) commentSends.value = commentSends.value - requestId
    }

    /** Posts a new request and puts it at the top of the Open lists. Throws an [ApiError] whose message is the sentence to show. */
    suspend fun create(title: String, body: String, anonymous: Boolean = false, consent: String? = null): FeatureRequest = write {
        val asked = generation
        val made = try {
            withSession { it.createRequest(title.take(RequestsLimits.TITLE), body.take(RequestsLimits.BODY), anonymous, consent) }
        } catch (e: Exception) {
            throw ApiError((e as? ApiError)?.status ?: 0, sentence(e, Action.CREATE))
        }
        if (asked == generation) {
            put(made)
            val tab = if (made.status.isDone) RequestsTab.DONE else RequestsTab.OPEN
            lists.value = lists.value.mapValues { (key, state) ->
                if (key.tab == tab && key.query.isEmpty()) state.copy(ids = listOf(made.id) + (state.ids - made.id)) else state
            }
            // A request waiting for review is not on the public board yet, so it isn't counted.
            if (!made.pending) counts.value = counts.value?.adding(tab, 1)
        }
        made
    }

    /** Posts a comment. Answering a reply attaches to that reply's parent (one level only). */
    suspend fun addComment(requestId: String, body: String, replyingTo: RequestComment?, consent: String? = null): Unit = write {
        val asked = generation
        val made = try {
            withSession { it.comment(requestId, body.take(RequestsLimits.COMMENT), replyingTo?.parentForReply, consent) }
        } catch (e: Exception) {
            throw ApiError((e as? ApiError)?.status ?: 0, sentence(e, Action.COMMENT))
        }
        if (asked != generation) return@write
        val state = details.value[requestId] ?: DetailState(loaded = true)
        if (state.comments.none { it.id == made.id }) setDetail(requestId, state.copy(comments = state.comments + made))
        val r = byId.value[requestId]
        if (!made.pending && r != null) {
            val counted = r.copy(comments = r.comments + 1)
            put(counted)
            rememberInCache(counted)
        }
    }

    /** Deletes my own request or comment. True when it is gone. */
    suspend fun delete(target: RequestsTarget, requestId: String): Boolean = write {
        val asked = generation
        try {
            withSession { it.delete(target) }
            // A comment's replies stay, as the server keeps them.
            if (asked == generation) remove(target, requestId, withReplies = false)
            true
        } catch (e: Exception) {
            if (asked == generation) notify(sentence(e))
            false
        }
    }

    suspend fun report(target: RequestsTarget): Unit = write {
        val asked = generation
        try {
            withSession { it.report(target) }
            if (asked == generation) notify(L10n.text("reported"), isError = false)
        } catch (e: Exception) {
            if (asked == generation) notify(sentence(e))
        }
    }

    /**
     * Hides everything this person wrote, for this user. Their post leaves the screen at once; the
     * lists then reload, since the server drops their other posts too. True when it worked.
     */
    suspend fun hideAuthor(target: RequestsTarget, requestId: String): Boolean = write {
        val asked = generation
        try {
            withSession { it.hideAuthor(target) }
            if (asked == generation) {
                remove(target, requestId, withReplies = true)
                notify(L10n.text("hidden"), isError = false)
                for (key in lists.value.keys) scope.launch { load(key) }
                if (target is RequestsTarget.Comment) scope.launch { loadDetail(requestId) }
            }
            true
        } catch (e: Exception) {
            if (asked == generation) notify(sentence(e))
            false
        }
    }

    // internal

    /** A short line for the screen that is up, such as "This request is no longer available." */
    fun say(text: String) = notify(text)

    private fun notify(text: String, isError: Boolean = true) {
        notice.value = Notice(++notices, text, isError)
    }

    private fun setList(key: RequestsListKey, state: ListState) { lists.value = lists.value + (key to state) }

    private fun setDetail(id: String, state: DetailState) { details.value = details.value + (id to state) }

    private fun put(r: FeatureRequest) { byId.value = byId.value + (r.id to r) }

    /**
     * Takes a post off the screen. [withReplies] is for hiding a person: the replies under their
     * comment leave with it until the request loads again. A deleted comment's replies stay and move
     * to the top level, and the count drops by that one comment, as on the server.
     */
    private fun remove(target: RequestsTarget, requestId: String, withReplies: Boolean) {
        when (target) {
            is RequestsTarget.Request -> {
                val r = byId.value[target.id]
                if (r != null && !r.pending) counts.value = counts.value?.adding(if (r.status.isDone) RequestsTab.DONE else RequestsTab.OPEN, -1)
                drop(target.id)
                // Its own screen, if one is up (or comes back after a rotation), shows that it is gone.
                detailLoads.remove(target.id)
                setDetail(target.id, DetailState(loaded = true, gone = true))
            }
            is RequestsTarget.Comment -> {
                val state = details.value[requestId] ?: return
                val id = target.id
                val gone = state.comments.filter { it.id == id || (withReplies && it.parentId == id) }
                val goneIds = gone.map { it.id }.toSet()
                val left = state.comments.filter { it.id !in goneIds }.map { if (it.parentId == id) it.copy(parentId = null) else it }
                setDetail(requestId, state.copy(comments = left))
                val counted = gone.count { !it.pending }
                val r = byId.value[requestId]
                if (counted > 0 && r != null) {
                    val fewer = r.copy(comments = maxOf(0, r.comments - counted))
                    put(fewer)
                    rememberInCache(fewer)
                }
            }
        }
    }

    private fun drop(id: String) {
        lists.value = lists.value.mapValues { (_, state) -> if (id in state.ids) state.copy(ids = state.ids - id) else state }
        byId.value = byId.value - id
        if (cache.lists.values.any { saved -> saved.any { it.id == id } }) {
            cache = cache.copy(lists = cache.lists.mapValues { (_, saved) -> saved.filter { it.id != id } }, counts = counts.value)
            save()
        }
    }

    /**
     * Takes what the server just said about these requests, except a vote the user changed a moment
     * ago whose call is still out.
     */
    private fun absorb(fresh: List<FeatureRequest>) {
        if (fresh.isEmpty()) return
        val all = byId.value.toMutableMap()
        for (r in fresh) {
            val shown = all[r.id]
            if (r.id in confirmedVotes && shown != null) {
                confirmedVotes[r.id] = VoteAnswer(r.votes, r.voted)
                all[r.id] = r.copy(votes = shown.votes, voted = shown.voted)
            } else {
                all[r.id] = r
            }
        }
        byId.value = all
    }

    private fun rememberInCache(r: FeatureRequest) {
        if (cache.lists.values.none { saved -> saved.any { it.id == r.id && it != r } }) return
        cache = cache.copy(lists = cache.lists.mapValues { (_, saved) -> saved.map { if (it.id == r.id) r else it } })
        save()
    }

    /**
     * Searches that are on no screen any more are dropped, with the rows only they held: each
     * debounced query would otherwise stay for good and be fetched again by every reload of the
     * lists. The plain tab and sort lists stay. Called when a screen moves to another list, so a
     * board that is only covered by a request keeps its search until it shows another.
     */
    private fun prune() {
        val shown = watchedLists.values.toSet()
        val gone = lists.value.keys.filter { it.query.isNotEmpty() && it !in shown }
        if (gone.isEmpty()) return
        lists.value = lists.value - gone.toSet()
        for (key in gone) {
            listLoads.remove(key)
            moreLoads.remove(key)
        }
        val kept = lists.value.values.flatMapTo(HashSet()) { it.ids }
        kept += details.value.keys
        kept += watchedDetails.values
        kept += confirmedVotes.keys
        if (byId.value.keys.any { it !in kept }) byId.value = byId.value.filterKeys { it in kept }
    }

    companion object {
        /** How long a write waits for the session it asked for before it gives up. */
        private const val SESSION_WAIT_MS = 25_000L

        private fun needsSession(e: Exception) = (e as? ApiError)?.status == 401

        /** The server answered and said no: a 4xx other than "took too long" (408). */
        fun refused(e: Exception): Boolean = (e as? ApiError)?.status.let { it != null && it in 400..499 && it != 408 }

        /** The screen that asked went away (another tab or sort, or it closed) and dropped its call. */
        fun isCancellation(e: Exception): Boolean =
            e is CancellationException || (e is java.io.IOException && e.message == "Canceled")

        /**
         * What to tell the user, in their language. The server's own English sentence is never shown:
         * a refusal maps to one of ours by its status and what was being done, and anything else says
         * the server could not be reached (or [fallback]).
         */
        fun sentence(e: Exception, doing: Action = Action.OTHER, fallback: String = "requestsOffline"): String {
            val status = (e as? ApiError)?.status
            return when {
                status == 429 && doing == Action.CREATE -> L10n.text("limitRequests")
                status == 429 && doing == Action.COMMENT -> L10n.text("limitComments")
                status == 403 -> L10n.text("cantPost")
                status == 400 || status == 413 || status == 422 -> L10n.text("didntWork")
                else -> L10n.text(fallback)
            }
        }
    }
}
