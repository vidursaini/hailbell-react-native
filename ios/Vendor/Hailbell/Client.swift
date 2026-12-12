import Foundation
import Security

struct Session: Decodable {
    let token: String
    let conversationId: String
    let unread: Int
    let appName: String
    let assistant: Assistant?
    let appearance: Appearance?
    let team: [TeamMember]?
    let agentActiveAt: Double?
    /// Present when this chat takes videos (see `VideoLimits`).
    var videos: VideoLimits? = nil
    /// Present when the dashboard turned Requests on (see `RequestsConfig`). Nil is chat only.
    var requests: RequestsConfig? = nil

    private enum CodingKeys: String, CodingKey {
        case token, conversationId, unread, appName, assistant, appearance, team, agentActiveAt, videos, requests
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        token = try c.decode(String.self, forKey: .token)
        conversationId = try c.decode(String.self, forKey: .conversationId)
        unread = try c.decode(Int.self, forKey: .unread)
        appName = try c.decode(String.self, forKey: .appName)
        assistant = try c.decodeIfPresent(Assistant.self, forKey: .assistant)
        appearance = try c.decodeIfPresent(Appearance.self, forKey: .appearance)
        team = try c.decodeIfPresent([TeamMember].self, forKey: .team)
        agentActiveAt = try c.decodeIfPresent(Double.self, forKey: .agentActiveAt)
        // A malformed field means no video button, never a failed session.
        videos = (try? c.decodeIfPresent(VideoLimits.self, forKey: .videos)) ?? nil
        // Same for Requests: a field this SDK can't read (a mode added later) leaves the app chat only.
        requests = (try? c.decodeIfPresent(RequestsConfig.self, forKey: .requests)) ?? nil
    }
}

/// Set when an AI may answer before a person does, so the chat can say so (App Store guideline 5.1.2(i)).
struct Assistant: Codable, Equatable {
    let name: String
    let provider: String
}

/// A field added after the first release of its type. A value of the wrong kind reads as nothing,
/// where a plain optional would fail the whole session.
struct Lenient<Value: Codable & Equatable>: Codable, Equatable {
    var value: Value?

    init(_ value: Value?) { self.value = value }

    init(from decoder: Decoder) throws {
        value = try? decoder.singleValueContainer().decode(Value.self)
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        try c.encode(value)
    }
}

/// The chat design published from the dashboard. Anything unset falls back to the built-in look.
struct Appearance: Codable, Equatable {
    struct Palette: Codable, Equatable {
        let accent: String?
        let onAccent: String?
        let background: String?
        let incoming: String?
        let incomingText: String?
        /// "#rrggbb". With `background`, the screens are painted with a gradient between the two.
        var backgroundEnd: Lenient<String>? = nil
        /// The gradient's angle as CSS counts it, 0...359. 180 (top to bottom) when absent.
        var backgroundAngle: Lenient<Double>? = nil
    }

    /// "light" or "dark" when the dashboard fixed the look; "auto" or absent leaves it open.
    var scheme: Lenient<String>? = nil

    var title: String?
    var subtitle: String?
    var attachments: Bool?
    var welcomeTitle: String?
    var welcomeText: String?
    var placeholder: String?
    var agentNames: Bool?
    var teamPhotos: Bool?
    /// "team" when every reply is signed with one team name and no personal photo, else "person".
    var agentIdentity: String?
    var avatarUrl: String?
    /// Quick topics on an empty chat. Nil means the built-in ones, an empty list turns them off.
    var topics: [String]?
    var light: Palette?
    var dark: Palette?
}

/// The person who answers, as customers see them in this app. `avatarUrl` is relative to the API's
/// base URL. `photo` is false when no personal photo may show in this app (replies signed as the team,
/// photos off, or the person chose no photo here), so a photo bundled in the app stays hidden too.
/// `profilePhoto` is true when `avatarUrl` is their Profile photo (no photo of its own for this app),
/// so a photo bundled in the app, of the same person, may stand in for it.
struct TeamMember: Codable, Equatable {
    let name: String
    let avatarUrl: String?
    var photo: Bool? = nil
    var profilePhoto: Bool? = nil
}

