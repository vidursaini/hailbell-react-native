package com.hailbell

import org.json.JSONArray
import org.json.JSONObject

// The same shapes as the Swift SDK's Client.swift, parsed with org.json so the library needs no
// serialization plugin.

internal data class Session(
    val token: String,
    val conversationId: String,
    val unread: Int,
    val appName: String,
    val assistant: Assistant?,
    val appearance: Appearance?,
    val team: List<TeamMember>,
    val agentActiveAt: Double?,
    /** Set when customers may attach a video. Null on older servers or when attachments are off. */
    val videos: VideoLimits? = null,
    /** Set while the dashboard has Requests on for this app (see [RequestsConfig]). Null is chat only. */
    val requests: RequestsConfig? = null,
) {
    companion object {
        fun parse(o: JSONObject) = Session(
            token = o.getString("token"),
            conversationId = o.getString("conversationId"),
            unread = o.optInt("unread"),
            appName = o.optString("appName"),
            assistant = o.optJSONObject("assistant")?.let(Assistant::parse),
            appearance = o.optJSONObject("appearance")?.let(Appearance::parse),
            team = o.optJSONArray("team").objects().map(TeamMember::parse),
            agentActiveAt = o.optDoubleOrNull("agentActiveAt"),
            videos = o.optJSONObject("videos")?.let(VideoLimits::parse),
            // A field this SDK can't read (a mode added later, a wrong type) leaves the app chat only.
            requests = RequestsConfig.parse(o.opt("requests")),
        )
    }
}

/** How big and how long a video the server takes (`videos` in the session answer). */
internal data class VideoLimits(val maxBytes: Long, val maxSeconds: Double) {
    companion object {
        fun parse(o: JSONObject): VideoLimits? {
            val bytes = o.optDoubleOrNull("maxBytes")?.toLong() ?: return null
            val seconds = o.optDoubleOrNull("maxSeconds") ?: return null
            if (bytes <= 0 || seconds <= 0) return null
            return VideoLimits(bytes, seconds)
        }
    }
}

/** Set when an AI may answer before a person does, so the chat can say so. */
internal data class Assistant(val name: String, val provider: String) {
    fun json() = JSONObject().put("name", name).put("provider", provider)

    companion object {
        fun parse(o: JSONObject) = Assistant(o.optString("name"), o.optString("provider"))
    }
}

/** The chat design published from the dashboard. Anything unset falls back to the built-in look. */
internal data class Appearance(
    val title: String? = null,
    val subtitle: String? = null,
    val attachments: Boolean? = null,
    val welcomeTitle: String? = null,
    val welcomeText: String? = null,
    val placeholder: String? = null,
    val agentNames: Boolean? = null,
    val teamPhotos: Boolean? = null,
    /** "team" when every reply is signed with one team name and no personal photo, else "person". */
    val agentIdentity: String? = null,
    val avatarUrl: String? = null,
    /** Quick topics on an empty chat. Null means the built-in ones, an empty list turns them off. */
    val topics: List<String>? = null,
    /** "light" or "dark" when the dashboard fixed the look; anything else follows the app. */
    val scheme: String? = null,
    val light: Palette? = null,
    val dark: Palette? = null,
) {
    data class Palette(
        val accent: String?, val onAccent: String?, val background: String?, val incoming: String?, val incomingText: String?,
        /** The colour the background runs to, for a gradient. Only used when [background] is set too. */
        val backgroundEnd: String? = null,
        /** The gradient's direction as CSS writes it, 0 to 359. Null (unset, or not such a number) is 180: top to bottom. */
        val backgroundAngle: Int? = null,
    ) {
        fun json(): JSONObject = JSONObject().putOpt("accent", accent).putOpt("onAccent", onAccent)
            .putOpt("background", background).putOpt("incoming", incoming).putOpt("incomingText", incomingText)
            .putOpt("backgroundEnd", backgroundEnd).putOpt("backgroundAngle", backgroundAngle)

        companion object {
            fun parse(o: JSONObject) = Palette(
                o.optStringOrNull("accent"), o.optStringOrNull("onAccent"), o.optStringOrNull("background"),
                o.optStringOrNull("incoming"), o.optStringOrNull("incomingText"),
                o.optStringOrNull("backgroundEnd"), Look.angle(o.opt("backgroundAngle")),
            )
        }
    }

    fun json(): JSONObject = JSONObject().putOpt("title", title).putOpt("subtitle", subtitle).putOpt("attachments", attachments)
        .putOpt("welcomeTitle", welcomeTitle).putOpt("welcomeText", welcomeText).putOpt("placeholder", placeholder)
        .putOpt("agentNames", agentNames).putOpt("teamPhotos", teamPhotos).putOpt("agentIdentity", agentIdentity).putOpt("avatarUrl", avatarUrl)
        .putOpt("topics", topics?.let { JSONArray(it) }).putOpt("scheme", scheme).putOpt("light", light?.json()).putOpt("dark", dark?.json())

    companion object {
        fun parse(o: JSONObject) = Appearance(
            title = o.optStringOrNull("title"),
            subtitle = o.optStringOrNull("subtitle"),
            attachments = o.optBoolOrNull("attachments"),
            welcomeTitle = o.optStringOrNull("welcomeTitle"),
            welcomeText = o.optStringOrNull("welcomeText"),
            placeholder = o.optStringOrNull("placeholder"),
            agentNames = o.optBoolOrNull("agentNames"),
            teamPhotos = o.optBoolOrNull("teamPhotos"),
            agentIdentity = o.optStringOrNull("agentIdentity"),
            avatarUrl = o.optStringOrNull("avatarUrl"),
            topics = o.optJSONArray("topics")?.let { a -> (0 until a.length()).map { a.optString(it) } },
            scheme = o.optStringOrNull("scheme"),
            light = o.optJSONObject("light")?.let(Palette::parse),
            dark = o.optJSONObject("dark")?.let(Palette::parse),
        )
    }
}

