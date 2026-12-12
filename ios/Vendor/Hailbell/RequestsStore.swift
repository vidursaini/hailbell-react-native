import Foundation
import SwiftUI

/// The server calls the board makes. `Client` is the real one; tests pass their own.
protocol RequestsAPI: AnyObject {
    func requests(tab: RequestsTab, sort: RequestsSort, query: String, cursor: String?) async throws -> RequestsPage
    func request(id: String) async throws -> RequestDetail
    func createRequest(title: String, body: String, anonymous: Bool, moderationConsent: String?) async throws -> FeatureRequest
    func vote(id: String, voted: Bool) async throws -> (votes: Int, voted: Bool)
    func comment(requestId: String, body: String, parentId: String?, moderationConsent: String?) async throws -> RequestComment
    func delete(_ target: RequestsTarget) async throws
    func report(_ target: RequestsTarget) async throws
    func hideAuthor(_ target: RequestsTarget) async throws
}

extension Client: RequestsAPI {
    func requests(tab: RequestsTab, sort: RequestsSort, query: String, cursor: String?) async throws -> RequestsPage {
        var parts = URLComponents()
        parts.queryItems = [URLQueryItem(name: "tab", value: tab.rawValue), URLQueryItem(name: "sort", value: sort.rawValue)]
        if !query.isEmpty { parts.queryItems?.append(URLQueryItem(name: "q", value: query)) }
        if let cursor { parts.queryItems?.append(URLQueryItem(name: "cursor", value: cursor)) }
        // URLComponents leaves "+" alone, which a server reads as a space.
        let search = (parts.percentEncodedQuery ?? "").replacingOccurrences(of: "+", with: "%2B")
        return try await request("GET", "/v1/requests?\(search)")
    }

    func request(id: String) async throws -> RequestDetail {
        try await request("GET", "/v1/requests/\(Self.segment(id))")
    }

    func createRequest(title: String, body: String, anonymous: Bool, moderationConsent: String?) async throws -> FeatureRequest {
        struct Out: Decodable { let request: FeatureRequest }
        let out: Out = try await request("POST", "/v1/requests", body: Self.createBody(title: title, body: body, anonymous: anonymous, moderationConsent: moderationConsent))
        return out.request
    }

    /// What a new request sends. `anonymous` goes only when the person asked for it, so a server
    /// that predates the choice gets the body it always got.
    static func createBody(title: String, body: String, anonymous: Bool, moderationConsent: String? = nil) -> [String: Any] {
        var out: [String: Any] = ["title": title, "body": body]
        if anonymous { out["anonymous"] = true }
        if let moderationConsent { out["moderationConsent"] = moderationConsent }
        return out
    }

    func vote(id: String, voted: Bool) async throws -> (votes: Int, voted: Bool) {
        struct Out: Decodable { let votes: Int; let voted: Bool }
        let out: Out = try await request("POST", "/v1/requests/\(Self.segment(id))/vote", body: ["voted": voted])
        return (max(0, out.votes), out.voted)
    }

    func comment(requestId: String, body: String, parentId: String?, moderationConsent: String?) async throws -> RequestComment {
        struct Out: Decodable { let comment: RequestComment }
        let payload = Self.commentBody(body: body, parentId: parentId, moderationConsent: moderationConsent)
        let out: Out = try await request("POST", "/v1/requests/\(Self.segment(requestId))/comments", body: payload)
        return out.comment
    }

    static func commentBody(body: String, parentId: String?, moderationConsent: String?) -> [String: Any] {
        var payload: [String: Any] = ["body": body]
        if let parentId { payload["parentId"] = parentId }
        if let moderationConsent { payload["moderationConsent"] = moderationConsent }
        return payload
    }

    func delete(_ target: RequestsTarget) async throws {
        struct Out: Decodable {}
        switch target {
        case .request(let id): let _: Out = try await request("DELETE", "/v1/requests/\(Self.segment(id))")
        case .comment(let id): let _: Out = try await request("DELETE", "/v1/requests/comments/\(Self.segment(id))")
        }
    }