public struct Message: Codable, Identifiable, Equatable {
    public let id: String
    public let author: String          // "user" | "agent" | "bot" (the AI) | "system"
    public let authorName: String?
    /// The photo of the teammate who wrote this reply, in this app. Relative to the API's base URL.
    public let authorAvatarUrl: String?
    public let body: String
    public let attachments: [Attachment]
    public let clientId: String?
    public let createdAt: Double       // ms since 1970
    public var card: Card?
    /// Set on a bug report the customer sent from the report screen: their app, device and last screens.
    public let report: ReportDetails?
    /// The message this one answers, as it was when the reply was sent. Nil on ordinary messages and
    /// on servers that predate replies.
    public let replyTo: ReplyTo?
    /// The reply time card's details on a "system" message: when the team is likely to reply. Nil on
    /// ordinary messages, on servers that predate the card, and when the SDK can't read it (the
    /// message then shows its `body` as a normal bubble).
    public let expect: Expect?
    /// True when the team changed this reply after the customer had read it: the chat says "Edited".
    /// Nil on ordinary messages and on servers that predate editing.
    public let edited: Bool?
    /// True when the team deleted this reply: the chat shows a marker in its place, and `body` and
    /// `attachments` no longer carry the message.
    public let deleted: Bool?

    var isMine: Bool { author == "user" }
    var isDeleted: Bool { deleted == true }
    var isEdited: Bool { edited == true && !isDeleted }

    /// The reply time card to draw instead of a bubble, when this message is one this SDK understands.
    var expectCard: Expect? {
        guard author == "system", let expect, expect.isShown else { return nil }
        return expect
    }
    var date: Date { Date(timeIntervalSince1970: createdAt / 1000) }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        author = try c.decode(String.self, forKey: .author)
        authorName = try c.decodeIfPresent(String.self, forKey: .authorName)
        authorAvatarUrl = try c.decodeIfPresent(String.self, forKey: .authorAvatarUrl)
        body = try c.decodeIfPresent(String.self, forKey: .body) ?? ""   // empty for image-only messages
        attachments = try c.decodeIfPresent([Attachment].self, forKey: .attachments) ?? []
        clientId = try c.decodeIfPresent(String.self, forKey: .clientId)
        createdAt = try c.decode(Double.self, forKey: .createdAt)
        card = try c.decodeIfPresent(Card.self, forKey: .card)
        report = try c.decodeIfPresent(ReportDetails.self, forKey: .report)
        // A quote the SDK can't read must not lose the message itself.
        replyTo = (try? c.decodeIfPresent(ReplyTo.self, forKey: .replyTo)) ?? nil
        // Same for the reply time card: a malformed one leaves the plain text.
        expect = (try? c.decodeIfPresent(Expect.self, forKey: .expect)) ?? nil
        edited = (try? c.decodeIfPresent(Bool.self, forKey: .edited)) ?? nil
        deleted = (try? c.decodeIfPresent(Bool.self, forKey: .deleted)) ?? nil
    }
}

/// When the customer can expect a reply, sent with the system message the server adds when the AI
/// hands a chat to a team that isn't around (worker/src/reply-time.js). `kind` is "back" (offline
/// until `backAt`), "typical" (usually replies within `hours`) or "soon".
public struct Expect: Codable, Equatable {
    public let kind: String
    /// Who replies, e.g. "Bello".
    public let name: String
    /// When the team is back, in ms since 1970 (kind "back").
    public let backAt: Double?
    /// The usual wait in hours (kind "typical").
    public let hours: Int?
    /// Whether to offer a notification when they reply.
    public let notify: Bool
    /// The owner's time zone and country, for "It's 2:22 AM for Bello in India." Both or neither.
    public let ownerZone: String?
    public let ownerCountry: String?

    init(kind: String, name: String, backAt: Double? = nil, hours: Int? = nil, notify: Bool = false,
         ownerZone: String? = nil, ownerCountry: String? = nil) {
        self.kind = kind
        self.name = name
        self.backAt = backAt
        self.hours = hours
        self.notify = notify
        self.ownerZone = ownerZone
        self.ownerCountry = ownerCountry
    }

