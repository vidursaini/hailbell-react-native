import Combine
import SwiftUI
import UIKit

// A push about a request on the Requests board. The server sends them when the team comments on a
// user's request or changes its status, when someone replies to their comment, and when a request
// they voted for is completed. It is an ordinary Hailbell push with one more field, the request's
// id: { "aps": { ... }, "hb": { "n": "rqn_...", "request": "req_..." } }.
//
// A tap opens the board on that request. `Hailbell.push.handle` and `Hailbell.handleNotification`
// both end up here, in `RequestPushRouter.tapped`.

/// Decides when a tapped request push opens, and what opens. A tap can arrive before there is
/// anything to open on: at a launch from the notification the app is not configured, has no
/// session and has no screen yet. So a tap is kept, one at a time, until all three are there.
@MainActor
final class RequestPushRouter {
    /// Where the session for the person using the app stands.
    enum Session: Equatable {
        /// `Hailbell.configure` has not run yet.
        case unconfigured
        /// A session was asked for and has not answered.
        case starting
        case live
        /// It failed (offline). The saved answer about the board is all there is.
        case down
    }

    private struct Tap {
        let requestId: String
        /// The person counter when it was tapped: a sign-out or another person since drops the tap.
        let generation: Int
        /// When it was tapped. A tap that could not open for `expiry` seconds is forgotten.
        let at: Date
        /// The window the notification was tapped in (iPad), when iOS said which.
        weak var scene: AnyObject?
        /// The wait for a slow session is over: it opens on what the phone has saved.
        var patienceOver = false
        /// How many times a screen was refused while the app was in front.
        var refused = 0
        let otherwise: () -> Void
    }

    var session: () -> Session = { .unconfigured }
    /// Whether the app's board is on, by the server's last answer or the copy saved on the phone.
    var boardOn: () -> Bool = { false }
    /// Goes up when the person using the app changes (`Hailbell.person`).
    var generation: () -> Int = { 0 }
    /// Whether the app is in front. Behind, a tap waits for it to come to the front.
    var inFront: () -> Bool = { true }
    /// Opens the board on a request, in the tapped window when there is one. False when the screen
    /// could not go up: nothing to present from yet, or UIKit was in the middle of another change.
    var open: (String, AnyObject?) -> Bool = { _, _ in false }
    var now: () -> Date = Date.init
    /// How long a tap waits for a session that is starting before it opens on what the phone has saved.
    var patience: TimeInterval = 4
    /// How long a tap is kept at all. An app that calls `configure` only after its own sign-in
    /// screen must not open a request minutes after the tap, over whatever the user is doing by then.
    var expiry: TimeInterval = 60
    /// A refused screen is tried again this much later, `retries` times, and then the tap is dropped.
    var retryEvery: TimeInterval = 0.3
    static let retries = 3
    /// Two reports of one tap this close together are one tap: an app may pass the same notification
    /// to `Hailbell.push.handle` and to `Hailbell.handleNotification`, or a push library reports it too.
    static let sameTap: TimeInterval = 2

    private var pending: Tap?
    private var last: (key: String, at: Date)?
    private var timer: Task<Void, Never>?
    private var retry: Task<Void, Never>?
    /// The waiting tap found the app not configured yet: its wait for the session starts at `configure`.
    private var waitedForConfigure = false

    init() {}

