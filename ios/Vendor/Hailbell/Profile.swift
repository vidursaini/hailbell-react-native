import ImageIO
import SwiftUI

// The public profile: the name and picture the app's own users know someone by ("Night Owl 42"),
// shown on the Requests board when the dashboard's Names setting is "Names and pictures from your
// app". The app sets it with `Hailbell.setProfile`; this file holds what is kept on the phone, what
// the session sends, and the small round picture the board draws beside a name.

/// The name and picture the app set with `Hailbell.setProfile`. Both nil is "no profile".
struct PublicProfile: Codable, Equatable {
    var name: String?
    /// An https address, or nil.
    var photoUrl: String?

    /// As the app passed it, tidied: a blank name is no name, and a picture that is not https is
    /// no picture (the server refuses those too).
    init(name: String? = nil, photoURL: URL? = nil) {
        let trimmed = name?.trimmingCharacters(in: .whitespacesAndNewlines)
        self.name = trimmed?.isEmpty == false ? trimmed : nil
        self.photoUrl = PublicPhoto.https(photoURL?.absoluteString)
    }

    var isEmpty: Bool { name == nil && photoUrl == nil }

    /// The session body's `profile` object. Both fields always go, as text or null: the server
    /// replaces both.
    var body: [String: Any] {
        ["name": name ?? NSNull(), "photoUrl": photoUrl ?? NSNull()]
    }

    // MARK: the copy kept on the phone

    /// One profile per install. `setProfile` may come before `configure`, so the key has no App ID.
    static let key = "hailbell.profile"

    /// The saved profile and who it was set for. Nil when nothing is saved, or when what is there
    /// cannot be read.
    static func record(in defaults: UserDefaults = .standard) -> SavedProfile? {
        guard let data = defaults.data(forKey: key), let stored = try? JSONDecoder().decode(Stored.self, from: data) else { return nil }
        var profile = PublicProfile()
        profile.name = stored.name
        profile.photoUrl = stored.photoUrl
        // A build before owners were recorded saved the two fields alone: nobody was named.
        return SavedProfile(profile: profile, owner: stored.owner ?? ProfileOwner())
    }

    /// The saved profile, whoever it was set for: an empty one when the app cleared it and the
    /// server has not heard yet, or nil when nothing is saved.
    static func saved(in defaults: UserDefaults = .standard) -> PublicProfile? { record(in: defaults)?.profile }

    /// Nil forgets it altogether: the session then leaves `profile` out. `owner` is who it was
    /// set for.
    static func save(_ profile: PublicProfile?, owner: ProfileOwner = ProfileOwner(), in defaults: UserDefaults = .standard) {
        guard let profile, let data = try? JSONEncoder().encode(Stored(name: profile.name, photoUrl: profile.photoUrl, owner: owner)) else {
            defaults.removeObject(forKey: key)
            return
        }
        defaults.set(data, forKey: key)
    }

    /// What is written under `key`: the two fields where they always were, and the owner beside them.
    private struct Stored: Codable {
        var name: String?
        var photoUrl: String?
        var owner: ProfileOwner?
    }
}

/// Who a saved profile was set for. It is saved with the profile, so the next launch (which
/// starts with nobody named) can still tell that an `identify` is for someone else.
struct ProfileOwner: Codable, Equatable {
    enum Kind: String, Codable {
        /// Nobody was signed in.
        case signedOut
        /// The `userId` passed to `identify`.
        case user
        /// A sign-in whose user id the phone never sees: a Firebase token, or an identity token
        /// with no `userId` beside it. The phone cannot tell one such person from another.
        case unknown
    }

    var kind: Kind = .signedOut
    /// For `.user`.
    var userId: String?

    /// The same sign-in, as far as the phone can tell. Two `.unknown` owners always are.
    func matches(_ other: ProfileOwner) -> Bool { kind == other.kind && userId == other.userId }

    /// Whether a profile of this owner stays when `identify` names `next`. Someone who was not
    /// signed in keeps it through a sign-in; a user id keeps it only for the same user id; and
    /// one `.unknown` sign-in after another keeps it, since nothing here tells them apart.
    func passes(to next: ProfileOwner) -> Bool { kind == .signedOut || matches(next) }
}