    func report(_ target: RequestsTarget) async throws {
        struct Out: Decodable {}
        let _: Out = try await request("POST", "/v1/requests/report", body: target.body)
    }

    func hideAuthor(_ target: RequestsTarget) async throws {
        struct Out: Decodable {}
        let _: Out = try await request("POST", "/v1/requests/hide-author", body: target.body)
    }

    /// An id as one path segment, whatever characters the server puts in it.
    static func segment(_ id: String) -> String {
        var allowed = CharacterSet.urlPathAllowed
        allowed.remove(charactersIn: "/?#%")
        return id.addingPercentEncoding(withAllowedCharacters: allowed) ?? id
    }
}

/// One list on screen: a tab, a sort and what is typed in the search field.
struct RequestsListKey: Hashable {
    var tab: RequestsTab = .open
    var sort: RequestsSort = .votes
    var query = ""

    /// Only the plain lists are kept on disk.
    var cacheKey: String? { query.isEmpty ? RequestsCache.key(tab, sort) : nil }
}

/// The board's data, shared by the list and every open request so a vote or a comment shows the same
/// everywhere. Requests live once, by id; lists hold ids.
@MainActor
final class RequestsStore: ObservableObject {
    struct ListState: Equatable {
        var ids: [String] = []
        var next: String?
        /// The server has answered for this list at least once (this launch).
        var loaded = false
        var loading = false
        var loadingMore = false
        /// The last refresh failed: what shows is the saved copy, or nothing.
        var failed: String?
    }

    struct DetailState: Equatable {
        var comments: [RequestComment] = []
        var loaded = false
        var loading = false
        var failed: String?
        /// The server answered 404: it was deleted, or its author is hidden.
        var gone = false
    }

    /// A short line over the screen: an action failed, or thanks for a report.
    struct Notice: Equatable, Identifiable {
        let id = UUID()
        let text: String
        var isError = true
    }

    @Published private(set) var byId: [String: FeatureRequest] = [:]
    @Published private(set) var lists: [RequestsListKey: ListState] = [:]
    @Published private(set) var details: [String: DetailState] = [:]
    @Published private(set) var counts: RequestCounts?
    @Published var notice: Notice?

    /// Where the calls go. Nil until `Hailbell.configure`.
    var api: () -> RequestsAPI? = { nil }
    /// Asks for a session now, when a call found none yet.
    var reconnect: () -> Void = {}
    private(set) var cacheURL: URL?
    private var cache = RequestsCache()
    /// The last value the server confirmed for each request's vote, to go back to when a call fails.
    private var confirmedVotes: [String: (votes: Int, voted: Bool)] = [:]
    /// Requests with a vote call out. One at a time per request: taps made meanwhile change what is
    /// shown, and the call that is out sends again when it returns if the server isn't there yet.
    private var voting: Set<String> = []
    private var listLoads: [RequestsListKey: Int] = [:]
    /// Goes up each time the board is emptied for another person. Every call notes it before it
    /// waits for the server and drops the answer if it has moved: that answer was the last person's.
    private(set) var generation = 0
    /// Emptied, and the session for whoever is here now has not started: nothing is asked of the
    /// server (the token is still the last person's) until `sessionStarted()`.
    private var held = false
    /// That session failed to start, so a held screen shows the retry instead of loading for good.
    private var sessionDown = false
    /// The lists and requests on screen, by the view showing each, so they load again after `reset()`.
    private var watchedLists: [UUID: RequestsListKey] = [:]
    private var watchedDetails: [UUID: String] = [:]
    /// Whose board this is, once `identify` said: nil inside is an install nobody is signed in to.
    private var adopted: String??
    /// Requests the server said were merged into another, by their old id.
    @Published private(set) var merged: [String: String] = [:]

    // MARK: setup

