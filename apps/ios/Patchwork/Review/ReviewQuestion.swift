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

/// What became of a decision, before anything else on the screen. `refusal` and `waiting` are catalog keys.
struct ReviewOutcome<Other: View>: View {
    let reading, sending: Bool
    let notice: DecisionNotice?
    let refusal, waiting: String?
    /// Why nothing new could be read.
    let failure: RequestFailure?
    /// Nil when sending an unanswered decision again cannot help.
    let sendAgain: (() -> Void)?
    let canSendAgain: Bool
    /// What someone else decided.
    @ViewBuilder let other: Other

    var body: some View {
        if reading || sending || notice != nil || waiting != nil || failure != nil {
            Section {
                if reading { ProgressView { Text("moderation.loading") } }
                if sending { ProgressView { Text("moderation.sending") } }
                if let notice {
                    Text(LocalizedStringKey(notice.words)).bold().accessibilityIdentifier("moderation.notice")
                }
                other
                if let refusal { Text(LocalizedStringKey(refusal)).accessibilityIdentifier("review.refusal") }
                if let waiting {
                    Text(LocalizedStringKey(waiting)).bold().accessibilityIdentifier("moderation.unanswered")
                    if let sendAgain {
                        Button("moderation.sendAgain", action: sendAgain)
                            .disabled(!canSendAgain)
                            .accessibilityIdentifier("moderation.sendAgain")
                    }
                }
                if let failure {
                    Text(LocalizedStringKey(failure.reviewWords)).accessibilityIdentifier("moderation.failure")
                    Text("moderation.caseOld")
                }
            }
        }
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