    /// The router of the SDK itself.
    convenience init(hailbell: Hailbell) {
        self.init()
        session = { [weak hailbell] in
            guard let hailbell, hailbell.client != nil else { return .unconfigured }
            return hailbell.sessionLive ? .live : hailbell.sessionDown ? .down : .starting
        }
        boardOn = { [weak hailbell] in hailbell?.requestsConfig != nil }
        generation = { [weak hailbell] in hailbell?.person ?? 0 }
        inFront = { Hailbell.canPresent() }
        open = { [weak hailbell] id, scene in hailbell?.openRequestFromPush(id, in: scene) ?? false }
        // A tap made while the app was still launching, or coming back from the background, opens
        // once the app is in front.
        NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.flush() }
        }
    }

    var isWaiting: Bool { pending != nil }

    /// A request push was tapped. `otherwise` runs instead of opening the board when the app's
    /// board turns out to be off: what a tap on any other Hailbell push does. It must not come back
    /// here with the same push: that would be this tap again, which is ignored.
    func tapped(requestId: String, notificationId: String?, scene: AnyObject? = nil, otherwise: @escaping () -> Void) {
        let key = "\(notificationId ?? "")|\(requestId)"
        if let last, last.key == key, now().timeIntervalSince(last.at) < Self.sameTap { return }
        last = (key, now())
        // The newest tap wins: one screen opens, for the notification the user tapped last.
        drop()
        pending = Tap(requestId: requestId, generation: generation(), at: now(), scene: scene, otherwise: otherwise)
        flush()
        if pending != nil { startPatience() }
    }

    /// A session was asked for. A tap that arrived before `configure` starts its wait for the
    /// session here, not at the tap: the time until `configure` is the app's, not the network's.
    func sessionAsked() {
        guard pending != nil, waitedForConfigure else { return }
        waitedForConfigure = false
        startPatience()
    }

    private func startPatience() {
        timer?.cancel()
        timer = nil
        guard patience > 0 else { return }
        let wait = UInt64(patience * 1_000_000_000)
        timer = Task { [weak self] in
            try? await Task.sleep(nanoseconds: wait)
            guard !Task.isCancelled else { return }
            self?.flush(patient: false)
        }
    }

    /// Opens the waiting tap if it can open now. Called when a session starts or fails, when the app
    /// comes to the front, when the wait for a slow session is over (`patient` false), and again
    /// shortly after a screen was refused.
    func flush(patient: Bool = true) {
        guard var tap = pending else { return }
        // Signed out, or another person signed in, since the tap: it was the last person's.
        guard tap.generation == generation() else { return drop() }
        // Too long ago: the user has moved on.
        guard now().timeIntervalSince(tap.at) < expiry else { return drop() }
        switch session() {
        case .unconfigured:
            waitedForConfigure = true
            return
        case .starting:
            if !patient {
                tap.patienceOver = true
                pending = tap
            }
            if !tap.patienceOver { return }
        case .live, .down: break
        }
        guard boardOn() else {
            drop()
            tap.otherwise()
            return
        }
        // Behind another app or still launching: `didBecomeActive` comes back here.
        guard inFront() else { return }
        if open(tap.requestId, tap.scene) { return drop() }
        // In front and still no screen: the app's first screen is not up yet, or the screen on top
        // is on its way in or out. That passes within a moment, so try again a few times.
        tap.refused += 1
        guard tap.refused <= Self.retries else { return drop() }
        pending = tap
        retry?.cancel()
        retry = nil
        guard retryEvery > 0 else { return }
        let wait = UInt64(retryEvery * 1_000_000_000)
        retry = Task { [weak self] in
            try? await Task.sleep(nanoseconds: wait)
            guard !Task.isCancelled else { return }
            self?.retry = nil
            self?.flush()
        }
    }

    /// The person using the app changed: nothing that was tapped before opens after it.
    func reset() {
        drop()
        last = nil
    }

    private func drop() {
        pending = nil
        waitedForConfigure = false
        timer?.cancel()
        timer = nil
        retry?.cancel()
        retry = nil
    }
}

extension Hailbell {
    /// Whether a screen can be presented now. Not while the app is still launching or coming back
    /// from the background: UIKit drops a presentation made then. Tests swap it.
    static var canPresent: () -> Bool = { UIApplication.shared.applicationState == .active }

    /// Opens the board on the request a push is about: a new screen, or the board that is already
    /// up moves to it. If the server then says the request is gone, its screen closes and the
    /// board's list stays, with a line that says why. False when nothing could be presented yet.
    /// `scene` is the window the notification was tapped in, when iOS said which (iPad).
    func openRequestFromPush(_ id: String, in scene: AnyObject? = nil) -> Bool {
        guard Self.canPresent() else { return false }
        goneWatch?.cancel()
        goneWatch = nil
        boardHost?.navigator.listInstead = nil
        guard show(surface: .requests, requestId: id, fromPush: true, in: scene), let host = boardHost, !host.dismissed else { return false }
        var sawLoading = false
        goneWatch = requests.$details.sink { [weak self, weak host] details in
            // `details` is the value about to be set; act once it is.
            guard let state = details[id] else {
                // It was merged into another request: the store has noted where and dropped this
                // one, and the screen follows to the other. Nothing is left to watch.
                if sawLoading, self?.requests.merged[id] != nil { Task { @MainActor in self?.stopGoneWatch(for: id) } }
                return
            }
            if state.gone {
                Task { @MainActor in self?.requestWasGone(id, on: host) }
            } else if state.loading {
                sawLoading = true
            } else if sawLoading {
                // It loaded, or failed for another reason: its own screen says so.
                Task { @MainActor in self?.stopGoneWatch(for: id) }
            }
        }
        watchedPush = id
        // The news the push was about: ask again even when this request is already on screen.
        Task { await requests.loadDetail(id) }
        return true
    }

    private func requestWasGone(_ id: String, on host: BoardHostingController?) {
        guard watchedPush == id else { return }
        stopGoneWatch(for: id)
        guard let host, !host.dismissed else { return }
        host.navigator.listInstead = id
        requests.notice = RequestsStore.Notice(text: L10n.text("requestGone"))
    }

    func stopGoneWatch(for id: String? = nil) {
        if let id, watchedPush != id { return }
        goneWatch?.cancel()
        goneWatch = nil
        watchedPush = nil
    }
}