    /// "Post anonymously" as the person last left it on this phone, for the next request.
    var postAnonymously: Bool {
        get { appId.map { PostAnonymously.saved(appId: $0, in: defaults) } ?? false }
        set { if let appId { PostAnonymously.save(newValue, appId: appId, in: defaults) } }
    }
    private var appId: String?
    /// Where that choice is kept. Tests swap it.
    var defaults: UserDefaults = .standard

    func attach(appId: String, cacheFolder: URL? = nil) {
        self.appId = appId
        cacheURL = RequestsCache.url(appId: appId, in: cacheFolder)
        cache = RequestsCache.load(from: cacheURL)
        counts = cache.counts
        // `identify` came before `configure`: check the saved board against that person now.
        if let adopted { adopt(owner: adopted) }
    }

    /// Another person signed in or out, or the user's data was deleted: votes, "mine" and hidden
    /// authors are theirs, so nothing of the last person's stays. Answers still on their way are
    /// dropped, and nothing is asked again until the new session starts.
    func reset() {
        generation += 1
        moderation = nil
        held = true
        sessionDown = false
        RequestsCache.clear(cacheURL)
        cache = RequestsCache()
        byId = [:]
        // What is on screen stays asked for, empty, so `sessionStarted()` loads it again.
        lists = Dictionary(watchedLists.values.map { ($0, ListState()) }, uniquingKeysWith: { a, _ in a })
        details = Dictionary(watchedDetails.values.map { ($0, DetailState()) }, uniquingKeysWith: { a, _ in a })
        counts = nil
        confirmedVotes = [:]
        voting = []
        listLoads = [:]
        merged = [:]
        notice = nil
    }

    /// Whether there is a server to ask at all (the SDK was configured).
    var canAsk: Bool { api() != nil }

    /// Whether the saved board belongs to a signed-in person, in this run or the app's last one.
    var hasOwner: Bool { cache.owner != nil }

    /// `identify` named the app's user (nil: nobody). A saved board that belongs to someone else is
    /// emptied as `reset()` does, for an app that switches accounts without calling it. An install
    /// nobody was signed in to keeps its board when its user signs in.
    func adopt(owner userId: String?) {
        adopted = .some(userId)
        let mark = userId.map(RequestsCache.mark)
        if let had = cache.owner, had != mark { reset() }
        guard cache.owner != mark else { return }
        cache.owner = mark
        if !cache.lists.isEmpty { cache.save(to: cacheURL) }
    }

    /// A session started: load what a screen asked for before there was a token, or while the board
    /// waited for this session after `reset()`.
    func sessionStarted() {
        held = false
        sessionDown = false
        for (key, state) in lists where !state.loaded && !state.loading { Task { await load(key) } }
        for (id, state) in details where !state.loaded && !state.loading && !state.gone { Task { await loadDetail(id) } }
    }

    /// The session could not start. Screens waiting for it after `reset()` say so, with a retry.
    func sessionFailed() {
        guard held else { return }
        sessionDown = true
        let offline = L10n.text("requestsOffline")
        for (key, state) in lists where !state.loaded && state.failed == nil { lists[key]?.failed = offline }
        for (id, state) in details where !state.loaded && !state.gone && state.failed == nil { details[id]?.failed = offline }
    }

    // MARK: what is on screen

    /// A list view shows `key`. `viewer` is that view's own id; a new key replaces its last one.
    func watch(_ key: RequestsListKey, by viewer: UUID) { watchedLists[viewer] = key }

    /// A request's screen shows `id`.
    func watch(detail id: String, by viewer: UUID) { watchedDetails[viewer] = id }

    /// The view left the screen.
    func unwatch(_ viewer: UUID) {
        watchedLists[viewer] = nil
        watchedDetails[viewer] = nil
    }

    // MARK: reading

    func requests(_ key: RequestsListKey) -> [FeatureRequest] {
        (lists[key]?.ids ?? []).compactMap { byId[$0] }
    }

    func state(_ key: RequestsListKey) -> ListState { lists[key] ?? ListState() }

    func detail(_ id: String) -> DetailState { details[resolved(id)] ?? DetailState() }

