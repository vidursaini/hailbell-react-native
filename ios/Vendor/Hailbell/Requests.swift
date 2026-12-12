import CryptoKit
import Foundation

// Requests: a public board where an app's users post feature requests, vote and comment, and the
// team answers. This file holds the data and the pure rules; the screens are in Requests*View.swift.

/// A screen `Hailbell.shared.open(_:)` can open directly.
public enum HailbellSurface: Equatable {
    /// The public board of feature requests.
    case requests
    /// The private chat with the team.
    case chat
}

/// How `Hailbell.shared.open()` puts its screen up.
public enum HailbellPresentation: Equatable {
    /// The chat alone opens as a page sheet. With Requests on, the screen covers the app and has a
    /// close button, since it has screens of its own to move between.
    case automatic
    /// Always a page sheet.
    case sheet
    /// Always full screen.
    case fullScreen
}

/// What the dashboard chose for Requests, from the `requests` field of the session. Nil means the
/// app is chat only.
struct RequestsConfig: Codable, Equatable {
    struct Moderation: Decodable, Equatable {
        let provider: String
        let revision: String
    }

    // Session only. Never restore a recipient from the cached board.
    var moderation: Moderation?

    enum Mode: String, Codable {
        /// `open()` shows the board; a button opens the chat.
        case requestsFirst = "requests_first"
        /// `open()` shows the chat; a button in its header opens the board.
        case chatFirst = "chat_first"
        /// The board alone. No chat button anywhere.
        case requests
    }

    let mode: Mode
    /// The owner's word for "Requests", used in titles and the search field.
    let label: String?
    /// "anonymous", "first" or "profile" (the dashboard's "Names and pictures from your app": the
    /// public name and picture the app set, see `Hailbell.setProfile`): how the server names users. The server applies it; kept for
    /// reference, so a value added later reads like any other.
    let names: String?
    /// The name a request from this person would show, on a board that shows names: their first
    /// name, or their public name. Nil when the board is anonymous, the person has no name, or the
    /// server predates the choice: the new request form then has no "Post anonymously" switch.
    var postAs: String?
    /// The picture that request would show beside the name (an https address), or nil for none.
    var postAsPhoto: String?

    init(mode: Mode, label: String? = nil, names: String? = nil, postAs: String? = nil, postAsPhoto: String? = nil) {
        self.mode = mode
        self.label = label
        self.names = names
        self.postAs = postAs
        self.postAsPhoto = postAsPhoto
    }

    private enum CodingKeys: String, CodingKey { case mode, label, names, postAs, postAsPhoto, moderation }

    /// Only `mode` must be one this SDK knows. Anything else wrong with the field is dropped.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        mode = try c.decode(Mode.self, forKey: .mode)
        if let offer = try? c.decode(Moderation.self, forKey: .moderation),
           !offer.provider.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
           !offer.revision.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            moderation = offer
        }
        let raw = ((try? c.decodeIfPresent(String.self, forKey: .label)) ?? nil)?.trimmingCharacters(in: .whitespacesAndNewlines)
        label = raw?.isEmpty == false ? raw : nil
        names = (try? c.decodeIfPresent(String.self, forKey: .names)) ?? nil
        let name = ((try? c.decodeIfPresent(String.self, forKey: .postAs)) ?? nil)?.trimmingCharacters(in: .whitespacesAndNewlines)
        postAs = name?.isEmpty == false ? name : nil
        // A picture goes with a name: without one there is no "Shown as" line to put it on.
        postAsPhoto = postAs == nil ? nil : PublicPhoto.https((try? c.decodeIfPresent(String.self, forKey: .postAsPhoto)) ?? nil)
    }

    /// The copy kept on the phone leaves the name and picture out: they are the person's, and the
    /// next launch may be someone else's. The session says them again each time.
    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(mode, forKey: .mode)
        try c.encodeIfPresent(label, forKey: .label)
        try c.encodeIfPresent(names, forKey: .names)
    }

    /// The same board for whoever comes next: their name is not known until their session answers.
    var withoutName: RequestsConfig {
        var copy = self
        copy.postAs = nil
        copy.postAsPhoto = nil
        return copy
    }

    var hasChat: Bool { mode != .requests }

    /// The board's title: the owner's label, or "Requests" in the user's language.
    var title: String { Self.title(label) }

    static func title(_ label: String?) -> String { label ?? L10n.text("requests") }

    static func searchPrompt(_ label: String?) -> String {
        label.map { L10n.text("searchLabel", ["label": $0]) } ?? L10n.text("searchRequests")
    }

    // MARK: the copy kept on the phone

    /// The last value the server sent for this app, so `open()` knows the first screen before the
    /// network answers. Nothing saved means chat only.
    static func saved(appId: String, in defaults: UserDefaults = .standard) -> RequestsConfig? {
        guard let data = defaults.data(forKey: key(appId)) else { return nil }
        return try? JSONDecoder().decode(RequestsConfig.self, from: data)
    }

    static func save(_ config: RequestsConfig?, appId: String, in defaults: UserDefaults = .standard) {
        guard let config, let data = try? JSONEncoder().encode(config) else {
            defaults.removeObject(forKey: key(appId))
            return
        }
        defaults.set(data, forKey: key(appId))
    }

    static func key(_ appId: String) -> String { "hailbell.requests.\(appId)" }
}

