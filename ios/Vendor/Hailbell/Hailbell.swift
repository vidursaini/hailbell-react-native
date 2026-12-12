import Combine
import SwiftUI
import UIKit

/// In-app support chat. Replies come from Discord or the Hailbell dashboard.
///
///     Hailbell.configure(appId: "app_...")
///     Hailbell.shared.open()
@MainActor
public final class Hailbell: ObservableObject {
    public static let shared = Hailbell()

    /// Replies the user has not read yet. Use it for a badge on your support button.
    @Published public private(set) var unreadCount = 0

    let chat = ChatModel()
    /// The Requests board's data (RequestsStore.swift).
    let requests = RequestsStore()
    /// What the dashboard chose for Requests: the server's last answer, or the copy saved on the
    /// phone until it answers. Nil is chat only.
    @Published private(set) var requestsConfig: RequestsConfig?
    private(set) var client: Client?
    private var identity = Identity()
    private var pushToken: (token: String, sandbox: Bool)?
    private var placements: [String] = []
    private var retryTask: Task<Void, Never>?
    private var retryDelay: UInt64 = 2
    /// Taps on pushes about a request, which wait for the session before they open (RequestPush.swift).
    lazy var requestPush = RequestPushRouter(hailbell: self)
    /// Follows a request a push opened until the server has answered for it.
    var goneWatch: AnyCancellable?
    /// The request that watch is for.
    var watchedPush: String?
    /// Where the session for whoever is here now stands: started, failed, or neither yet.
    private(set) var sessionLive = false
    var sessionDown = false { didSet { if sessionDown { nameSettled() } } }
    /// Whether the session for whoever is here now has said which name a request would show
    /// (`requestsConfig?.postAs`, where nil is "no name"). False from launch, and from a change of
    /// person, until that session answers: the new request form does not post meanwhile.
    private(set) var postNameKnown = false { didSet { if postNameKnown { nameSettled() } } }
    /// Posts waiting to learn that name.
    private var nameWaiters: [CheckedContinuation<Void, Never>] = []
    /// Goes up when the person using the app changes: a sign-out, another account, deleted data.
    /// A request push tapped before that is the last person's, and does not open (RequestPush.swift).
    private(set) var person = 0
    /// The chat of the Firebase user the last session was for. The SDK never sees a Firebase uid,
    /// so a different chat is how it learns that another Firebase user signed in.
    private var firebaseConversation: String?

    /// Opens a paywall when the user taps an offer you sent in the chat. Call `purchased` if they buy,
    /// so you can see which offers worked. With Superwall:
    ///
    ///     Hailbell.onPaywall = { placement, purchased in
    ///         let handler = PaywallPresentationHandler()
    ///         handler.onDismiss { _, result in if case .purchased = result { purchased() } }
    ///         Superwall.shared.register(placement: placement, handler: handler)
    ///     }
    public static var onPaywall: ((_ placement: String, _ purchased: @escaping () -> Void) -> Void)?

    /// Deprecated: set the photo in the dashboard instead (Profile, per app), which you can change
    /// without an app release. A photo bundled here shows only until the chat first hears from
    /// Hailbell, and after that only while the dashboard has no photo of its own for this app. It
    /// never shows once the app signs replies as the team, turns photos off, or picks a photo (or no
    /// photo) for this app in the dashboard.
    public static var teamPhoto: UIImage?

    /// After the customer's first message, the chat offers to turn on notifications if they're off,
    /// so they see the reply. Set to false if your app asks for notification permission itself.
    public static var asksForNotifications = true

    /// Whether Hailbell's screens (the chat, Requests and the bug report) are dark. Set it when your app
    /// has its own fixed look, so they match the app rather than the system: an always-dark app sets true.
    /// Nil (the default) leaves it to the dashboard's chat design when that says light or dark, and
    /// otherwise to the screen that opens Hailbell: its look at that moment, kept until Hailbell's screen closes.
    public static var darkMode: Bool?

