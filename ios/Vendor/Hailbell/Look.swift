import Combine
import SwiftUI
import UIKit

/// Whether an SDK screen is light or dark. In order:
/// 1. the app's own code (`Hailbell.darkMode`);
/// 2. the dashboard's `appearance.scheme`, when it is "light" or "dark";
/// 3. the opening screen’s local override, or live window traits in automatic mode.
///
/// The third matters for an app that is always dark on a phone set to light. A full-screen
/// presentation takes the app's screen away, the window goes back to the phone's light look, and a
/// screen that followed the window would turn white a moment after it opened.
enum HailbellLook {
    /// What the app or the dashboard fixed: true is dark, false is light, nil is no opinion.
    static func fixed(app: Bool?, dashboard: String?) -> Bool? {
        if let app { return app }
        switch dashboard {
        case "dark": return true
        case "light": return false
        default: return nil   // "auto", absent, or a word this SDK does not know
        }
    }

    /// The style a presented screen is pinned to. `opener` is the look of the screen it opened over.
    static func style(app: Bool?, dashboard: String?, opener: UIUserInterfaceStyle) -> UIUserInterfaceStyle {
        if let dark = fixed(app: app, dashboard: dashboard) { return dark ? .dark : .light }
        return opener
    }
}

/// Hosts a screen the SDK presents. The sheet, its
/// grabber, the bars and the status bar follow it too, not only the SwiftUI content.
class LookHostingController<Content: View>: UIHostingController<Content> {
    /// Unspecified lets UIKit propagate live window changes, including to presented sheets.
    private(set) var openerStyle: UIUserInterfaceStyle = .unspecified
    private var watch: AnyCancellable?

    /// Call before presenting. `opener` is the screen it is presented from.
    func keepLook(of opener: UIViewController, chat: ChatModel) {
        keepLook(opener: Self.sourceStyle(of: opener), appearance: chat.appearance,
                 changes: chat.$appearance.dropFirst().eraseToAnyPublisher())
    }

    private static func sourceStyle(of opener: UIViewController) -> UIUserInterfaceStyle {
        // An explicit controller override must survive presentation even when it happens
        // to match the window today. A local SwiftUI preference can also differ from it.
        let current = opener.traitCollection.userInterfaceStyle
        var controller: UIViewController? = opener
        while let source = controller {
            if source.overrideUserInterfaceStyle != .unspecified { return current }
            controller = source.parent
        }
        guard let window = opener.viewIfLoaded?.window else { return current }
        return current == window.traitCollection.userInterfaceStyle ? .unspecified : current
    }

    /// The same, from its parts. `changes` is every later appearance: the dashboard's choice can
    /// arrive with the first session, after the screen is already up.
    func keepLook(opener: UIUserInterfaceStyle, appearance: Appearance, changes: AnyPublisher<Appearance, Never>) {
        openerStyle = opener
        applyLook(appearance)
        watch = changes.sink { [weak self] in self?.applyLook($0) }
    }

    /// UIKit gives a sheet that rises from a screen (the new request form, the photo picker) the
    /// window's look, not that screen's. Over a pinned screen it takes the pinned look instead.
    override func present(_ viewControllerToPresent: UIViewController, animated flag: Bool, completion: (() -> Void)? = nil) {
        if viewControllerToPresent.overrideUserInterfaceStyle == .unspecified {
            viewControllerToPresent.overrideUserInterfaceStyle = overrideUserInterfaceStyle
        }
        super.present(viewControllerToPresent, animated: flag, completion: completion)
    }

    private func applyLook(_ appearance: Appearance) {
        let style = HailbellLook.style(app: Hailbell.darkMode, dashboard: appearance.scheme?.value, opener: openerStyle)
        if overrideUserInterfaceStyle != style { overrideUserInterfaceStyle = style }
    }
}

/// The fixed look for the SwiftUI content, when the app or the dashboard chose one. With neither,
/// the view keeps following what is around it: the host screen for one the SDK presents, the app's
/// own hierarchy for a view the app placed itself.
private struct LookModifier: ViewModifier {
    @ObservedObject var chat: ChatModel
    @Environment(\.colorScheme) private var around

    func body(content: Content) -> some View {
        let fixed = HailbellLook.fixed(app: Hailbell.darkMode, dashboard: chat.appearance.scheme?.value)
        content.environment(\.colorScheme, fixed.map { $0 ? .dark : .light } ?? around)
    }
}

/// Gives a sheet the look of the screen it rose from, from inside the sheet. UIKit hands a sheet
/// the window's look, and `LookHostingController.present` only corrects that when SwiftUI presents
/// through that very controller. This sits in the sheet's own content, finds the controller the
/// sheet was presented in, and pins it, whoever presented it: so the form over a pinned board, the
/// form over a board the app placed itself (`HailbellRequestsView`), and a form that is already up
/// when the dashboard's choice arrives all match the board behind them.
struct SheetLook: UIViewRepresentable {
    let style: UIUserInterfaceStyle

    func makeUIView(context: Context) -> Pin {
        let pin = Pin()
        pin.isUserInteractionEnabled = false
        pin.isHidden = true
        pin.style = style
        return pin
    }

    func updateUIView(_ pin: Pin, context: Context) {
        pin.style = style
    }

    final class Pin: UIView {
        var style: UIUserInterfaceStyle = .unspecified { didSet { apply() } }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            apply()
        }

        /// The controller at the top of the hierarchy this view is in: for a sheet's content, the
        /// one that was presented.
        var sheet: UIViewController? {
            var responder: UIResponder? = self
            while let next = responder, !(next is UIViewController) { responder = next.next }
            guard var top = responder as? UIViewController else { return nil }
            while let parent = top.parent { top = parent }
            return top
        }

        func apply() {
            guard style != .unspecified, let sheet, sheet.overrideUserInterfaceStyle != style else { return }
            sheet.overrideUserInterfaceStyle = style
        }
    }
}

extension View {
    /// For the content of a sheet: the whole sheet takes `scheme`, the look of the screen it rose from.
    func hailbellSheetLook(_ scheme: ColorScheme) -> some View {
        background(SheetLook(style: scheme == .dark ? .dark : .light))
            .environment(\.colorScheme, scheme)
    }

    /// Light or dark as the app (`Hailbell.darkMode`) or the dashboard fixed it.
    @MainActor
    func hailbellColorScheme() -> some View {
        modifier(LookModifier(chat: Hailbell.shared.chat))
    }
}