/**
 * The person who answers, as customers see them in this app. `avatarUrl` is relative to the API's
 * base URL. `photo` is false when no personal photo may show in this app (replies signed as the team,
 * photos off, or the person chose no photo here), so a photo bundled in the app stays hidden too.
 * `profilePhoto` is true when `avatarUrl` is their Profile photo (no photo of its own for this app),
 * so a photo bundled in the app, of the same person, may stand in for it.
 */
internal data class TeamMember(val name: String, val avatarUrl: String?, val photo: Boolean? = null, val profilePhoto: Boolean? = null) {
    fun json(): JSONObject = JSONObject().put("name", name).putOpt("avatarUrl", avatarUrl).putOpt("photo", photo).putOpt("profilePhoto", profilePhoto)

    companion object {
        fun parse(o: JSONObject) = TeamMember(o.optString("name"), o.optStringOrNull("avatarUrl"), o.optBoolOrNull("photo"), o.optBoolOrNull("profilePhoto"))
    }
}

data class Message(
    val id: String,
    /** "user" | "agent" | "bot" (the AI) | "system" */
    val author: String,
    val authorName: String?,
    val body: String,
    val attachments: List<Attachment>,
    val clientId: String?,
    /** ms since 1970 */
    val createdAt: Double,
    val card: Card?,
    /** The photo of the teammate who wrote this reply, in this app. Relative to the API's base URL. */
    val authorAvatarUrl: String? = null,
    /** Set on a bug report sent from the report screen: the device details that came with it. */
    val report: BugReport? = null,
    /** Set when this message replies to another one: a snapshot of the quoted message. */
    val replyTo: ReplyTo? = null,
    /** Set on the reply time card (author "system"): when the customer can expect a reply. */
    val expect: Expect? = null,
    /** True when the team changed this reply after the customer had read it: the chat says "Edited". */
    val edited: Boolean = false,
    /** True when the team deleted this reply: the chat shows a marker in its place. */
    val deleted: Boolean = false,
) {
    /** The constructor before [edited] and [deleted] existed, kept so apps built against an older version still link. */
    @Deprecated("Use the constructor with edited and deleted", level = DeprecationLevel.HIDDEN)
    constructor(
        id: String, author: String, authorName: String?, body: String, attachments: List<Attachment>, clientId: String?,
        createdAt: Double, card: Card?, authorAvatarUrl: String?, report: BugReport?, replyTo: ReplyTo?, expect: Expect?,
    ) : this(id, author, authorName, body, attachments, clientId, createdAt, card, authorAvatarUrl, report, replyTo, expect, false, false)

    /** The constructor before [expect] existed, kept so apps built against an older version still link. */
    @Deprecated("Use the constructor with expect", level = DeprecationLevel.HIDDEN)
    constructor(
        id: String, author: String, authorName: String?, body: String, attachments: List<Attachment>, clientId: String?,
        createdAt: Double, card: Card?, authorAvatarUrl: String?, report: BugReport?, replyTo: ReplyTo?,
    ) : this(id, author, authorName, body, attachments, clientId, createdAt, card, authorAvatarUrl, report, replyTo, null)

    /** The constructor before [replyTo] existed, kept so apps built against an older version still link. */
    @Deprecated("Use the constructor with replyTo", level = DeprecationLevel.HIDDEN)
    constructor(
        id: String, author: String, authorName: String?, body: String, attachments: List<Attachment>, clientId: String?,
        createdAt: Double, card: Card?, authorAvatarUrl: String?, report: BugReport?,
    ) : this(id, author, authorName, body, attachments, clientId, createdAt, card, authorAvatarUrl, report, null, null)

    val isMine: Boolean get() = author == "user"

    /** True when this is a reply time card the SDK can draw; anything else shows as a plain bubble. */
    val showsExpectCard: Boolean get() = author == "system" && expect?.isKnown == true

    internal fun json(): JSONObject = JSONObject().put("id", id).put("author", author).putOpt("authorName", authorName)
        .put("body", body).put("attachments", JSONArray(attachments.map { it.json() })).putOpt("clientId", clientId)
        .put("createdAt", createdAt).putOpt("card", card?.json()).putOpt("authorAvatarUrl", authorAvatarUrl)
        .putOpt("report", report?.json()).putOpt("replyTo", replyTo?.json()).putOpt("expect", expect?.json())
        .put("edited", edited).put("deleted", deleted)

    internal companion object {
        fun parse(o: JSONObject) = Message(
            id = o.getString("id"),
            author = o.getString("author"),
            authorName = o.optStringOrNull("authorName"),
            body = o.optStringOrNull("body") ?: "", // empty for image-only messages
            attachments = o.optJSONArray("attachments").objects().map(Attachment::parse),
            clientId = o.optStringOrNull("clientId"),
            createdAt = o.getDouble("createdAt"),
            card = o.optJSONObject("card")?.let(Card::parse),
            authorAvatarUrl = o.optStringOrNull("authorAvatarUrl"),
            report = o.optJSONObject("report")?.let(BugReport::parse),
            replyTo = o.optJSONObject("replyTo")?.let(ReplyTo::parse),
            expect = Expect.parse(o.opt("expect")),
            edited = o.optBoolean("edited", false),
            deleted = o.optBoolean("deleted", false),
        )
    }
}