    /// Lenient: only `kind` and `name` must be strings. A field of the wrong type is dropped rather
    /// than failing the whole card.
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        kind = try c.decode(String.self, forKey: .kind)
        name = try c.decode(String.self, forKey: .name)
        backAt = (try? c.decodeIfPresent(Double.self, forKey: .backAt)) ?? nil
        hours = ((try? c.decodeIfPresent(Double.self, forKey: .hours)) ?? nil).flatMap { $0.isFinite ? Int($0.rounded()) : nil }
        notify = ((try? c.decodeIfPresent(Bool.self, forKey: .notify)) ?? nil) ?? false
        ownerZone = (try? c.decodeIfPresent(String.self, forKey: .ownerZone)) ?? nil
        ownerCountry = (try? c.decodeIfPresent(String.self, forKey: .ownerCountry)) ?? nil
    }

    /// Whether this SDK can draw it: a known kind with the details that kind needs. Anything else
    /// (a kind added later, a missing time) shows as the plain bubble.
    var isShown: Bool {
        guard !name.trimmingCharacters(in: .whitespaces).isEmpty else { return false }
        switch kind {
        case "back": return backAt?.isFinite == true
        case "typical": return hours != nil
        case "soon": return true
        default: return false
        }
    }
}

/// A snapshot of the message a reply quotes: who wrote it and its first 200 characters. The quoted
/// message may not be loaded in the chat.
public struct ReplyTo: Codable, Equatable {
    public let id: String
    public let author: String          // "user" | "agent" | "bot" | "system"
    public let authorName: String?
    /// Empty when the quoted message was only images.
    public let body: String
    /// True when the quoted message had images (or videos, so older SDKs still show "Photo").
    public let image: Bool?
    /// True when every file on the quoted message was a video. Older servers leave it out.
    public let video: Bool?

    init(id: String, author: String, authorName: String?, body: String, image: Bool?, video: Bool? = nil) {
        self.id = id
        self.author = author
        self.authorName = authorName
        self.body = body
        self.image = image
        self.video = video
    }

    /// The quote a reply to `message` will carry, built on the device for the message on its way.
    init(_ message: Message) {
        let files = message.attachments
        self.init(id: message.id, author: message.author, authorName: message.authorName,
                  body: String(message.body.prefix(200)), image: files.isEmpty ? nil : true,
                  video: !files.isEmpty && files.allSatisfy(\.isVideo) ? true : nil)
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        author = try c.decodeIfPresent(String.self, forKey: .author) ?? "agent"
        authorName = try c.decodeIfPresent(String.self, forKey: .authorName)
        body = try c.decodeIfPresent(String.self, forKey: .body) ?? ""
        image = try c.decodeIfPresent(Bool.self, forKey: .image)
        video = try c.decodeIfPresent(Bool.self, forKey: .video)
    }

    /// One line of the quoted text, or nil when it was only images (see `image`).
    var snippet: String? {
        let line = body.split(whereSeparator: \.isNewline).joined(separator: " ").trimmingCharacters(in: .whitespaces)
        return line.isEmpty ? nil : line
    }

    var isVideo: Bool { snippet == nil && video == true }
    var isPhoto: Bool { snippet == nil && image == true && video != true }
}

/// What a bug report says about where it came from. Every field is optional, since the server may
/// leave any of them out.
public struct ReportDetails: Codable, Equatable {
    public let appVersion: String?
    public let build: String?
    /// The model code, e.g. "iPhone17,2".
    public let device: String?
    /// The model's name, e.g. "iPhone 16 Pro Max", when the server knows it.
    public let deviceName: String?
    public let os: String?
    public let locale: String?
    /// The last screens the customer saw, oldest first.
    public let screens: [String]?
}

/// An image or a video in a message. `url` is relative to the API's base URL. Every field after
/// `url` is optional, so older servers and messages still decode.
public struct Attachment: Codable, Equatable {
    public let id: String
    public let url: String
    public let width: Double?
    public let height: Double?
    /// "image/jpeg", "video/mp4"… Nil on servers that predate videos (those are always images).
    public let type: String?
    /// The video's length in seconds.
    public let duration: Double?
    /// The file's size in bytes.
    public let size: Double?
    /// True once the server removed the file (videos are kept 30 days). `url` then answers 410.
    public let expired: Bool?

    init(id: String, url: String, width: Double? = nil, height: Double? = nil, type: String? = nil,
         duration: Double? = nil, size: Double? = nil, expired: Bool? = nil) {
        self.id = id
        self.url = url
        self.width = width
        self.height = height
        self.type = type
        self.duration = duration
        self.size = size
        self.expired = expired
    }

    var isVideo: Bool { type?.lowercased().hasPrefix("video/") == true }
    var isExpired: Bool { expired == true }
}

/// A message from you with a button: a review request (opens `url`), an offer (opens `placement`) or
/// a bug report request (opens the report screen).
public struct Card: Codable, Equatable {
    public let type: String            // "review" | "offer" | "report"
    public let button: String
    public let url: String?
    public let placement: String?
    public var state: String           // "sent" | "dismissed" | "tapped" | "purchased"
}