/// Which screen an `open` call shows, decided once when it is called. A screen that is already up
/// keeps the plan it opened with: a new answer from the server applies the next time.
struct RequestsLaunch: Equatable {
    enum Root: Equatable { case chat, board }

    /// False for a chat-only app: the chat opens exactly as it did before Requests existed.
    let board: Bool
    let root: Root
    /// The chat's header gets a button to the board (the chat is the first screen).
    let requestsButton: Bool
    /// The board gets a floating button to the chat (the board is the first screen).
    let chatButton: Bool
    /// A request to show on top of the board straight away.
    let requestId: String?
    let label: String?

    /// - Parameters:
    ///   - config: what the server last said, or the saved copy. Nil is chat only.
    ///   - surface: the screen the app asked for, or nil to follow the dashboard's mode.
    ///   - requestId: one request to open. Ignored by a chat-only app.
    static func resolve(config: RequestsConfig?, surface: HailbellSurface? = nil, requestId: String? = nil) -> RequestsLaunch {
        guard let config else {
            return RequestsLaunch(board: false, root: .chat, requestsButton: false, chatButton: false, requestId: nil, label: nil)
        }
        let root: Root
        if !config.hasChat || requestId != nil {
            root = .board
        } else if let surface {
            root = surface == .chat ? .chat : .board
        } else {
            root = config.mode == .chatFirst ? .chat : .board
        }
        return RequestsLaunch(board: true, root: root, requestsButton: root == .chat,
                              chatButton: root == .board && config.hasChat, requestId: requestId, label: config.label)
    }

    /// Full screen or a page sheet, for this plan and the app's `Hailbell.presentation`.
    func fullScreen(_ presentation: HailbellPresentation) -> Bool {
        switch presentation {
        case .automatic: return board
        case .sheet: return false
        case .fullScreen: return true
        }
    }
}

// MARK: - what the server sends

enum RequestStatus: String, Codable, CaseIterable {
    case inReview = "in_review"
    case planned
    case inProgress = "in_progress"
    case completed
    case notPlanned = "not_planned"

    /// A status added later reads as "In review" rather than failing the request.
    init(lenient raw: String?) {
        self = raw.flatMap(RequestStatus.init(rawValue:)) ?? .inReview
    }

    /// The Done tab holds these; the Open tab the rest.
    var isDone: Bool { self == .completed || self == .notPlanned }

    var labelKey: String {
        switch self {
        case .inReview: return "statusInReview"
        case .planned: return "statusPlanned"
        case .inProgress: return "statusInProgress"
        case .completed: return "statusCompleted"
        case .notPlanned: return "statusNotPlanned"
        }
    }
}

/// Who wrote a request or a comment. The server never sends more about a user than this.
struct RequestAuthor: Codable, Equatable {
    /// Nil shows "Anonymous".
    var name: String?
    /// Their public picture (an https address), on a board whose Names setting is "Names and
    /// pictures from your app". Nil for none, and always for an anonymous post.
    var photoUrl: String?
    var team: Bool
    var you: Bool