/**
 * The reply time card's details: when the AI handed the chat to the team while nobody was around.
 * `kind` is "back" (offline until [backAt], ms since 1970), "typical" (usually replies within [hours])
 * or "soon". [name] is who replies. [notify] offers a notification when they reply. [ownerZone] and
 * [ownerCountry] (an IANA zone and an ISO country) are set when the card may show their local time.
 */
data class Expect(
    val kind: String,
    val name: String,
    val backAt: Double? = null,
    val hours: Int? = null,
    val notify: Boolean = false,
    val ownerZone: String? = null,
    val ownerCountry: String? = null,
) {
    /** A kind this SDK knows, with the field it needs. Unknown kinds fall back to the message's text. */
    val isKnown: Boolean get() = when (kind) {
        "back" -> backAt != null
        "typical" -> hours != null
        "soon" -> true
        else -> false
    }

    internal fun json(): JSONObject = JSONObject().put("kind", kind).put("name", name).putOpt("backAt", backAt)
        .putOpt("hours", hours).put("notify", notify).putOpt("ownerZone", ownerZone).putOpt("ownerCountry", ownerCountry)

    internal companion object {
        /** Null when missing or malformed, so a bad `expect` never breaks the message. Accepts an object or its JSON text. */
        fun parse(value: Any?): Expect? {
            val o = when (value) {
                is JSONObject -> value
                is String -> runCatching { JSONObject(value) }.getOrNull()
                else -> null
            } ?: return null
            val kind = o.optStringOrNull("kind")?.takeIf(String::isNotEmpty) ?: return null
            return Expect(
                kind = kind,
                name = o.optStringOrNull("name") ?: "",
                backAt = o.optDoubleOrNull("backAt"),
                hours = o.optDoubleOrNull("hours")?.let { Math.round(it).toInt() },
                notify = o.optBoolean("notify", false),
                ownerZone = o.optStringOrNull("ownerZone")?.takeIf(String::isNotEmpty),
                ownerCountry = o.optStringOrNull("ownerCountry")?.takeIf(String::isNotEmpty),
            )
        }
    }
}

/**
 * The message another one replies to, as it was when the reply was sent. The quoted message itself may
 * not be loaded. `image` is true when it had images or videos (its `body` may then be empty), and
 * `video` is true when every file on it was a video, so a body-less quote reads "Video", not "Photo".
 */