    /// How `open()` puts its screen up. `.automatic` (the default) keeps the chat's page sheet for a
    /// chat-only app and covers the screen, with a close button, when Requests is on.
    public static var presentation: HailbellPresentation = .automatic

    /// When true, shaking the phone opens the report screen (see `reportBug()`). Off by default.
    public static var shakeToReport = false {
        didSet { if shakeToReport { ShakeDetector.install() } }
    }

    private init() {}

    /// Call once at launch, before anything else.
    public static func configure(appId: String, baseURL: URL = URL(string: "https://api.hailbell.com")!) {
        let hb = shared
        hb.client = Client(appId: appId, baseURL: baseURL, framework: framework)
        hb.chat.attach(to: hb)
        // The mode saved from the last session, so open() knows its first screen before the network answers.
        hb.requestsConfig = RequestsConfig.saved(appId: appId)
        let board = hb.requests.generation
        hb.requests.attach(appId: appId)
        // `identify` came first and named someone other than the saved board's owner.
        if hb.requests.generation != board { hb.personChanged() }
        hb.requests.api = { [weak hb] in hb?.client }
        hb.requests.reconnect = { [weak hb] in hb?.reconnectNow() }
        if shakeToReport { ShakeDetector.install() }
        Task { await hb.refreshSession() }
    }

    /// Tells Hailbell who the user is. Pass `identityToken` (an HS256 JWT from your backend, signed with
    /// the app's identity secret) to link the chat to the account across devices. Without it the name and
    /// email are shown to you but the chat stays tied to this install.
    public static func identify(userId: String? = nil, name: String? = nil, email: String? = nil, identityToken: String? = nil) {
        // Another account than the one in place, without reset() in between.
        let switched = shared.identity.firebaseIdToken != nil || (shared.identity.userId != nil && shared.identity.userId != userId)
        // Many apps call this each time they come to the front, for the person already here. The
        // name a request would show is still theirs, so the form keeps its switch.
        let samePerson = shared.identity.firebaseIdToken == nil && shared.identity.userId == userId && shared.identity.name == name
        shared.identity.userId = userId
        shared.identity.name = name
        shared.identity.email = email
        shared.identity.identityToken = identityToken
        shared.identity.firebaseIdToken = nil
        shared.firebaseConversation = nil
        shared.sessionStale()
        if !samePerson { shared.forgetName() }
        // A different user than the saved board's, without reset() in between: empty it as reset() does.
        let board = shared.requests.generation
        shared.requests.adopt(owner: userId)
        if switched || shared.requests.generation != board { shared.personChanged() }
        Task { await shared.refreshSession() }
    }

    /// Links the chat to a Firebase Auth user, so it follows them to a reinstall or a new phone. Hailbell
    /// checks the token against Google's keys and the Firebase project set in the dashboard's push
    /// settings, and the Firebase uid becomes the user's id. Pass a closure such as
    /// `{ try await Auth.auth().currentUser?.getIDToken() }`: ID tokens last an hour, so Hailbell asks
    /// for a fresh one each time it starts a session. Call `reset()` on sign-out.
    public static func identify(name: String? = nil, email: String? = nil, firebaseIdToken: @escaping () async throws -> String?) {
        // An account named by `identify(userId:)` is replaced by a Firebase one: another person.
        // One Firebase user after another can't be told apart here (the SDK sees only a token
        // closure); `sessionServed` tells them apart when the session answers.
        let switched = shared.identity.userId != nil || shared.identity.identityToken != nil
        // Called again with the same name, most likely for the Firebase user already here: the
        // switch stays on the form, but nothing posts until the session says whose name it is.
        let again = shared.identity.firebaseIdToken != nil && shared.identity.name == name
        shared.identity.userId = nil
        shared.identity.identityToken = nil
        shared.identity.name = name
        shared.identity.email = email
        shared.identity.firebaseIdToken = firebaseIdToken
        shared.sessionStale()
        shared.forgetName(keepShown: again)
        if switched { shared.personChanged() }
        Task { await shared.refreshSession() }
    }