    init(name: String? = nil, photoUrl: String? = nil, team: Bool = false, you: Bool = false) {
        self.name = name
        self.photoUrl = photoUrl
        self.team = team
        self.you = you
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let raw = ((try? c.decodeIfPresent(String.self, forKey: .name)) ?? nil)?.trimmingCharacters(in: .whitespacesAndNewlines)
        name = raw?.isEmpty == false ? raw : nil
        // Absent, null, the wrong kind or not https: no picture, and the post still reads.
        photoUrl = PublicPhoto.https((try? c.decodeIfPresent(String.self, forKey: .photoUrl)) ?? nil)
        team = ((try? c.decodeIfPresent(Bool.self, forKey: .team)) ?? nil) ?? false
        you = ((try? c.decodeIfPresent(Bool.self, forKey: .you)) ?? nil) ?? false
    }

    /// "You", the team's name (the app's when the server sent none), the user's name, or "Anonymous".
    func displayName(appName: String) -> String {
        if you { return L10n.text("you") }
        if let name { return name }
        if team, !appName.isEmpty { return appName }
        return L10n.text("anonymous")
    }

    /// The picture to draw before the name. The team's posts keep their badge and no picture.
    var photo: String? { team ? nil : photoUrl }
}

struct FeatureRequest: Codable, Equatable, Identifiable {
    let id: String
    var title: String
    var body: String
    var status: RequestStatus
    var votes: Int
    var comments: Int
    /// I voted for it.
    var voted: Bool
    /// I wrote it.
    var mine: Bool
    /// Only I can see it: it waits for the team's review.
    var pending: Bool
    /// The team wrote it.
    var team: Bool
    var author: RequestAuthor
    /// ms since 1970
    var createdAt: Double

    init(id: String, title: String, body: String = "", status: RequestStatus = .inReview, votes: Int = 0, comments: Int = 0,
         voted: Bool = false, mine: Bool = false, pending: Bool = false, team: Bool = false,
         author: RequestAuthor = RequestAuthor(), createdAt: Double = 0) {
        self.id = id
        self.title = title
        self.body = body
        self.status = status
        self.votes = votes
        self.comments = comments
        self.voted = voted
        self.mine = mine
        self.pending = pending
        self.team = team
        self.author = author
        self.createdAt = createdAt
    }

    /// Only `id` and `title` are required. A missing or mistyped field takes its quiet default, so one
    /// odd request never loses the whole page.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        title = try c.decode(String.self, forKey: .title)
        body = ((try? c.decodeIfPresent(String.self, forKey: .body)) ?? nil) ?? ""
        status = RequestStatus(lenient: (try? c.decodeIfPresent(String.self, forKey: .status)) ?? nil)
        votes = max(0, Self.int(c, .votes))
        comments = max(0, Self.int(c, .comments))
        voted = Self.bool(c, .voted)
        mine = Self.bool(c, .mine)
        pending = Self.bool(c, .pending)
        team = Self.bool(c, .team)
        author = ((try? c.decodeIfPresent(RequestAuthor.self, forKey: .author)) ?? nil) ?? RequestAuthor()
        createdAt = ((try? c.decodeIfPresent(Double.self, forKey: .createdAt)) ?? nil) ?? 0
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(id, forKey: .id)
        try c.encode(title, forKey: .title)
        try c.encode(body, forKey: .body)
        try c.encode(status.rawValue, forKey: .status)
        try c.encode(votes, forKey: .votes)
        try c.encode(comments, forKey: .comments)
        try c.encode(voted, forKey: .voted)
        try c.encode(mine, forKey: .mine)
        try c.encode(pending, forKey: .pending)
        try c.encode(team, forKey: .team)
        try c.encode(author, forKey: .author)
        try c.encode(createdAt, forKey: .createdAt)
    }

    private enum CodingKeys: String, CodingKey {
        case id, title, body, status, votes, comments, voted, mine, pending, team, author, createdAt
    }

    private static func int(_ c: KeyedDecodingContainer<CodingKeys>, _ key: CodingKeys) -> Int {
        let n = ((try? c.decodeIfPresent(Double.self, forKey: key)) ?? nil) ?? 0
        return n.isFinite ? Int(n.rounded()) : 0
    }

    private static func bool(_ c: KeyedDecodingContainer<CodingKeys>, _ key: CodingKeys) -> Bool {
        ((try? c.decodeIfPresent(Bool.self, forKey: key)) ?? nil) ?? false
    }

    var date: Date { Date(timeIntervalSince1970: createdAt / 1000) }

    /// One tap on the vote button: my vote flips and the count follows.
    func togglingVote() -> FeatureRequest {
        var copy = self
        copy.voted.toggle()
        copy.votes = max(0, votes + (copy.voted ? 1 : -1))
        return copy
    }
}