data class ReplyTo(
    val id: String,
    /** "user" | "agent" | "bot" | "system" */
    val author: String,
    val authorName: String? = null,
    val body: String = "",
    val image: Boolean = false,
    val video: Boolean = false,
) {
    /** The shape before [video], kept so apps built against an older version still link. */
    @Deprecated("Use the constructor with video", level = DeprecationLevel.HIDDEN)
    constructor(id: String, author: String, authorName: String?, body: String, image: Boolean) : this(id, author, authorName, body, image, false)

    internal fun json(): JSONObject = JSONObject().put("id", id).put("author", author).putOpt("authorName", authorName)
        .put("body", body).putOpt("image", if (image) true else null).putOpt("video", if (video) true else null)

    internal companion object {
        /** Null when the snapshot has no id, so a malformed quote never breaks the message. */
        fun parse(o: JSONObject): ReplyTo? {
            val id = o.optStringOrNull("id")?.takeIf(String::isNotEmpty) ?: return null
            return ReplyTo(
                id = id,
                author = o.optStringOrNull("author") ?: "user",
                authorName = o.optStringOrNull("authorName")?.takeIf(String::isNotEmpty),
                body = o.optStringOrNull("body") ?: "",
                image = o.optBoolean("image", false),
                video = o.optBoolean("video", false),
            )
        }

        fun of(m: Message) = ReplyTo(
            m.id, m.author, m.authorName, m.body.take(200), m.attachments.isNotEmpty(),
            video = m.attachments.isNotEmpty() && m.attachments.all { it.isVideo },
        )
    }
}

/**
 * The details sent with a bug report. Every field is optional. `deviceName` is the readable name the
 * server found for `device` (for example "Pixel 7a"), when it knows it.
 */
data class BugReport(
    val appVersion: String? = null,
    val build: String? = null,
    val device: String? = null,
    val deviceName: String? = null,
    val os: String? = null,
    val locale: String? = null,
    val screens: List<String> = emptyList(),
) {
    internal fun json(): JSONObject = JSONObject().putOpt("appVersion", appVersion).putOpt("build", build)
        .putOpt("device", device).putOpt("deviceName", deviceName).putOpt("os", os).putOpt("locale", locale)
        .put("screens", JSONArray(screens))

    internal companion object {
        fun parse(o: JSONObject) = BugReport(
            appVersion = o.optStringOrNull("appVersion"),
            build = o.optStringOrNull("build"),
            device = o.optStringOrNull("device"),
            deviceName = o.optStringOrNull("deviceName"),
            os = o.optStringOrNull("os"),
            locale = o.optStringOrNull("locale"),
            screens = o.optJSONArray("screens")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) } } ?: emptyList(),
        )
    }
}

/**
 * An image or video in a message. `url` is relative to the API's base URL. A video ([isVideo]) has a
 * [duration] in seconds; once it is [expired] (removed after 30 days) its file is gone.
 */
data class Attachment(
    val id: String,
    val url: String,
    val width: Double?,
    val height: Double?,
    /** The MIME type, such as "image/jpeg" or "video/mp4". Null from older servers: an image. */
    val type: String?,
    val duration: Double?,
    val size: Double?,
    val expired: Boolean,
) {
    /** The shape before videos, kept so code built against it still compiles. */
    constructor(id: String, url: String, width: Double?, height: Double?) : this(id, url, width, height, null, null, null, false)

    val isVideo: Boolean get() = type?.startsWith("video/") == true

    internal fun json(): JSONObject = JSONObject().put("id", id).put("url", url).putOpt("width", width).putOpt("height", height)
        .putOpt("type", type).putOpt("duration", duration).putOpt("size", size).apply { if (expired) put("expired", true) }

    internal companion object {
        fun parse(o: JSONObject) = Attachment(
            o.getString("id"), o.optString("url"), o.optDoubleOrNull("width"), o.optDoubleOrNull("height"),
            o.optStringOrNull("type"), o.optDoubleOrNull("duration"), o.optDoubleOrNull("size"), o.optBoolOrNull("expired") ?: false,
        )
    }
}

/**
 * A message from you with a button: a review request (opens `url`), an offer (opens `placement`) or a
 * bug report request (opens the report screen).
 */
data class Card(
    /** "review" | "offer" | "report" */
    val type: String,
    val button: String,
    val url: String?,
    val placement: String?,
    /** "sent" | "dismissed" | "tapped" | "purchased" */
    val state: String,
) {
    /**
     * Cards open a paywall placement, an https link or the report screen; anything else shows as a
     * plain message.
     */
    val isShown: Boolean get() = type == "report" || placement != null || url?.startsWith("https://") == true

    internal fun json(): JSONObject = JSONObject().put("type", type).put("button", button).putOpt("url", url)
        .putOpt("placement", placement).put("state", state)

    internal companion object {
        fun parse(o: JSONObject) = Card(
            o.optString("type"), o.optString("button"), o.optStringOrNull("url"), o.optStringOrNull("placement"), o.optString("state", "sent"),
        )
    }
}

internal class ApiError(val status: Int, message: String) : Exception(message)

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONObject.optStringOrNull(key: String): String? = if (has(key) && !isNull(key)) optString(key) else null
internal fun JSONObject.optBoolOrNull(key: String): Boolean? = if (has(key) && !isNull(key)) optBoolean(key) else null
internal fun JSONObject.optDoubleOrNull(key: String): Double? =
    if (has(key) && !isNull(key)) optDouble(key).takeUnless { it.isNaN() } else null