    /// The request to show for this id: itself, or the one it was merged into.
    func resolved(_ id: String) -> String { merged[id] ?? id }

    // MARK: lists

    /// Shows the saved copy at once (the first time), then asks the server for the first page.
    func load(_ key: RequestsListKey) async {
        var state = lists[key] ?? ListState()
        if held {
            // Waiting for the new session; `sessionStarted()` loads it.
            state.failed = nil
            lists[key] = state
            if sessionDown { reconnect() }
            return
        }
        if state.ids.isEmpty, !state.loaded, let cacheKey = key.cacheKey, let saved = cache.lists[cacheKey] {
            for r in saved where byId[r.id] == nil { byId[r.id] = r }
            state.ids = saved.map(\.id)
        }
        state.loading = true
        state.failed = nil
        lists[key] = state
        let turn = (listLoads[key] ?? 0) + 1
        listLoads[key] = turn
        let asked = generation
        do {
            guard let api = api() else { throw APIError(status: 0, message: "") }
            let page = try await api.requests(tab: key.tab, sort: key.sort, query: key.query, cursor: nil)
            guard asked == generation, listLoads[key] == turn else { return }
            // The board has fresh answers: pictures that did not load get another try.
            PhotoLoader.shared.retry()
            absorb(page.requests)
            lists[key] = ListState(ids: Self.unique(page.requests.map(\.id)), next: page.next, loaded: true)
            if let c = page.counts, key.query.isEmpty { counts = c }
            if let cacheKey = key.cacheKey {
                cache.lists[cacheKey] = page.requests
                cache.counts = counts
                cache.save(to: cacheURL)
            }
        } catch {
            guard asked == generation, listLoads[key] == turn else { return }
            var failed = lists[key] ?? ListState()
            failed.loading = false
            // The screen moved to another tab or sort and dropped this load: not a failure.
            if !Self.isCancellation(error) {
                if Self.needsSession(error) { reconnect() }
                failed.failed = Self.sentence(error)
            }
            lists[key] = failed
        }
    }

    /// The next page, when the last row of this list comes on screen.
    func loadMore(_ key: RequestsListKey) async {
        guard !held, var state = lists[key], let cursor = state.next, !state.loadingMore, !state.loading, let api = api() else { return }
        state.loadingMore = true
        lists[key] = state
        let turn = listLoads[key]
        let asked = generation
        do {
            let page = try await api.requests(tab: key.tab, sort: key.sort, query: key.query, cursor: cursor)
            guard asked == generation, listLoads[key] == turn, var now = lists[key] else { return }
            absorb(page.requests)
            now.ids = Self.unique(now.ids + page.requests.map(\.id))
            now.next = page.next
            now.loadingMore = false
            lists[key] = now
        } catch {
            guard asked == generation, listLoads[key] == turn, var now = lists[key] else { return }
            now.loadingMore = false
            lists[key] = now
            if !Self.isCancellation(error) { notice = Notice(text: Self.sentence(error)) }
        }
    }

    /// Up to three requests that match what is being typed as a new request's title.
    func similar(to title: String) async -> [FeatureRequest] {
        let q = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let asked = generation
        guard q.count >= 3, !held, let api = api(),
              let page = try? await api.requests(tab: .open, sort: .votes, query: q, cursor: nil),
              asked == generation else { return [] }
        absorb(page.requests)
        return Array(page.requests.filter { !$0.pending }.prefix(RequestsLimits.similar))
    }

    // MARK: one request

