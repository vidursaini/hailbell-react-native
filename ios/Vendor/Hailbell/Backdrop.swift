import SwiftUI

/// The background gradient set in the dashboard: from `background` to `backgroundEnd`, at a CSS
/// `linear-gradient` angle (180 runs top to bottom, 90 left to right, 135 top-left to bottom-right).
struct ThemeGradient: Equatable {
    let start: Color
    let end: Color
    /// Degrees, 0...359.
    let angle: Double

    static let defaultAngle = 180.0

    /// Nil unless both colours are good "#rrggbb" values: one colour alone is the solid background.
    init?(_ palette: Appearance.Palette?) {
        guard let start = Color(hex: palette?.background), let end = Color(hex: palette?.backgroundEnd?.value) else { return nil }
        self.start = start
        self.end = end
        angle = Self.angle(palette?.backgroundAngle?.value)
    }

    /// A whole number from 0 to 359. Anything else (absent, a fraction, out of range) is 180.
    static func angle(_ raw: Double?) -> Double {
        guard let raw, raw.isFinite, raw == raw.rounded(), (0...359).contains(raw) else { return defaultAngle }
        return raw
    }

    /// Where the gradient starts and ends across `rect`, the way CSS draws it: along a line through
    /// the centre, long enough that the corners get exactly the first and the last colour.
    func line(in rect: CGRect) -> (from: CGPoint, to: CGPoint) {
        let radians = angle * .pi / 180
        let dx = sin(radians), dy = -cos(radians)
        let half = (abs(rect.width * dx) + abs(rect.height * dy)) / 2
        return (CGPoint(x: rect.midX - dx * half, y: rect.midY - dy * half),
                CGPoint(x: rect.midX + dx * half, y: rect.midY + dy * half))
    }

    /// The same two points for a piece of the screen (`rect`, inside `whole`), in that piece's own
    /// 0...1 space. They may lie outside it: the piece shows only its part of the gradient.
    func unitPoints(for rect: CGRect, of whole: CGRect) -> (from: UnitPoint, to: UnitPoint) {
        let ends = line(in: whole)
        let w = max(rect.width, 1), h = max(rect.height, 1)
        return (UnitPoint(x: (ends.from.x - rect.minX) / w, y: (ends.from.y - rect.minY) / h),
                UnitPoint(x: (ends.to.x - rect.minX) / w, y: (ends.to.y - rect.minY) / h))
    }

    /// How far the whole screen's gradient is moved, from a bar's own corner, to lie where the
    /// screen painted it.
    static func shift(of whole: CGRect, for rect: CGRect) -> CGSize {
        CGSize(width: whole.minX - rect.minX, height: whole.minY - rect.minY)
    }

    /// Paints `rect` with its part of the gradient that covers `whole`, so a bar drawn over the
    /// screen continues the screen's gradient instead of starting one of its own.
    func fill(_ rect: CGRect, of whole: CGRect) -> LinearGradient {
        let points = unitPoints(for: rect, of: whole)
        return LinearGradient(colors: [start, end], startPoint: points.from, endPoint: points.to)
    }
}

private struct BackdropFrameKey: EnvironmentKey {
    static let defaultValue = CGRect.zero
}

extension EnvironmentValues {
    /// Where the screen's gradient is painted, in the window's coordinates. Empty until measured,
    /// and always empty for a solid background.
    var hailbellBackdrop: CGRect {
        get { self[BackdropFrameKey.self] }
        set { self[BackdropFrameKey.self] = newValue }
    }
}

/// What a screen is painted with, behind everything and out to the screen's edges: the solid
/// background, or one gradient when the dashboard set a second colour.
private struct BackdropModifier: ViewModifier {
    let theme: ChatTheme
    @Environment(\.colorScheme) private var scheme
    @State private var frame = CGRect.zero
    /// The top of the content, under the navigation bar.
    @State private var contentTop: CGFloat = 0

    func body(content: Content) -> some View {
        if let background = Hailbell.supportBackground {
            content.environment(\.hailbellBackdrop, frame)
                .toolbarBackground(.hidden, for: .navigationBar)
                .background {
                    GeometryReader { geo in
                        let rect = geo.frame(in: .global)
                        background(scheme == .dark)
                            .frame(width: rect.width, height: rect.height)
                            .accessibilityHidden(true).allowsHitTesting(false)
                            .onAppear { frame = rect }
                            .onChange(of: rect) { frame = $0 }
                    }.ignoresSafeArea()
                }
        } else if let gradient = theme.gradient {
            bar(content.environment(\.hailbellBackdrop, frame), gradient)
                .background {
                    GeometryReader { geo in
                        let rect = geo.frame(in: .global)
                        gradient.fill(rect, of: rect)
                            .onAppear { frame = rect }
                            .onChange(of: rect) { frame = $0 }
                    }
                    .ignoresSafeArea()
                }
        } else {
            content.background(theme.surface.ignoresSafeArea())
        }
    }

    /// Before iOS 26 a navigation bar turns into a grey material once content scrolls under it.
    /// Over a gradient it gets its own part of the gradient instead. From iOS 26 the bar is clear.
    @ViewBuilder
    private func bar(_ content: some View, _ gradient: ThemeGradient) -> some View {
        if #available(iOS 26.0, *) {
            content
        } else {
            let rect = CGRect(x: frame.minX, y: frame.minY, width: frame.width, height: max(0, contentTop - frame.minY))
            content
                .background {
                    GeometryReader { geo in
                        let top = geo.frame(in: .global).minY
                        Color.clear
                            .onAppear { contentTop = top }
                            .onChange(of: top) { contentTop = $0 }
                    }
                }
                .toolbarBackground(frame.isEmpty || rect.isEmpty ? AnyShapeStyle(gradient.start) : AnyShapeStyle(gradient.fill(rect, of: frame)),
                                   for: .navigationBar)
        }
    }
}

/// The fill of a bar that content scrolls under (a composer, a header): the solid background, or
/// that bar's own part of the screen's gradient, so it never shows as a band of another colour.
struct SurfaceBand: View {
    let theme: ChatTheme
    @Environment(\.colorScheme) private var scheme
    @Environment(\.hailbellBackdrop) private var backdrop

    var body: some View {
        if Hailbell.supportBackground != nil || theme.gradient != nil {
            GeometryReader { geo in
                // Clear until the screen is measured: the gradient behind shows through meanwhile.
                if !backdrop.isEmpty {
                    // The whole screen's gradient, shifted so it lies exactly over the one behind,
                    // with only this bar's part showing. A shift animates in step with the bar when
                    // the keyboard moves it, so the two stay one colour at every frame; a gradient
                    // of the bar's own size, restarted for each new position, did not.
                    let shift = ThemeGradient.shift(of: backdrop, for: geo.frame(in: .global))
                    Group {
                        if let background = Hailbell.supportBackground {
                            background(scheme == .dark).accessibilityHidden(true).allowsHitTesting(false)
                        } else if let gradient = theme.gradient {
                            gradient.fill(backdrop, of: backdrop)
                        }
                    }
                        .frame(width: backdrop.width, height: backdrop.height)
                        .offset(shift)
                        .frame(width: geo.size.width, height: geo.size.height, alignment: .topLeading)
                        .clipped()
                }
            }
        } else {
            theme.surface
        }
    }
}

extension View {
    /// Paints the screen's background: see `BackdropModifier`.
    func hailbellBackdrop(_ theme: ChatTheme) -> some View {
        modifier(BackdropModifier(theme: theme))
    }
}