struct APIError: LocalizedError {
    let status: Int
    let message: String
    var errorDescription: String? { message }
}

/// Not final: a test stands in for the server by overriding `request`.
class Client {
    let appId: String
    let baseURL: URL
    /// "native", "flutter" or "react-native" (`Hailbell.framework` when the SDK was configured).
    let framework: String
    var token: String?

    init(appId: String, baseURL: URL, framework: String = "native") {
        self.appId = appId
        self.baseURL = baseURL
        self.framework = framework
    }

    /// Sends what `sessionBody` built. The two are separate steps so that the caller can count a
    /// session as "with the server" only for this request, which times out, and not while
    /// `sessionBody` waits for the app's Firebase token closure, which may never return.
    func startSession(body: [String: Any]) async throws -> Session {
        // The caller stores session.token: only the newest of several overlapping sessions may.
        return try await request("POST", "/v1/session", body: body, authorized: false)
    }

    /// What a session sends. `profile` is the public profile the app set (`Hailbell.setProfile`):
    /// left out when there is nothing to say, so the server keeps what it has, and sent with both
    /// fields (text or null) when there is, so the server replaces both.
    func sessionBody(identity: Identity, profile: PublicProfile? = nil) async throws -> [String: Any] {
        var body: [String: Any] = ["appId": appId, "anonymousId": Self.installId, "metadata": deviceMetadata.merging(identity.metadata) { _, new in new }, "timeZone": TimeZone.current.identifier]
        if let v = identity.userId { body["userId"] = v }
        if let v = identity.name { body["name"] = v }
        if let v = identity.email { body["email"] = v }
        if let v = identity.identityToken { body["identityToken"] = v }
        // A fetch that fails (offline, Firebase busy) must not fall back to the anonymous chat: nothing
        // would sign them in again until the next launch, so the error fails the session and it is
        // retried with backoff. No token at all means they signed out: the install's anonymous chat.
        if let fetch = identity.firebaseIdToken, let v = try await fetch() { body["firebaseIdToken"] = v }
        if let profile { body["profile"] = profile.body }
        return body
    }

    struct Page: Decodable {
        let messages: [Message]
        let hasMore: Bool?
        let agentReadAt: Double?
        let agentDeliveredAt: Double?
    }

    /// With `after`, what arrived since then; otherwise the latest page, or the page before `before`.
    func messages(after: Double = 0, before: Double? = nil) async throws -> Page {
        if after > 0 { return try await request("GET", "/v1/messages?after=\(Int(after))") }
        return try await request("GET", before.map { "/v1/messages?before=\(Int($0))" } ?? "/v1/messages")
    }

    func deleteData() async throws {
        let _: Empty = try await request("DELETE", "/v1/me")
    }

    /// Posts a message. `report` turns it into a bug report (see `Hailbell.reportDetails`); the text may
    /// then be empty. `replyTo` is the id of the message it answers; older servers ignore it.
    func send(_ text: String, attachments: [String] = [], clientId: String, report: [String: Any]? = nil, replyTo: String? = nil) async throws -> Message {
        struct Out: Decodable { let message: Message }
        var body: [String: Any] = ["text": text, "attachments": attachments, "clientId": clientId]
        if let report { body["report"] = report }
        if let replyTo { body["replyTo"] = replyTo }
        let out: Out = try await request("POST", "/v1/messages", body: body)
        return out.message
    }

    /// Uploads one JPEG and returns its id, which a following `send` attaches.
    func upload(jpeg: Data, width: Int, height: Int) async throws -> String {
        guard let url = URL(string: "/v1/attachments", relativeTo: baseURL), let token else {
            throw APIError(status: 401, message: "Chat is still connecting")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.timeoutInterval = 60
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.setValue("image/jpeg", forHTTPHeaderField: "Content-Type")
        req.setValue("photo.jpg", forHTTPHeaderField: "X-Filename")
        req.setValue(String(width), forHTTPHeaderField: "X-Width")
        req.setValue(String(height), forHTTPHeaderField: "X-Height")
        let (data, response) = try await URLSession.shared.upload(for: req, from: jpeg)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status) else {
            let message = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["error"] as? String
            throw APIError(status: status, message: message ?? "Upload failed (\(status))")
        }
        struct Out: Decodable { let attachment: Attachment }
        return try JSONDecoder().decode(Out.self, from: data).attachment.id
    }