struct SavedProfile: Equatable {
    var profile: PublicProfile
    var owner: ProfileOwner
}

enum PublicPhoto {
    /// The picture's size beside a name, in points. The Android SDK draws the same.
    static let size: CGFloat = 22

    /// The address when it is one this SDK will load: https, with a host, at most 500 characters
    /// (the server's limit). Anything else is no picture.
    static func https(_ raw: String?) -> String? {
        guard let raw = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty, raw.count <= 500,
              let parts = URLComponents(string: raw), parts.scheme?.lowercased() == "https",
              parts.host?.isEmpty == false else { return nil }
        return raw
    }

    static func url(_ raw: String?) -> URL? { https(raw).flatMap(URL.init(string:)) }
}

/// Fetches the small round pictures and keeps them ready. One loader serves every screen, so a
/// person's picture is downloaded and decoded once however many of their comments are on screen.
///
/// A picture is whatever its owner's app said it is, so three things are done with care:
/// - It may be huge (a 12 megapixel photo). It is decoded straight to the few pixels the circle
///   needs, never at full size.
/// - Its host was chosen by another user's app. The request goes out with no cookies and no saved
///   sign-ins, in a session of its own that keeps nothing on disk.
/// - It may not load. "This address has no picture" (the host answered with an error, or what
///   came back is not a picture) is remembered, so rows drawn again do not hold a place for it
///   twice. No connection, a timeout or a cancelled load is not remembered: the next row to show
///   it tries again. Both get another try when a session starts or the board refreshes (`retry`).
@MainActor
final class PhotoLoader: ObservableObject {
    static let shared = PhotoLoader()

    enum Outcome {
        case image(UIImage)
        /// The address has no picture: an HTTP error, or data that is not a picture.
        case missing
        /// It could not be asked: offline, timed out, cancelled.
        case unreachable
    }

    /// Goes up when pictures that failed get another try. A row that gave up in an earlier round
    /// holds its place and loads again.
    @Published private(set) var round = 0
    /// Addresses known to have no picture, until the next round.
    private(set) var missing: Set<String> = []
    /// Whether anything failed in this round: with nothing to try again, `retry` changes nothing.
    private var failures = false
    private let ready = NSCache<NSString, UIImage>()
    private var loading: [String: Task<Outcome, Never>] = [:]

    /// Where pictures come from. The demo host swaps it to reach its fixtures.
    var session = URLSession(configuration: PhotoLoader.configuration())
    /// Tests answer here instead of the network.
    var fetch: ((URL) async throws -> (Data, URLResponse))?

    init(fetch: ((URL) async throws -> (Data, URLResponse))? = nil) {
        self.fetch = fetch
        // A few bytes each (22 points square). The system also empties this when memory is short.
        ready.countLimit = 300
    }

    /// No cookies in or out, no saved sign-ins, nothing written to disk.
    static func configuration() -> URLSessionConfiguration {
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.httpCookieAcceptPolicy = .never
        config.urlCredentialStorage = nil
        config.timeoutIntervalForRequest = 20
        config.timeoutIntervalForResource = 60
        return config
    }

    private static func key(_ raw: String, _ side: Int) -> String { "\(side)|\(raw)" }

    /// The picture, when it is already here: drawn at once, with no placeholder first.
    func cached(_ raw: String, side: Int) -> UIImage? { ready.object(forKey: Self.key(raw, side) as NSString) }

    /// Whether a row keeps a circle for this address: it is one this SDK loads, it is not known
    /// to have no picture, and this row has not already failed to load it in this round
    /// (`failedIn` is the round in which it did, or nil).
    func holdsPlace(for raw: String?, failedIn: Int?) -> Bool {
        guard let raw, PublicPhoto.url(raw) != nil, !missing.contains(raw) else { return false }
        return failedIn != round
    }

