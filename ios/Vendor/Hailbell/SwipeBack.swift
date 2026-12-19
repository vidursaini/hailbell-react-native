import SwiftUI
import UIKit

extension View {
    /// Keeps the system's swipe from the left edge working on a pushed screen that hides the
    /// navigation bar. SwiftUI turns that swipe off together with the bar, so the chat opened from
    /// the Requests board (which draws its own header with a back button) could only be left with
    /// the button. Only while this screen is on top: the screens around it keep the stack's own rules.
    func keepsSwipeBack() -> some View {
        background(SwipeBackEnabler().frame(width: 0, height: 0).accessibilityHidden(true))
    }
}

/// An empty view controller inside the screen. It finds the navigation controller the screen was
/// pushed in, the app's own or the SDK's, and lends its edge swipe a delegate that lets it begin
/// whenever there is a screen to go back to. The delegate that was there goes back when the screen
/// leaves (as the swipe starts, or by the back button), and is lent again if a swipe is cancelled.
struct SwipeBackEnabler: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> Controller { Controller() }
    func updateUIViewController(_ controller: Controller, context: Context) {}

    final class Controller: UIViewController, UIGestureRecognizerDelegate {
        private weak var lentTo: UINavigationController?
        private weak var previous: (any UIGestureRecognizerDelegate)?
        private var wasEnabled = true

        override func loadView() {
            view = UIView(frame: .zero)
            view.isUserInteractionEnabled = false
        }

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            lend()
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            giveBack()
        }

        private func lend() {
            guard lentTo == nil, let nav = navigationController, nav.viewControllers.count > 1,
                  let swipe = nav.interactivePopGestureRecognizer else { return }
            previous = swipe.delegate
            wasEnabled = swipe.isEnabled
            swipe.delegate = self
            swipe.isEnabled = true
            lentTo = nav
        }

        private func giveBack() {
            guard let nav = lentTo, let swipe = nav.interactivePopGestureRecognizer else { return }
            if swipe.delegate === self { swipe.delegate = previous }
            swipe.isEnabled = wasEnabled
            lentTo = nil
            previous = nil
        }

        // Only with a screen to go back to, and not while one is already sliding: a swipe begun on
        // the first screen, or during a push, leaves the stack stuck.
        func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
            guard let nav = lentTo else { return false }
            return nav.viewControllers.count > 1 && nav.transitionCoordinator == nil
        }
    }
}
