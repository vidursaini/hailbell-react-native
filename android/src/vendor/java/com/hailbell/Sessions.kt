package com.hailbell

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/**
 * Who the app says is using it, the public profile it gave for them, and the sessions that tell
 * the server both. `Hailbell` calls it on the main thread; [host] is the network and the screens,
 * null until `configure`, so the rules here run in a unit test with a stand-in for both.
 *
 * Three rules live here:
 *  - Only the newest session may win. `configure`, `setMetadata`, `identify` and `setProfile` each
 *    start one, often in the same instant, and an older one that answers late is dropped.
 *  - A profile belongs to the person it was set for, who is saved with it ([ProfileOwner]). When
 *    another person takes over ([reset], [deleted], [identified] as someone else, in this run or
 *    the first `identify` of a later one) it is forgotten on the phone and nothing is sent about
 *    it: the next sessions carry no `profile` until the app calls `setProfile` again. Only
 *    `setProfile(null, null)` tells the server to clear one. Two Firebase users (or two identity
 *    tokens the phone can't read) look the same from here, so one replacing the other without
 *    `reset()` keeps the profile until the app calls `setProfile`. The chat the server answers
 *    with is no help: one person's can change (a signed-out chat merged into the account, a
 *    contact deleted in the dashboard and made again).
 *  - A session with a new profile waits for older requests still out with another one
 *    ([ProfileFlights]), for a bounded time, so the server ends up with the newest.
 */
internal class Sessions(private val host: () -> Host?) {
    interface Host {
        /** A session was asked for. Returns the board's number for it (`RequestsStore.sessionStarting`). */
        fun asked(): Int

        /** `POST /v1/session`. [idToken] is the Firebase ID token fetched for it, if the app uses one. */
        suspend fun start(identity: Identity, profile: PublicProfile?, idToken: String?): Session

        /** The newest session started: the chat, the board and the rest take it. */
        fun started(session: Session, identity: Identity, board: Int)

        /** The newest session failed. */
        fun failed(error: Exception, board: Int)

        /** The newest session has answered, either way, and [settled] is true again. */
        fun answered()

        /** After a session that started: what rides on it (the push token, the paywall placements). */
        suspend fun served()
    }

    var identity = Identity()
        private set

    /** The public name and picture the app gave with `setProfile`, as this phone remembers them. */
    val profile = ProfileMemory()

    /** The name a new request would show, once a session has answered for the person using the app. */
    val postingName = PostingName()

    /** Keeps an older session from putting a previous profile back on the server. */
    private val flights = ProfileFlights()

    private var generation = 0

    /** The newest session that has answered (it started, or it failed). */
    private var answeredGeneration = 0

    /** A session was asked for, and no session is on its way: the newest one has answered. */
    val settled: Boolean get() = answeredGeneration != 0 && answeredGeneration == generation

    /** Goes up each time the newest session answers, for whoever waits on one. */
    val answers = MutableStateFlow(0)

    // who is using the app

    /** `identify(userId, …)`. */
    fun identified(userId: String?, name: String?, email: String?, identityToken: String?) {
        val was = identity
        identity = was.copy(userId = userId, name = name, email = email, identityToken = identityToken, firebaseIdToken = null)
        // The same user again (an app that identifies at every start or resume) keeps their name.
        postingName.identityChanged(was, identity)
        profileIdentified()
    }

    /** `identify` with a Firebase token. */
    fun identifiedWithFirebase(name: String?, email: String?, firebaseIdToken: suspend () -> String?) {
        val was = identity
        identity = was.copy(userId = null, identityToken = null, name = name, email = email, firebaseIdToken = firebaseIdToken)
        // Only the server learns who the token is for: the name waits for the session's answer.
        postingName.forget()
        profileIdentified()
    }

    /**
     * `configure`: the profile saved at the last launch, with who it was set for. An `identify`
     * that came before this call is judged against it here.
     */
    fun attachProfile(load: () -> String?, save: (String?) -> Unit) {
        if (profile.attach(load, save, ProfileOwner.of(identity))) postingName.forget()
    }

    fun addMetadata(metadata: Map<String, String>) {
        identity = identity.copy(metadata = identity.metadata + metadata)
    }

    /** `reset()`: whoever comes next is not the person who was here, signed in or not. */
    fun reset() {
        val was = identity
        identity = Identity()
        // Nobody was signed in and nobody is: their name (none) stands, unless a public name went with them.
        postingName.identityChanged(was, identity)
        forgetProfile()
    }

    /** `deleteData()`: forget who they were too, or the next session signs the same person straight back in. */
    fun deleted() {
        identity = Identity(metadata = identity.metadata)
        postingName.forget()
        profile.forget()
    }