    /// The picture at `raw`, `side` pixels across its shorter edge. Rows asking for the same one
    /// at the same moment share one download and one decode.
    func load(_ raw: String, side: Int) async -> Outcome {
        if let image = cached(raw, side: side) { return .image(image) }
        guard let url = PublicPhoto.url(raw), !missing.contains(raw) else { return .missing }
        let key = Self.key(raw, side)
        let task: Task<Outcome, Never>
        if let running = loading[key] {
            task = running
        } else {
            let fetch = self.fetch ?? { [session] url in try await session.data(from: url) }
            // Not a child of the row's own task: a row scrolled away must not cancel the others' load.
            task = Task.detached(priority: .utility) {
                do {
                    let (data, response) = try await fetch(url)
                    if let http = response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) { return .missing }
                    guard let image = PhotoLoader.thumbnail(data, side: side) else { return .missing }
                    return .image(image)
                } catch {
                    return .unreachable
                }
            }
            loading[key] = task
        }
        let outcome = await task.value
        loading[key] = nil
        switch outcome {
        case .image(let image): ready.setObject(image, forKey: key as NSString)
        case .missing: missing.insert(raw); failures = true
        case .unreachable: failures = true
        }
        return outcome
    }

    /// A session started or the board refreshed: the connection may be back and a picture may
    /// have been fixed, so everything that failed is tried again.
    func retry() {
        guard failures else { return }
        failures = false
        missing = []
        round += 1
    }

    /// Decodes `data` straight to a small picture whose shorter edge is `side` pixels (so it fills
    /// the circle after cropping), without ever holding the full-size image. A picture smaller
    /// than that is left as it is. Nil when the data is not a picture.
    nonisolated static func thumbnail(_ data: Data, side: Int) -> UIImage? {
        guard side > 0, let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
              CGImageSourceGetCount(source) > 0 else { return nil }
        // The thumbnail's limit is on the longer edge. A very long strip is capped at 4 to 1.
        var longest = Double(side)
        if let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
           let w = (info[kCGImagePropertyPixelWidth] as? NSNumber)?.doubleValue,
           let h = (info[kCGImagePropertyPixelHeight] as? NSNumber)?.doubleValue, w > 0, h > 0 {
            longest *= min(max(w, h) / min(w, h), 4)
        }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,   // a photo taken sideways stands upright
            kCGImageSourceShouldCacheImmediately: true,         // decoded here, off the main thread
            kCGImageSourceThumbnailMaxPixelSize: Int(longest.rounded(.up)),
        ]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        return UIImage(cgImage: image)
    }
}

/// Someone's picture before their name: a small circle, loaded from its address by `PhotoLoader`.
/// The circle is held while it loads, so the name does not move when the picture arrives. With no
/// picture, or one that does not load, it is nothing at all: the row looks as it did before
/// pictures existed.
struct AuthorPhoto: View {
    let url: String?
    let theme: ChatTheme
    var size: CGFloat = PublicPhoto.size
    @ObservedObject var loader = PhotoLoader.shared
    @Environment(\.displayScale) private var scale
    /// What the last load for this row gave: the picture, or nil in the round it failed in.
    @State private var result: (url: String, round: Int, image: UIImage?)?

    private struct Attempt: Hashable {
        let url: String
        let side: Int
        let round: Int
    }

    var body: some View {
        let mine = result.flatMap { $0.url == url ? $0 : nil }
        if let raw = url, loader.holdsPlace(for: raw, failedIn: mine.flatMap { $0.image == nil ? $0.round : nil }) {
            let side = Int((size * scale).rounded(.up))
            ZStack {
                if let image = mine?.image ?? loader.cached(raw, side: side) {
                    Image(uiImage: image).resizable().scaledToFill()
                } else {
                    theme.hairline
                }
            }
            .frame(width: size, height: size)
            .clipShape(Circle())
            .overlay(Circle().strokeBorder(theme.hairline, lineWidth: 0.5))
            .accessibilityHidden(true)
            .task(id: Attempt(url: raw, side: side, round: loader.round)) {
                let round = loader.round
                let outcome = await loader.load(raw, side: side)
                // The row went away while it loaded: it has nothing to draw, and it did not fail.
                guard !Task.isCancelled else { return }
                if case .image(let image) = outcome { result = (raw, round, image) } else { result = (raw, round, nil) }
            }
        }
    }
}

extension View {
    /// Centres a picture on the capitals of the text it shares a baseline-aligned row with.
    func centredOnText(_ style: UIFont.TextStyle) -> some View {
        alignmentGuide(.firstTextBaseline) { d in
            d[VerticalAlignment.center] + UIFont.preferredFont(forTextStyle: style).capHeight / 2
        }
    }
}
