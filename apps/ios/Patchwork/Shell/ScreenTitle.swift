import SwiftUI

extension View {
    /// The title of a screen that can stay open while the app's language changes. SwiftUI keeps showing the old
    /// words of a title given as a key.
    func screenTitle(_ words: String.LocalizationValue) -> some View { modifier(ScreenTitle(words: words)) }
}

private struct ScreenTitle: ViewModifier {
    let words: String.LocalizationValue
    @Environment(\.locale) private var locale

    func body(content: Content) -> some View {
        content.navigationTitle(Text(verbatim: String(localized: LocalizedStringResource(words, locale: locale))))
    }
}