    /// Extra context shown next to the conversation, e.g. ["plan": "free", "appVersion": "2.3"].
    public static func setMetadata(_ metadata: [String: String]) {
        shared.identity.metadata.merge(metadata) { _, new in new }
        Task { await shared.refreshSession() }
    }

    /// Clears the identity, for example on sign-out. The next session starts as this install's anonymous chat.
    public static func reset() {
        // An app may call this at every start while nobody is signed in. That changes nobody: a
        // request push tapped to open the app still opens. It is dropped when someone was signed
        // in, here or (by the saved board) when the app last ran.
        let someone = shared.identity.userId != nil || shared.identity.identityToken != nil
            || shared.identity.firebaseIdToken != nil || shared.requests.hasOwner
        shared.identity = Identity()
        shared.firebaseConversation = nil
        shared.sessionStale()
        shared.forgetName()
        shared.chat.reset()
        shared.requests.reset()
        if someone { shared.personChanged() }
        Task { await shared.refreshSession() }
    }

    /// Deletes this user's chat, images and details from Hailbell, for example when they delete their
    /// account in your app. It also clears `identify`, so the next session starts a fresh, empty,
    /// anonymous chat. Call `identify` again if the person stays signed in to a new account.
    public static func deleteData() async throws {
        guard let client = shared.client else { return }
        try await client.deleteData()
        // Forget who they were too. Otherwise the next session signs the same person straight back in
        // and recreates the contact, name and email that were just deleted.
        shared.identity = Identity(metadata: shared.identity.metadata)
        shared.firebaseConversation = nil
        shared.sessionStale()
        shared.forgetName()
        shared.chat.reset()
        shared.requests.reset()
        shared.personChanged()
        await shared.refreshSession()
    }

    /// Notes the screen the user is on, e.g. "Settings". A bug report carries the last 10, so you can
    /// see how they got there. Kept in memory only and sent only with a report the user chooses to send.
    public static func trackScreen(_ name: String) {
        shared.screens.add(name)
    }

    /// Opens the report screen, for a "Report a problem" button. It takes a screenshot of what is on
    /// screen first; the user can mark it up or remove it, and nothing is sent until they tap Send.
    /// The report lands in the chat like any other message, tagged as a bug report.
    public static func reportBug() {
        shared.presentReport()
    }

    /// Keeps a line from your app's own logging, such as "Restore tapped" or "Receipt check failed: 422".
    /// The last 50 lines stay in memory on the phone and go out only with a bug report the user chooses
    /// to send. Passwords, tokens, API keys and Bearer values in the line become "[redacted]", and
    /// addresses lose their query strings. Safe to call from any thread.
    public nonisolated static func log(_ message: String) {
        ReportLog.shared.log(message)
    }

    /// Notes a network request your app made, so a bug report shows the ones that failed. Only failures
    /// are kept (no answer, or a status of 400 or more), the last 10, in memory on the phone. Never the
    /// body or headers: the method, the address without its query string (secret-looking parts such as
    /// emails, tokens and long ids become ":redacted"), the status and the time. Call it after a
    /// URLSession request:
    ///
    ///     do {
    ///         let (data, response) = try await URLSession.shared.data(for: request)
    ///         Hailbell.logRequest(request, response: response, error: nil)
    ///     } catch {
    ///         Hailbell.logRequest(request, response: nil, error: error)
    ///         throw error
    ///     }
    public nonisolated static func logRequest(_ request: URLRequest, response: URLResponse?, error: Error?) {
        if let error = error as? URLError, error.code == .cancelled { return }
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        logRequest(method: request.httpMethod ?? "GET", url: request.url?.absoluteString ?? "", status: status)
    }

    /// The same, for requests made another way. `status` 0 means there was no answer (offline, timed out).
    public nonisolated static func logRequest(method: String, url: URL?, status: Int) {
        logRequest(method: method, url: url?.absoluteString ?? "", status: status)
    }

    /// The same, with the address as text.
    public nonisolated static func logRequest(method: String, url: String, status: Int) {
        ReportLog.shared.request(method: method, url: url, status: status)
    }