struct RequestComment: Codable, Equatable, Identifiable {
    let id: String
    /// The comment this one answers. Nil at the top level.
    var parentId: String?
    var body: String
    var author: RequestAuthor
    var pending: Bool
    var createdAt: Double

    init(id: String, parentId: String? = nil, body: String, author: RequestAuthor = RequestAuthor(), pending: Bool = false, createdAt: Double = 0) {
        self.id = id
        self.parentId = parentId
        self.body = body
        self.author = author
        self.pending = pending
        self.createdAt = createdAt
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        parentId = (try? c.decodeIfPresent(String.self, forKey: .parentId)) ?? nil
        body = ((try? c.decodeIfPresent(String.self, forKey: .body)) ?? nil) ?? ""
        author = ((try? c.decodeIfPresent(RequestAuthor.self, forKey: .author)) ?? nil) ?? RequestAuthor()
        pending = ((try? c.decodeIfPresent(Bool.self, forKey: .pending)) ?? nil) ?? false
        createdAt = ((try? c.decodeIfPresent(Double.self, forKey: .createdAt)) ?? nil) ?? 0
    }

    var date: Date { Date(timeIntervalSince1970: createdAt / 1000) }

    /// Replies go one level deep: answering a reply attaches to that reply's own parent.
    var parentForReply: String { parentId ?? id }
}

/// A comment with the replies under it, in the order the screen draws them.
struct CommentThread: Equatable, Identifiable {
    let comment: RequestComment
    var replies: [RequestComment]
    var id: String { comment.id }

    /// Groups a flat list (oldest first) into top-level comments and their replies. A reply whose
    /// parent is itself a reply joins that parent's thread; one whose parent is gone (deleted, or
    /// written by someone the user hid) stands on its own rather than vanishing.
    static func build(_ comments: [RequestComment]) -> [CommentThread] {
        let byId = Dictionary(comments.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        var threads: [CommentThread] = []
        var index: [String: Int] = [:]
        for c in comments where root(of: c, in: byId) == nil {
            index[c.id] = threads.count
            threads.append(CommentThread(comment: c, replies: []))
        }
        for c in comments {
            guard let top = root(of: c, in: byId), let i = index[top] else { continue }
            threads[i].replies.append(c)
        }
        return threads
    }

    /// The top-level comment `c` sits under, or nil when `c` is top-level itself.
    private static func root(of c: RequestComment, in byId: [String: RequestComment]) -> String? {
        var parent = c.parentId.flatMap { byId[$0] }
        var hops = 0
        while let p = parent, let next = p.parentId.flatMap({ byId[$0] }), hops < 8 {
            parent = next
            hops += 1
        }
        return parent?.id
    }
}

enum RequestsTab: String, Codable, CaseIterable {
    case open, done
}

enum RequestsSort: String, Codable, CaseIterable {
    case votes, new, status

    var labelKey: String {
        switch self {
        case .votes: return "sortVotes"
        case .new: return "sortNew"
        case .status: return "sortStatus"
        }
    }
}

struct RequestCounts: Codable, Equatable {
    var open: Int
    var done: Int

    init(open: Int = 0, done: Int = 0) {
        self.open = open
        self.done = done
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        open = max(0, Int((((try? c.decodeIfPresent(Double.self, forKey: .open)) ?? nil) ?? 0).rounded()))
        done = max(0, Int((((try? c.decodeIfPresent(Double.self, forKey: .done)) ?? nil) ?? 0).rounded()))
    }

    subscript(tab: RequestsTab) -> Int {
        get { tab == .open ? open : done }
        set { if tab == .open { open = max(0, newValue) } else { done = max(0, newValue) } }
    }
}

/// One page of the list. A request the SDK can't read is skipped, not the page.
struct RequestsPage: Decodable {
    let requests: [FeatureRequest]
    let counts: RequestCounts?
    let next: String?