    func loadDetail(_ id: String) async {
        var state = details[id] ?? DetailState()
        guard !state.loading else { return }
        state.failed = nil
        if held {
            // Waiting for the new session; `sessionStarted()` loads it.
            details[id] = state
            if sessionDown { reconnect() }
            return
        }
        state.loading = true
        details[id] = state
        let asked = generation
        do {
            guard let api = api() else { throw APIError(status: 0, message: "") }
            let out = try await api.request(id: id)
            guard asked == generation else { return }
            absorb([out.request])
            details[out.request.id] = DetailState(comments: out.comments, loaded: true)
            if out.request.id != id {
                // It was merged into another request: the server answers with that one. The screen
                // follows, and the old one leaves the lists.
                merged[id] = out.request.id
                details[id] = nil
                drop(request: id)
            }
        } catch {
            guard asked == generation else { return }
            if (error as? APIError)?.status == 404 {
                details[id] = DetailState(loaded: true, gone: true)
                drop(request: id)
                return
            }
            var failed = details[id] ?? DetailState()
            failed.loading = false
            // The screen was left before the answer came: not a failure.
            if !Self.isCancellation(error) {
                if Self.needsSession(error) { reconnect() }
                failed.failed = Self.sentence(error)
            }
            details[id] = failed
        }
    }

    // MARK: voting

    /// One tap: the count changes at once and the call goes out behind it. If the call fails, the
    /// button goes back to what the server last confirmed and a line says so.
    func toggleVote(_ id: String) {
        guard let current = byId[id], !held, let api = api() else {
            if byId[id] != nil { notice = Notice(text: L10n.text("requestsOffline")) }
            return
        }
        if confirmedVotes[id] == nil { confirmedVotes[id] = (current.votes, current.voted) }
        byId[id] = current.togglingVote()
        // A call is already out for this request: when it returns it sends again if it needs to.
        guard !voting.contains(id) else { return }
        voting.insert(id)
        Task { await sendVotes(id, api: api) }
    }

    /// Brings the server to the vote that is shown, one call at a time, so two quick taps can't
    /// arrive out of order and leave the server on the opposite of what the button says.
    private func sendVotes(_ id: String, api: RequestsAPI) async {
        let asked = generation
        var failure: Error?
        var verify = false
        /// What the server last said in this run. Nil when no call went out: two quick taps that
        /// end where they began ask the server nothing.
        var answered: Bool?
        repeat {
            if verify {
                // The count is not this request's own plus my vote. Other people may have voted, or
                // it was merged and the count is the other request's: ask, and a merged row is
                // replaced by the one it went into instead of taking that count.
                verify = false
                await loadDetail(id)
                guard asked == generation else { return }
            }
            while failure == nil, let shown = byId[id], let known = confirmedVotes[id], shown.voted != known.voted {
                do {
                    let answer = try await api.vote(id: id, voted: shown.voted)
                    guard asked == generation else { return }
                    let before = confirmedVotes[id] ?? known
                    let expected = max(0, before.votes + (answer.voted == before.voted ? 0 : answer.voted ? 1 : -1))
                    if answer.votes != expected { verify = true }
                    confirmedVotes[id] = answer
                    answered = answer.voted
                } catch {
                    guard asked == generation else { return }
                    failure = error
                }
            }
        } while verify && failure == nil
        voting.remove(id)
        // The server's last word, whether the calls worked or one failed.
        if let known = confirmedVotes.removeValue(forKey: id), var r = byId[id] {
            r.votes = known.votes
            r.voted = known.voted
            byId[id] = r
            rememberInCache(r)
        }
        if let failure {
            notice = Notice(text: Self.sentence(failure, fallback: "voteFailed"))
        } else if answered == true, byId[id]?.voted == true {
            // The server took the vote just now: a firmer tick than the tap that asked for it.
            Haptics.landed()
        }
    }

    // MARK: writing

    var moderation: RequestsConfig.Moderation?
    enum Review { case share, manual, cancel }
    typealias Ask = @MainActor (RequestsConfig.Moderation) async -> Review

    // Called with the post already captured. A new person or provider invalidates the prompt.
    private func consent(_ ask: Ask?) async throws -> String? {
        guard let offer = moderation else { return nil }
        let owner = generation
        guard let ask else { throw CancellationError() }
        let choice = await ask(offer)
        try Task.checkCancellation()
        guard owner == generation, moderation == offer, choice != .cancel else { throw CancellationError() }
        return choice == .share ? offer.revision : nil
    }