    /// This SDK's version. Sent with each session, so Hailbell knows the chat can show the button of a
    /// bug report request.
    public nonisolated static let sdkVersion = "1.9.0"

    /// What the app is built with: "native", "flutter" or "react-native". Sent with each session, so the
    /// inbox shows it next to the SDK version. The Flutter and React Native packages set it before
    /// `configure`; your app doesn't need to.
    public static var framework = "native"

    /// Records a signal such as "paywall_decline". Signals show next to the chat and drive nudges later.
    public static func track(_ event: String, properties: [String: String] = [:]) {
        Task { try? await shared.client?.track(event, properties: properties) }
    }

    /// The paywall placements an offer can open, so you can pick them by name in the dashboard and Discord.
    public static func setPaywallPlacements(_ placements: [String]) {
        shared.placements = placements
        Task { try? await shared.client?.reportPlacements(placements) }
    }

    /// Pass the token from `application(_:didRegisterForRemoteNotificationsWithDeviceToken:)`. Leave
    /// `sandbox` out to read it from the build: Xcode development builds get sandbox tokens, while App
    /// Store, TestFlight and ad hoc builds get production ones.
    public static func setPushToken(_ deviceToken: Data, sandbox: Bool? = nil) {
        let sandbox = sandbox ?? apnsSandbox
        let token = deviceToken.map { String(format: "%02x", $0) }.joined()
        shared.pushToken = (token, sandbox)
        Task {
            try? await shared.client?.registerPush(token: token, sandbox: sandbox)
            await HailbellPush.shared.subscribe(token: token, sandbox: sandbox)
        }
    }

    /// Call it with a tapped notification's `userInfo`. A chat reply opens the chat, and a push about
    /// a request on the Requests board opens the board on that request (the same as
    /// `Hailbell.push.handle`, so calling both for one tap opens it once). Returns true for those
    /// two, and false for every other notification, which is left to you.
    @discardableResult
    public static func handleNotification(_ userInfo: [AnyHashable: Any]) -> Bool {
        if userInfo["hailbell"] != nil {
            // A reply is in the chat, whichever screen the dashboard opens first.
            shared.show(surface: .chat)
            return true
        }
        // A campaign push stays with `Hailbell.push.handle`, as before.
        guard HailbellNotification(userInfo: userInfo)?.requestId != nil else { return false }
        return push.handle(userInfo: userInfo)
    }

