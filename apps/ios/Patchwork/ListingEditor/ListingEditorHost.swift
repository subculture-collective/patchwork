import SwiftUI

/// The listing being edited, if any.
@MainActor @Observable
final class ListingEditing {
    var editor: ListingEditorModel?
    /// Goes up for a listing whose editor closed after the server answered a save, so its pages read it again.
    private(set) var changes: [String: Int] = [:]

    func open(_ uri: String, member: Member) {
        editor = ListingEditorModel(member: member, uri: uri)
    }

    func close() {
        if let editor, editor.stale { changes[editor.uri, default: 0] += 1 }
        editor = nil
    }
}

extension View {
    /// Puts the listing editor over everything under this view. No back swipe or tab leads away from it, so
    /// only its own button leaves it, and a page that is rebuilt underneath does not take it along.
    func listingEditorHost() -> some View { modifier(ListingEditorHost()) }
}

private struct ListingEditorHost: ViewModifier {
    @State private var editing = ListingEditing()
    @Environment(NativeAuth.self) private var auth
    @Environment(\.locale) private var locale

    func body(content: Content) -> some View {
        content
            .environment(editing)
            .fullScreenCover(item: $editing.editor) { model in
                ListingEditorView(model: model) { editing.close() }
                    .environment(\.locale, locale)
            }
            // A sign-out, an ended session or another person closes it and drops what was typed. A session that
            // cannot be checked right now keeps the same person, and so the text.
            .onChange(of: auth.member.map(ObjectIdentifier.init)) {
                if editing.editor?.member !== auth.member { editing.close() }
            }
    }
}
