import SwiftUI

/// "Save resource" on a listing.
struct SaveListing: View {
    let uri: String

    var body: some View {
        SaveRows(title: "saved.saveResource", identifier: "saved.save.resource") { .resource(uri) }
    }
}

/// "Save search" above the results for public resources, with what of the search would not be kept.
struct SaveSearch: View {
    let browser: DiscoveryBrowser

    var body: some View {
        let (query, position, repository) = (browser.applied, browser.position, browser.repository)
        var notes: [String] = []
        if position != nil { notes.append("saved.positionNote") }
        if !query.status.isEmpty || query.dataset != .all { notes.append("saved.filtersNotKept") }
        return SaveRows(title: "saved.saveSearch", identifier: "saved.save.search", notes: notes) {
            let places = try await repository.places()
            return try .search(query.savedSearch(position: position) { places })
        }
    }
}

/// The rows of one Save button. Saved items belong to an account, so a visitor is told that and can
/// sign in over this screen.
private struct SaveRows: View {
    let title: LocalizedStringKey
    let identifier: String
    var notes: [String] = []
    let input: @MainActor () async throws -> SaveInput
    // Not private: that would make the memberwise initializer private too.
    @Environment(NativeAuth.self) var auth
    @Environment(\.locale) var locale
    @State var control = SaveControl()
    @State var asking = false

    private var member: Member? { auth.state.phase == .ready ? auth.member : nil }

    var body: some View {
        help
        button(identifier: identifier)
            .sheet(isPresented: $asking) { sheet.environment(\.locale, locale) }
            // Someone else who signs in has saved nothing here.
            .onChange(of: member.map(ObjectIdentifier.init)) { control = SaveControl() }
            .onChange(of: control.message) { _, message in
                guard let message else { return }
                let words = LocalizedStringResource(String.LocalizationValue(message), locale: locale)
                AccessibilityNotification.Announcement(String(localized: words)).post()
            }
        result(identifier: "saved.save.message")
    }

    /// Only a member saves anything, so only they need to know what a save keeps.
    @ViewBuilder private var help: some View {
        if member != nil {
            ForEach(notes, id: \.self) {
                Text(LocalizedStringKey($0)).font(.footnote).accessibilityIdentifier($0)
            }
        }
    }

    private func button(identifier: String) -> some View {
        Button {
            if let member { control.save(input, with: SavedAPI(member: member.api)) } else { asking = true }
        } label: {
            Text(control.saved ? "saved.saved" : title)
        }
        .disabled(control.busy || control.saved)
        .accessibilityIdentifier(identifier)
    }

    @ViewBuilder private func result(identifier: String) -> some View {
        if let message = control.message {
            Text(LocalizedStringKey(message)).accessibilityIdentifier(identifier)
        }
    }

    private var sheet: some View {
        NavigationStack {
            List {
                if member != nil {
                    help
                    button(identifier: "saved.sheet.save")
                    result(identifier: "saved.sheet.message")
                } else {
                    Text("saved.signIn").accessibilityIdentifier("saved.signIn")
                    AuthSections()
                }
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("posting.sheetClose") { asking = false }.accessibilityIdentifier("saved.sheetClose")
                }
            }
        }
    }
}