    /// True when the app was signed with a development profile, or runs in the Simulator (which gets
    /// sandbox tokens but carries no profile). App Store builds carry no profile.
    static let apnsSandbox: Bool = {
        #if targetEnvironment(simulator)
        return true
        #else
        guard let url = Bundle.main.url(forResource: "embedded", withExtension: "mobileprovision"),
              let data = try? Data(contentsOf: url), let text = String(data: data, encoding: .isoLatin1) else { return false }
        return text.range(of: #"<key>aps-environment</key>\s*<string>development</string>"#, options: .regularExpression) != nil
        #endif
    }()

    /// Opens Hailbell over the top-most view controller. For a chat-only app that is the chat, as a
    /// page sheet. With Requests on in the dashboard it is the screen the dashboard puts first: the
    /// board of requests (with a button to the chat) or the chat (with a button to the board).
    ///
    /// With the chat already open, for example a reply tapped while the app was in the background
    /// with the chat on screen, it catches that chat up instead of stacking a second one on top.
    public func open() {
        show(surface: nil)
    }

    /// Opens one screen directly: `.requests` for the board, `.chat` for the chat. When the dashboard
    /// has that one off, the one that is on opens instead.
    public func open(_ surface: HailbellSurface) {
        show(surface: surface)
    }

    /// Opens the board on one request, for a push about it. Not part of the public API yet: reach it
    /// with `@_spi(HailbellInternal) import Hailbell`.
    @_spi(HailbellInternal) public func open(requestId: String) {
        show(surface: .requests, requestId: requestId)
    }

    /// Takes the server's answer about Requests and saves it for the next launch.
    func applyRequests(_ config: RequestsConfig?, appId: String, defaults: UserDefaults = .standard) {
        if requestsConfig != config { requestsConfig = config }
        postNameKnown = true
        RequestsConfig.save(config, appId: appId, in: defaults)
    }

    /// The screen while Requests is up, so a second `open` moves inside it instead of stacking another.
    weak var boardHost: BoardHostingController?

    /// False when there was no screen to present from, so nothing is up. `fromPush` is a tapped
    /// push, which can come back a moment later: it also answers false, without presenting, when
    /// the screen on top is on its way in or out, and when UIKit did not take the presentation.
    /// `scene` is the window (a `UIScene`) to present in, when the push said which.
    @discardableResult
    func show(surface: HailbellSurface?, requestId: String? = nil, fromPush: Bool = false, in scene: AnyObject? = nil) -> Bool {
        let launch = RequestsLaunch.resolve(config: requestsConfig, surface: surface, requestId: requestId)
        if let host = boardHost, !host.dismissed {
            // Already up: it keeps the plan it opened with, and only moves to what was asked for.
            host.navigator.go(to: launch, from: host.launch)
            chat.catchUp()
            return true
        }
        if launch.root == .chat, chat.isOnScreen {
            chat.catchUp()
            return true
        }
        guard let top = scene.flatMap(topViewControllerIn) ?? topViewController() else { return false }
        // UIKit refuses, or soon takes down, a screen presented from one that is leaving or arriving.
        if fromPush, top.isBeingDismissed || top.isBeingPresented { return false }
        let fullScreen = launch.fullScreen(Self.presentation)
        let host: UIViewController
        // Each is pinned to one look while it is up (Look.swift): the app's, the dashboard's, or
        // that of the screen it opens over. The sheet, its grabber and the status bar follow it too.
        if launch.board {
            let board = BoardHostingController(launch: launch)
            board.keepLook(of: top, chat: chat)
            boardHost = board
            host = board
        } else {
            let sheet = LookHostingController(rootView: HailbellChatView())
            sheet.keepLook(of: top, chat: chat)
            host = sheet
        }
        host.modalPresentationStyle = fullScreen ? .fullScreen : .pageSheet
        if !fullScreen, let sheet = host.sheetPresentationController {
            sheet.prefersGrabberVisible = true
            // Full height straight away: a shorter glass sheet turned solid with a visible jump when the keyboard came up.
            sheet.detents = [.large()]
        }
        present(host, top)
        if fromPush, !wasPresented(host) {
            if boardHost === host { boardHost = nil }
            return false
        }
        return true
    }

    /// Whether UIKit took a presentation: it sets this at once when it does. Tests swap it, since
    /// their `present` puts nothing up.
    var wasPresented: (UIViewController) -> Bool = { $0.presentingViewController != nil }

    /// Where the sheet goes in one window (iPad). Nil when that window has gone.
    var topViewControllerIn: (AnyObject) -> UIViewController? = { ($0 as? UIScene).flatMap(UIApplication.shared.topViewController(in:)) }

    /// Shows the chat sheet. Tests swap it to count presentations without a window.
    var present: (UIViewController, UIViewController) -> Void = { sheet, top in top.present(sheet, animated: true) }

    /// Where the sheet goes. Tests swap it, since their host has no window.
    var topViewController: () -> UIViewController? = { UIApplication.shared.topViewController }

    // MARK: bug reports

    /// The last screens passed to `trackScreen`.
    var screens = ScreenTrail()

    /// The report screen while it is up, so a second shake doesn't stack another one.
    weak var reportSheet: ReportHostingController?

    /// Takes the screenshot for a report. Tests swap it, since their host has no window.
    var captureScreen: () -> UIImage? = { UIApplication.shared.keyWindow?.hailbellSnapshot() }

    /// Screenshots what is on screen, then presents the report screen over everything else. From a bug
    /// report request in the chat there is no screenshot (it would show the chat); the user can add one
    /// from their photos.
    func presentReport(screenshot capture: Bool = true) {
        if let sheet = reportSheet, !sheet.dismissed { return }
        let screenshot = capture ? captureScreen() : nil
        guard let top = topViewController() else { return }
        let host = ReportHostingController(rootView: BugReportScreen(model: chat, screenshot: screenshot))
        host.modalPresentationStyle = .pageSheet
        host.keepLook(of: top, chat: chat)
        if let sheet = host.sheetPresentationController {
            sheet.prefersGrabberVisible = true
            sheet.detents = [.large()]
        }
        reportSheet = host
        present(host, top)
    }

    /// The device details sent with a report, from this build and phone.
    func reportDetails() -> [String: Any] {
        Self.reportDetails(info: Bundle.main.infoDictionary ?? [:], device: HailbellPush.model,
                           systemVersion: UIDevice.current.systemVersion, locale: Locale.current.identifier,
                           screens: screens.names, log: ReportLog.shared.snapshot())
    }

    /// The body's `report` object. Pure, so tests can check it without a device.
    nonisolated static func reportDetails(info: [String: Any], device: String, systemVersion: String,
                                          locale: String, screens: [String],
                                          log: (logs: [[String: Any]], requests: [[String: Any]]) = ([], [])) -> [String: Any] {
        var report: [String: Any] = ["device": device, "os": "iOS \(systemVersion)", "locale": locale, "screens": screens]
        if let v = info["CFBundleShortVersionString"] as? String { report["appVersion"] = v }
        if let v = info["CFBundleVersion"] as? String { report["build"] = v }
        if !log.logs.isEmpty { report["logs"] = log.logs }
        if !log.requests.isEmpty { report["requests"] = log.requests }
        return report
    }

    // MARK: internal

    private var sessionGeneration = 0

    /// Another person is using the app from here on: a request push tapped before this was the
    /// last person's, and the request a push opened is no longer followed.
    private func personChanged() {
        person += 1
        requestPush.reset()
        stopGoneWatch()
    }

    /// A session started, for this chat. With Firebase sign-in a different chat than the last
    /// session's means another Firebase user signed in without `reset()` in between.
    func sessionServed(conversationId: String) {
        guard identity.firebaseIdToken != nil else { return }
        if let had = firebaseConversation, had != conversationId { personChanged() }
        firebaseConversation = conversationId
    }

    /// Who is here may have changed: the name the board would post under was the last person's,
    /// so the form stops offering it and holds a post until the new session says whose it is now.
    /// `keepShown` leaves the switch on the form meanwhile, for a person who is very likely the same.
    private func forgetName(keepShown: Bool = false) {
        postNameKnown = false
        // A session answer still on its way was asked for the person before this one.
        sessionGeneration += 1
        if !keepShown, requestsConfig?.postAs != nil { requestsConfig = requestsConfig?.withoutName }
    }

    /// The first name a new request would show, or nil when it would show none. "Not known yet"
    /// is neither: this waits for the session of whoever is here now, so a request is never posted
    /// with a name because the answer about the name had not arrived. Throws the sentence to show
    /// when that session could not start, and asks for it again.
    func postName() async throws -> String? {
        while !postNameKnown {
            if sessionDown {
                reconnectNow()
                throw APIError(status: 0, message: L10n.text("requestsOffline"))
            }
            await withCheckedContinuation { nameWaiters.append($0) }
        }
        return requestsConfig?.postAs
    }

    /// The name is known, or the session failed: posts that were waiting look again.
    private func nameSettled() {
        let waiting = nameWaiters
        nameWaiters = []
        for waiter in waiting { waiter.resume() }
    }

    /// The identity changed, or a session is being asked for: the one in hand is not to be trusted.
    private func sessionStale() {
        sessionLive = false
        sessionDown = false
    }

    func setUnread(_ count: Int) {
        unreadCount = count
    }

    func refreshSession() async {
        guard let client else { return }
        // configure, setMetadata and identify each start a session, often in the same instant at launch.
        // Only the newest may win: an older anonymous session finishing last would send the signed-in
        // person's messages to the install's anonymous chat.
        sessionGeneration += 1
        let generation = sessionGeneration
        sessionStale()
        requestPush.sessionAsked()
        do {
            let session = try await client.startSession(identity: identity)
            guard generation == sessionGeneration else { return }
            client.token = session.token
            unreadCount = session.unread
            // A screen that is already up keeps the plan it opened with; this applies from the next open.
            applyRequests(session.requests, appId: client.appId)
            chat.sessionStarted(session)
            requests.sessionStarted()
            sessionServed(conversationId: session.conversationId)
            sessionLive = true
            // A request push tapped before this session: the board opens on it now.
            requestPush.flush()
            if let push = pushToken {
                try? await client.registerPush(token: push.token, sandbox: push.sandbox)
                await HailbellPush.shared.subscribe(token: push.token, sandbox: push.sandbox)
            }
            if !placements.isEmpty { try? await client.reportPlacements(placements) }
            retryDelay = 2
        } catch {
            guard generation == sessionGeneration else { return }
            chat.failed(error)
            requests.sessionFailed()
            sessionDown = true
            // Offline: a tapped request push still opens, on what the phone has saved.
            requestPush.flush()
            scheduleRetry(after: error)
        }
    }

    /// The chat opened while offline: try now instead of waiting for the next retry.
    func reconnectNow() {
        retryTask?.cancel()
        retryTask = nil
        retryDelay = 2
        Task { await refreshSession() }
    }

    /// Offline or the server is down: try again after 2, 4, 8… up to 60 seconds. A request the server
    /// refused (a wrong App ID, a blocked user) is not retried.
    private func scheduleRetry(after error: Error) {
        if let api = error as? APIError, (400..<500).contains(api.status), api.status != 408, api.status != 429 { return }
        guard retryTask == nil else { return }
        let delay = retryDelay
        retryDelay = min(retryDelay * 2, 60)
        retryTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: delay * 1_000_000_000)
            guard let self, !Task.isCancelled else { return }
            self.retryTask = nil
            await self.refreshSession()
        }
    }
}

