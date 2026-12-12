import SwiftUI
import UIKit

/// The Requests board, for apps that want to place it themselves: pushed in their own
/// NavigationStack, or as the root of a tab. It needs a NavigationStack around it (the app's own),
/// and pushes its screens there, so the app's tab bar stays in view.
///
///     NavigationStack {
///         HailbellRequestsView()
///     }
///
/// `Hailbell.shared.open()` shows the same board in a screen of its own. Requests is turned on per
/// app in the Hailbell dashboard; until then the board says it could not load.
public struct HailbellRequestsView: View {
    @ObservedObject private var hailbell = Hailbell.shared

    public init() {}

    public var body: some View {
        // Placed by the app, it has no moment of opening, so it follows the dashboard as it answers.
        let config = hailbell.requestsConfig
        RequestsBoard(store: hailbell.requests, chat: hailbell.chat, hailbell: hailbell,
                      label: config?.label, chatButton: config?.hasChat ?? true)
            .hailbellColorScheme()
    }
}

/// What `Hailbell.open` presents when Requests is on: a NavigationStack of its own around the board
/// or the chat, whichever the plan puts first, with a close button.
struct RequestsContainer: View {
    let launch: RequestsLaunch
    @ObservedObject var navigator: RequestsNavigator
    let close: () -> Void

    @State private var boardShown = false
    /// The board is being taken down by `open`, not by the back button: no tap for that.
    @State private var quietPop = false
    private let hailbell = Hailbell.shared

    var body: some View {
        NavigationStack {
            switch launch.root {
            case .board:
                RequestsBoard(store: hailbell.requests, chat: hailbell.chat, hailbell: hailbell, label: launch.label,
                              chatButton: launch.chatButton, initialRequestId: launch.requestId, navigator: navigator)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button { Haptics.tap(); close() } label: { Image(systemName: "xmark").fontWeight(.semibold) }
                                .accessibilityLabel(L10n.text("closeRequests"))
                        }
                    }
            case .chat:
                // The chat keeps its own header and close button; its Requests button pushes the board,
                // which has no chat button since the chat is one step back.
                ChatView(model: hailbell.chat,
                         chrome: ChatChrome(onRequests: launch.requestsButton ? { Haptics.tap(); boardShown = true } : nil,
                                            requestsLabel: launch.label, teamIntro: true))
                    .toolbar(.hidden, for: .navigationBar)
                    .navigationDestination(isPresented: $boardShown) {
                        RequestsBoard(store: hailbell.requests, chat: hailbell.chat, hailbell: hailbell, label: launch.label,
                                      chatButton: false, navigator: navigator)
                    }
                    .onReceive(navigator.$showBoard.dropFirst()) { _ in boardShown = true }
                    .onReceive(navigator.$popToRoot.dropFirst()) { _ in
                        if boardShown { quietPop = true }
                        boardShown = false
                    }
                    // Back from the board to the chat, by the bar's button or a swipe.
                    .onChange(of: boardShown) { shown in
                        guard !shown else { return }
                        if quietPop { quietPop = false } else { Haptics.tap() }
                    }
                    .onReceive(navigator.$pending) { wanted in
                        // A request to show: it lives on the board, so the board goes up first.
                        if case .detail = wanted, !boardShown { boardShown = true }
                    }
            }
        }
        .hailbellColorScheme()
    }
}

/// Hosts the container and notes when it has gone, so the next `open` presents a new one.
final class BoardHostingController: LookHostingController<RequestsContainer> {
    /// The plan it opened with. It keeps it for as long as it is up.
    private(set) var launch = RequestsLaunch.resolve(config: nil)
    private(set) var navigator = RequestsNavigator()
    private(set) var dismissed = false

    convenience init(launch: RequestsLaunch) {
        let navigator = RequestsNavigator()
        weak var me: BoardHostingController?
        self.init(rootView: RequestsContainer(launch: launch, navigator: navigator, close: { me?.dismiss(animated: true) }))
        self.launch = launch
        self.navigator = navigator
        me = self
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        // A sheet over it (a new request) hides it without dismissing it; only a real dismissal counts.
        if isBeingDismissed || presentingViewController == nil { dismissed = true }
    }
}