    /// Posts a new request and puts it at the top of the Open lists. Throws the sentence to show.
    /// `anonymous` posts it without the person's name, on a board that shows names.
    @discardableResult
    func create(title: String, body: String, anonymous: Bool = false, ask: Ask? = nil) async throws -> FeatureRequest {
        let revision = try await consent(ask)
        guard !held, let api = api() else {
            Haptics.error()
            throw APIError(status: 0, message: L10n.text("requestsOffline"))
        }
        let asked = generation
        do {
            let made = try await api.createRequest(title: String(title.prefix(RequestsLimits.title)),
                                                   body: String(body.prefix(RequestsLimits.body)), anonymous: anonymous,
                                                   moderationConsent: revision)
            Haptics.success()
            guard asked == generation else { return made }
            byId[made.id] = made
            let tab: RequestsTab = made.status.isDone ? .done : .open
            for (key, var state) in lists where key.tab == tab && key.query.isEmpty {
                state.ids.removeAll { $0 == made.id }
                state.ids.insert(made.id, at: 0)
                lists[key] = state
            }
            // A request waiting for review is not on the public board yet, so it isn't counted.
            if !made.pending, counts != nil { counts?[tab] += 1 }
            return made
        } catch {
            Haptics.error()
            throw APIError(status: (error as? APIError)?.status ?? 0, message: Self.sentence(error, doing: .create))
        }
    }

    /// Posts a comment. Answering a reply attaches to that reply's parent (one level only).
    func addComment(to requestId: String, body: String, replyingTo: RequestComment?, ask: Ask? = nil) async throws {
        let revision = try await consent(ask)
        guard !held, let api = api() else { throw APIError(status: 0, message: L10n.text("requestsOffline")) }
        let asked = generation
        do {
            let made = try await api.comment(requestId: requestId, body: String(body.prefix(RequestsLimits.comment)),
                                             parentId: replyingTo?.parentForReply, moderationConsent: revision)
            guard asked == generation else { return }
            var state = details[requestId] ?? DetailState(loaded: true)
            if !state.comments.contains(where: { $0.id == made.id }) { state.comments.append(made) }
            details[requestId] = state
            if !made.pending, var r = byId[requestId] {
                r.comments += 1
                byId[requestId] = r
                rememberInCache(r)
            }
        } catch {
            Haptics.error()
            throw APIError(status: (error as? APIError)?.status ?? 0, message: Self.sentence(error, doing: .comment))
        }
    }

    /// Deletes my own request or comment. True when it is gone.
    @discardableResult
    func delete(_ target: RequestsTarget, in requestId: String) async -> Bool {
        guard !held, let api = api() else { notice = Notice(text: L10n.text("requestsOffline")); return false }
        let asked = generation
        do {
            try await api.delete(target)
            // A comment's replies stay, as the server keeps them.
            if asked == generation { remove(target, in: requestId, withReplies: false) }
            return true
        } catch {
            guard asked == generation else { return false }
            notice = Notice(text: Self.sentence(error))
            return false
        }
    }

    func report(_ target: RequestsTarget) async {
        guard !held, let api = api() else { notice = Notice(text: L10n.text("requestsOffline")); return }
        let asked = generation
        do {
            try await api.report(target)
            guard asked == generation else { return }
            notice = Notice(text: L10n.text("reported"), isError: false)
        } catch {
            guard asked == generation else { return }
            notice = Notice(text: Self.sentence(error))
        }
    }

    /// Hides everything this person wrote, for this user. Their post leaves the screen at once; the
    /// lists then reload, since the server drops their other posts too. True when it worked.
    @discardableResult
    func hideAuthor(of target: RequestsTarget, in requestId: String) async -> Bool {
        guard !held, let api = api() else { notice = Notice(text: L10n.text("requestsOffline")); return false }
        let asked = generation
        do {
            try await api.hideAuthor(target)
            guard asked == generation else { return true }
            remove(target, in: requestId, withReplies: true)
            notice = Notice(text: L10n.text("hidden"), isError: false)
            for key in lists.keys { Task { await load(key) } }
            if case .comment = target { Task { await loadDetail(requestId) } }
            return true
        } catch {
            guard asked == generation else { return false }
            notice = Notice(text: Self.sentence(error))
            return false
        }
    }

