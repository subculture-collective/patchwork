import SwiftUI

/// Puts the keyboard away. iOS gives a text field the keyboard back when a question over the screen closes or
/// the field is no longer disabled, and scrolls to that field. A button that asks or sends calls this first.
@MainActor func closeKeyboard() {
    UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
}

extension ScrollViewProxy {
    /// Shows the row "top", where a screen says what became of a change. The person was further down.
    @MainActor func showTop() {
        closeKeyboard()
        scrollTo("top", anchor: .top)
    }
}
