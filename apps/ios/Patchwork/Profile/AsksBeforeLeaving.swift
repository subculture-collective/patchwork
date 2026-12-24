import SwiftUI

/// While there are unsaved edits, going back asks first. What was typed is kept nowhere else.
struct AsksBeforeLeaving: ViewModifier {
    let unsaved: Bool
    @State private var asking = false
    @Environment(\.dismiss) private var dismiss

    func body(content: Content) -> some View {
        content
            .modifier(HoldsWriting(typed: unsaved))
            // This also turns off the swipe that goes back.
            .navigationBarBackButtonHidden(unsaved)
            .toolbar {
                if unsaved {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("profile.leave.back") { asking = true }
                            .accessibilityIdentifier("profile.back")
                    }
                }
            }
            .alert(Text("profile.leave.title"), isPresented: $asking) {
                Button("profile.leave.discard", role: .destructive) { dismiss() }
                Button("profile.leave.stay", role: .cancel) {}
            } message: {
                Text("profile.leave.message")
            }
    }
}
