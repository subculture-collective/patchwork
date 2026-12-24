import SwiftUI
import UIKit

/// The open screens where something may have been typed. A screen counts for as long as it exists, also while another
/// one is over it or another tab is in front.
@MainActor
enum OpenWriting {
    final class Screen { var typed = false }

    private static let screens = NSHashTable<Screen>.weakObjects()

    static func add(_ screen: Screen) { screens.add(screen) }

    /// Whether leaving everything that is open could lose something. A sheet or cover always counts.
    static var any: Bool {
        screens.allObjects.contains { $0.typed } || window?.rootViewController?.presentedViewController != nil
    }

    fileprivate static var scene: UIWindowScene? {
        UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
    }

    private static var window: UIWindow? { scene?.windows.first { $0.windowLevel == .normal } }
}

/// Marks a screen as one where something may have been typed.
struct HoldsWriting: ViewModifier {
    let typed: Bool
    @State private var screen = OpenWriting.Screen()

    func body(content: Content) -> some View {
        content
            .onAppear {
                screen.typed = typed
                OpenWriting.add(screen)
            }
            .onChange(of: typed) { screen.typed = typed }
    }
}

/// Asks before a link or notification closes what is open. It has a window of its own, because a sheet can be open,
/// and the app's screens cannot ask anything above that.
@MainActor
enum LeaveQuestion {
    private static var window: UIWindow?

    static func ask(_ locale: Locale, open: @escaping () -> Void, stay: @escaping () -> Void) {
        guard window == nil, let scene = OpenWriting.scene else { return }
        let words = { (key: String.LocalizationValue) in String(localized: LocalizedStringResource(key, locale: locale)) }
        let alert = UIAlertController(title: words("links.leaveTitle"), message: words("links.leaveText"),
                                      preferredStyle: .alert)
        let answer = { (title: String, style: UIAlertAction.Style, then: @escaping () -> Void) in
            alert.addAction(UIAlertAction(title: title, style: style) { _ in
                window?.isHidden = true
                window = nil
                then()
            })
        }
        answer(words("links.leaveStay"), .cancel, stay)
        answer(words("links.leaveOpen"), .destructive, open)
        let over = UIWindow(windowScene: scene)
        over.windowLevel = .alert
        over.rootViewController = UIViewController()
        over.makeKeyAndVisible()
        window = over
        over.rootViewController?.present(alert, animated: true)
    }
}
