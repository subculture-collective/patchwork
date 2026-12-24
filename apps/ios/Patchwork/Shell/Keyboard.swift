import SwiftUI

/// Puts the keyboard away. iOS gives a text field the keyboard back when a question over the screen closes,
/// and scrolls to that field, so a button that asks first calls this.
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