    /**
     * `setProfile`. False when there is no session to start for it: [next] is what the phone holds
     * already, or it waits for `identify` ([ProfileMemory.set]). Otherwise the name their next
     * request would show changes with it, so Post waits for the session's answer.
     */
    fun setProfile(next: PublicProfile): Boolean {
        if (!profile.set(next, ProfileOwner.of(identity))) return false
        postingName.forget()
        return true
    }

    /** The last person's public name and picture go with them, and so does the name the form remembered. */
    private fun forgetProfile() {
        if (profile.forget()) postingName.forget()
    }

    /**
     * The app named who is here. The profile stays when that is its owner, or someone who was not
     * signed in until now; another named person's is forgotten before any session is built. The
     * owner is read from the saved copy, so this holds for the first `identify` after a launch.
     */
    private fun profileIdentified() {
        if (profile.identified(ProfileOwner.of(identity))) postingName.forget()
    }

    // the session

    /**
     * Asks the server for a session for whoever [identity] is now. Every call that changed who
     * that is, or their profile, is followed by this one, which is also what makes an older
     * session's late answer count for nothing.
     */
    suspend fun refresh() {
        val host = host() ?: return
        val mine = ++generation
        // The board notes which session this is: one asked for before it was emptied for another
        // person can't lift its hold, whatever order the answers come in.
        val board = host.asked()
        try {
            val who = identity
            // The app's own function, which may take any time or never return. Nothing waits on it:
            // it runs before this session is noted as out, and a session that a newer one overtook
            // meanwhile is not sent at all. A fetch that fails (offline, Firebase busy) must not fall
            // back to the anonymous chat: nothing would sign them in again until the next launch, so
            // the error fails the session and it is retried with backoff. No token at all means they
            // signed out: the install's anonymous chat.
            val idToken = who.firebaseIdToken?.let { fetch ->
                try { fetch() } catch (e: Exception) { throw java.io.IOException("Firebase ID token fetch failed", e) }
            }
            if (mine != generation) return
            // Only the profile's owner is sent it: not the anonymous session before `identify`.
            val now = ProfileOwner.of(who)
            // A request still out with another profile is answered first, so the server keeps the newest.
            flights.clearFor(profile.forSession(now))
            // A newer session was asked for while this one waited: that one goes instead.
            if (mine != generation) return
            val sent = profile.forSession(now)
            val session = flights.carry(sent) { host.start(who, sent, idToken) }
            if (mine != generation) return
            // A cleared profile has now been said; later sessions leave the field out.
            profile.sent(sent)
            // The network answered, so a picture that failed before gets another try.
            FailedPhotos.clear()
            // The name this person's requests show (or that they show none), known from here on.
            postingName.sessionAnswered(session.requests?.postAs, session.requests?.postAsPhoto)
            host.started(session, who, board)
            answered(mine, host)
            host.served()
        } catch (e: Exception) {
            if (mine != generation) return
            host.failed(e, board)
            // A waiting tap goes on with the saved copy of the board's setting.
            answered(mine, host)
        }
    }

    private fun answered(mine: Int, host: Host) {
        answeredGeneration = mine
        answers.value++
        host.answered()
    }

    companion object {
        /** True when [now] replaces a person who was identified with someone else ([ProfileOwner.another]). */
        fun switched(was: Identity, now: Identity): Boolean = ProfileOwner.another(ProfileOwner.of(was), ProfileOwner.of(now))

        /** The user an identity names: its `userId`, or the `sub` of its identity token (what the server goes by). */
        fun person(identity: Identity): String? = identity.userId ?: identity.identityToken?.let(::subject)

        /** The `sub` claim of a JWT, unverified: only used to tell two tokens' users apart. */
        fun subject(jwt: String): String? {
            val payload = jwt.split('.').getOrNull(1) ?: return null
            val json = base64Url(payload) ?: return null
            return runCatching { JSONObject(json).opt("sub") as? String }.getOrNull()?.takeIf { it.isNotEmpty() }
        }

        // java.util.Base64 needs Android 8, and android.util.Base64 isn't there in unit tests.
        private fun base64Url(text: String): String? {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
            val bytes = java.io.ByteArrayOutputStream()
            var bits = 0
            var count = 0
            for (c in text) {
                if (c == '=') break
                val v = alphabet.indexOf(if (c == '+') '-' else if (c == '/') '_' else c)
                if (v == -1) return null
                bits = (bits shl 6) or v
                count += 6
                if (count >= 8) {
                    count -= 8
                    bytes.write((bits shr count) and 0xff)
                }
            }
            return bytes.toString("UTF-8")
        }
    }
}