    init(requests: [FeatureRequest], counts: RequestCounts? = nil, next: String? = nil) {
        self.requests = requests
        self.counts = counts
        self.next = next
    }

    private enum CodingKeys: String, CodingKey { case requests, counts, next }
    private struct Skip: Decodable {}

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        var list = try c.nestedUnkeyedContainer(forKey: .requests)
        var out: [FeatureRequest] = []
        while !list.isAtEnd {
            if let r = try? list.decode(FeatureRequest.self) { out.append(r) } else { _ = try? list.decode(Skip.self) }
        }
        requests = out
        counts = (try? c.decodeIfPresent(RequestCounts.self, forKey: .counts)) ?? nil
        next = (try? c.decodeIfPresent(String.self, forKey: .next)) ?? nil
    }
}

struct RequestDetail: Decodable {
    let request: FeatureRequest
    let comments: [RequestComment]

    init(request: FeatureRequest, comments: [RequestComment]) {
        self.request = request
        self.comments = comments
    }

    private enum CodingKeys: String, CodingKey { case request, comments }
    private struct Skip: Decodable {}

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        request = try c.decode(FeatureRequest.self, forKey: .request)
        var out: [RequestComment] = []
        if var list = try? c.nestedUnkeyedContainer(forKey: .comments) {
            while !list.isAtEnd {
                if let r = try? list.decode(RequestComment.self) { out.append(r) } else { _ = try? list.decode(Skip.self) }
            }
        }
        comments = out
    }
}

/// A request or a comment, for the calls that take either.
enum RequestsTarget: Equatable {
    case request(String)
    case comment(String)

    var body: [String: Any] {
        switch self {
        case .request(let id): return ["requestId": id]
        case .comment(let id): return ["commentId": id]
        }
    }
}

/// "Post anonymously" on the new request form, as it was last left on this phone.
enum PostAnonymously {
    static func key(_ appId: String) -> String { "hailbell.requests.anonymous.\(appId)" }

    /// Off until the person turns it on.
    static func saved(appId: String, in defaults: UserDefaults = .standard) -> Bool {
        defaults.bool(forKey: key(appId))
    }

    static func save(_ on: Bool, appId: String, in defaults: UserDefaults = .standard) {
        defaults.set(on, forKey: key(appId))
    }
}

enum RequestsLimits {
    static let title = 100
    static let body = 2000
    static let comment = 1000
    static let page = 25
    /// Existing requests offered while a new one is typed.
    static let similar = 3
}

// MARK: - the list kept on disk

/// The first page of each tab and sort, so the board opens with what it showed last time and still
/// shows it offline. Search results and later pages are never saved.
struct RequestsCache: Codable, Equatable {
    var lists: [String: [FeatureRequest]] = [:]
    var counts: RequestCounts?
    /// Whose board is saved: a hash of the app's user id (`mark`). Nil for an install nobody is
    /// signed in to.
    var owner: String?

    /// A user id as it is kept in the file: its SHA-256, so the id itself is not on disk.
    static func mark(_ userId: String) -> String {
        SHA256.hash(data: Data(userId.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    static func key(_ tab: RequestsTab, _ sort: RequestsSort) -> String { "\(tab.rawValue)|\(sort.rawValue)" }

    static func url(appId: String, in folder: URL? = nil) -> URL? {
        let safe = appId.filter { $0.isLetter || $0.isNumber || $0 == "_" }
        let base = folder ?? FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
        return base?.appendingPathComponent("hailbell-requests-\(safe).json")
    }

    static func load(from url: URL?) -> RequestsCache {
        guard let url, let data = try? Data(contentsOf: url) else { return RequestsCache() }
        return (try? JSONDecoder().decode(RequestsCache.self, from: data)) ?? RequestsCache()
    }

    func save(to url: URL?) {
        guard let url, let data = try? JSONEncoder().encode(self) else { return }
        try? data.write(to: url, options: [.atomic, .completeFileProtection])
    }

    static func clear(_ url: URL?) {
        if let url { try? FileManager.default.removeItem(at: url) }
    }
}
