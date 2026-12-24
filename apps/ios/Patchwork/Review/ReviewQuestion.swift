import SwiftUI

/// Asks before something is decided, and says what it does. What it shows is private.
struct ReviewQuestion<Content: View>: View {
    let title, yes: LocalizedStringKey
    /// The answer is on its way, so it cannot be taken back.
    let sending: Bool
    var waiting = false
    let cancel, confirm: () -> Void
    @ViewBuilder let content: Content

    var body: some View {
        NavigationStack {
            List {
                content
                Section {
                    if sending { ProgressView { Text("moderation.sending") } }
                    Button(yes, action: confirm)
                        .disabled(sending || waiting)
                        .accessibilityIdentifier("review.confirm")
                }
            }
            .navigationTitle(Text(title))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("groups.cancel", action: cancel)
                        .disabled(sending)
                        .accessibilityIdentifier("review.cancel")
                }
            }
        }
        .interactiveDismissDisabled(sending)
        .coveredInAppSwitcher()
    }
}

/// A name and its value, read out together.
struct Fact: View {
    let name: LocalizedStringKey
    let value: Text

    init(_ name: LocalizedStringKey, _ value: Text) { (self.name, self.value) = (name, value) }

    /// `words` is a catalog key.
    init(_ name: LocalizedStringKey, words: String) { self.init(name, Text(LocalizedStringKey(words))) }

    init(_ name: LocalizedStringKey, verbatim: String) { self.init(name, Text(verbatim: verbatim)) }

    var body: some View {
        VStack(alignment: .leading) {
            Text(name).font(.subheadline).foregroundStyle(.secondary)
            value
        }
        .accessibilityElement(children: .combine)
    }
}

/// A time as the server wrote it, in the app's language.
struct TimeFact: View {
    let name: LocalizedStringKey
    let time: String
    @Environment(\.locale) var locale

    var body: some View {
        let style = Date.FormatStyle(date: .abbreviated, time: .shortened).locale(locale)
        Fact(name, verbatim: Date(server: time)?.formatted(style) ?? time)
    }
}

/// The words of a catalog key in the app's language, for the system's own prompts.
func reviewWords(_ key: String, _ locale: Locale) -> String {
    String(localized: LocalizedStringResource(String.LocalizationValue(key), locale: locale))
}