    // MARK: internal

    /// Takes a post off the screen. `withReplies` is for hiding a person: the replies under their
    /// comment leave with it until the request loads again. A deleted comment's replies stay and move
    /// to the top level, and the count drops by that one comment, as on the server.
    private func remove(_ target: RequestsTarget, in requestId: String, withReplies: Bool) {
        switch target {
        case .request(let id):
            if let r = byId[id], !r.pending, counts != nil { counts?[r.status.isDone ? .done : .open] -= 1 }
            drop(request: id)
        case .comment(let id):
            guard var state = details[requestId] else { return }
            let gone = state.comments.filter { $0.id == id || (withReplies && $0.parentId == id) }
            state.comments.removeAll { c in gone.contains { $0.id == c.id } }
            for i in state.comments.indices where state.comments[i].parentId == id { state.comments[i].parentId = nil }
            details[requestId] = state
            let counted = gone.filter { !$0.pending }.count
            if counted > 0, var r = byId[requestId] {
                r.comments = max(0, r.comments - counted)
                byId[requestId] = r
                rememberInCache(r)
            }
        }
    }

    private func drop(request id: String) {
        for (key, var state) in lists where state.ids.contains(id) {
            state.ids.removeAll { $0 == id }
            lists[key] = state
        }
        byId[id] = nil
        var changed = false
        for (key, saved) in cache.lists where saved.contains(where: { $0.id == id }) {
            cache.lists[key] = saved.filter { $0.id != id }
            changed = true
        }
        if changed {
            cache.counts = counts
            cache.save(to: cacheURL)
        }
    }

    /// Takes what the server just said about these requests, except a vote the user changed a moment
    /// ago whose call is still out.
    private func absorb(_ fresh: [FeatureRequest]) {
        for var r in fresh {
            if confirmedVotes[r.id] != nil, let shown = byId[r.id] {
                confirmedVotes[r.id] = (r.votes, r.voted)
                r.votes = shown.votes
                r.voted = shown.voted
            }
            if byId[r.id] != r { byId[r.id] = r }
        }
    }

    private func rememberInCache(_ r: FeatureRequest) {
        var changed = false
        for (key, saved) in cache.lists {
            guard let i = saved.firstIndex(where: { $0.id == r.id }), saved[i] != r else { continue }
            cache.lists[key]?[i] = r
            changed = true
        }
        if changed { cache.save(to: cacheURL) }
    }

    private static func unique(_ ids: [String]) -> [String] {
        var seen = Set<String>()
        return ids.filter { seen.insert($0).inserted }
    }

    private static func needsSession(_ error: Error) -> Bool { (error as? APIError)?.status == 401 }

    /// The screen that asked went away (another tab or sort, or it closed) and dropped its call.
    static func isCancellation(_ error: Error) -> Bool {
        if error is CancellationError { return true }
        let ns = error as NSError
        return ns.domain == NSURLErrorDomain && ns.code == NSURLErrorCancelled
    }

    /// What the user was doing when a call failed, for the sentence that tells them.
    enum Action { case create, comment, other }

    /// What to tell the user, in their language. The server's own English sentence is never shown:
    /// a refusal maps to one of ours by its status and what was being done, and anything else says
    /// the server could not be reached (or `fallback`).
    static func sentence(_ error: Error, doing action: Action = .other, fallback: String = "requestsOffline") -> String {
        switch ((error as? APIError)?.status, action) {
        case (429, .create): return L10n.text("limitRequests")
        case (429, .comment): return L10n.text("limitComments")
        case (403, _): return L10n.text("cantPost")
        case (400, _), (413, _), (422, _): return L10n.text("didntWork")
        default: return L10n.text(fallback)
        }
    }
}