    /// Uploads one compressed MP4 from disk and returns its id. The server's error sentence (too
    /// long, too many today, videos off) comes back as the error's text.
    func upload(video: PreparedVideo) async throws -> String {
        guard let url = URL(string: "/v1/attachments", relativeTo: baseURL), let token else {
            throw APIError(status: 401, message: "Chat is still connecting")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.timeoutInterval = 180
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.setValue("video/mp4", forHTTPHeaderField: "Content-Type")
        req.setValue("video.mp4", forHTTPHeaderField: "X-Filename")
        req.setValue(String(video.width), forHTTPHeaderField: "X-Width")
        req.setValue(String(video.height), forHTTPHeaderField: "X-Height")
        req.setValue(String(format: "%.1f", locale: Locale(identifier: "en_US_POSIX"), video.duration), forHTTPHeaderField: "X-Duration")
        let (data, response) = try await URLSession.shared.upload(for: req, fromFile: video.url)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status) else {
            let message = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["error"] as? String
            throw APIError(status: status, message: message ?? "Upload failed (\(status))")
        }
        struct Out: Decodable { let attachment: Attachment }
        return try JSONDecoder().decode(Out.self, from: data).attachment.id
    }

    func cardAction(messageId: String, action: String) async throws {
        let _: Empty = try await request("POST", "/v1/cards/\(messageId)", body: ["action": action])
    }

    func reportPlacements(_ placements: [String]) async throws {
        let _: Empty = try await request("POST", "/v1/placements", body: ["placements": placements])
    }

    func markRead() async throws {
        let _: Empty = try await request("POST", "/v1/read", body: [:])
    }

    func track(_ name: String, properties: [String: String]) async throws {
        let _: Empty = try await request("POST", "/v1/events", body: ["name": name, "props": properties])
    }

    func registerPush(token push: String, sandbox: Bool) async throws {
        let _: Empty = try await request("POST", "/v1/push-token", body: ["token": push, "platform": "apns", "environment": sandbox ? "sandbox" : "production"])
    }

    func socketURL() -> URL? {
        guard let token, var parts = URLComponents(url: baseURL.appendingPathComponent("v1/socket"), resolvingAgainstBaseURL: false) else { return nil }
        parts.scheme = parts.scheme == "http" ? "ws" : "wss"
        parts.queryItems = [URLQueryItem(name: "token", value: token)]
        return parts.url
    }

    private struct Empty: Decodable {}

    func request<T: Decodable>(_ method: String, _ path: String, body: [String: Any]? = nil, authorized: Bool = true) async throws -> T {
        guard let url = URL(string: path, relativeTo: baseURL) else { throw APIError(status: 0, message: "Bad URL") }
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.timeoutInterval = 20
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if authorized {
            guard let token else { throw APIError(status: 401, message: "Chat is still connecting") }
            req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        }
        if let body { req.httpBody = try JSONSerialization.data(withJSONObject: body) }
        let (data, response) = try await URLSession.shared.data(for: req)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status) else {
            let message = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["error"] as? String
            throw APIError(status: status, message: message ?? "Request failed (\(status))")
        }
        return try JSONDecoder().decode(T.self, from: data)
    }

    private var deviceMetadata: [String: String] {
        let info = Bundle.main.infoDictionary ?? [:]
        return [
            "appVersion": "\(info["CFBundleShortVersionString"] ?? "?") (\(info["CFBundleVersion"] ?? "?"))",
            "os": "iOS \(ProcessInfo.processInfo.operatingSystemVersionString)",
            "locale": Locale.current.identifier,
            "device": HailbellPush.model,
            "hailbellSdk": Hailbell.sdkVersion,
            "hailbellFramework": framework,
        ]
    }

    /// A random id for this install, kept in the Keychain so the chat survives app reinstalls. Read once:
    /// a `static let` runs exactly once even when two sessions start at the same moment on a fresh
    /// install, which used to mint two ids and split the person into two contacts.
    static let installId: String = {
        let account = "hailbell.install-id"
        let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrAccount as String: account, kSecReturnData as String: true]
        var item: CFTypeRef?
        if SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess, let data = item as? Data, let id = String(data: data, encoding: .utf8) {
            return id
        }
        let id = UUID().uuidString + "-" + UUID().uuidString
        let add: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword, kSecAttrAccount as String: account,
            kSecValueData as String: Data(id.utf8), kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        SecItemAdd(add as CFDictionary, nil)
        return id
    }()
}