struct Identity {
    var userId: String?
    var name: String?
    var email: String?
    var identityToken: String?
    /// Fetches a current Firebase ID token for each session. Nil when the app doesn't use Firebase Auth.
    var firebaseIdToken: (() async throws -> String?)?
    var metadata: [String: String] = [:]
}

/// The chat screen, for apps that want to place it themselves (in a NavigationStack, a tab, a sheet).
/// For the Requests board, see `HailbellRequestsView`.
public struct HailbellChatView: View {
    public init() {}
    public var body: some View {
        ChatView(model: Hailbell.shared.chat).hailbellColorScheme()
    }
}

extension UIApplication {
    var topViewController: UIViewController? {
        var top = keyWindow?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top
    }

    /// The screen on top in one window scene. Nil when the scene is gone or has no window.
    func topViewController(in scene: UIScene) -> UIViewController? {
        guard let scene = scene as? UIWindowScene, scene.activationState != .unattached else { return nil }
        var top = (scene.windows.first { $0.isKeyWindow } ?? scene.windows.first)?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top
    }

    /// The key window of the scene in front.
    var keyWindow: UIWindow? {
        let scene = connectedScenes.compactMap { $0 as? UIWindowScene }.first { $0.activationState == .foregroundActive }
            ?? connectedScenes.compactMap { $0 as? UIWindowScene }.first
        return scene?.windows.first { $0.isKeyWindow }
    }
}

/// The last 10 screens the app reported, oldest first. Repeats in a row count once.
struct ScreenTrail {
    static let limit = 10
    private(set) var names: [String] = []

    mutating func add(_ name: String) {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed != names.last else { return }
        names.append(trimmed)
        if names.count > Self.limit { names.removeFirst(names.count - Self.limit) }
    }

    mutating func reset() { names = [] }
}
