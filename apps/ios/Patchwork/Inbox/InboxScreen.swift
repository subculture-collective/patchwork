import SwiftUI

/// The words for the inbox. A value this version of the app does not know is never shown as another one.
enum InboxCopy {
    static func type(_ type: String) -> LocalizedStringKey {
        switch type {
        case "request": "inbox.typeRequest"
        case "offer": "inbox.typeOffer"
        case "assignment": "inbox.typeAssignment"
        case "verification": "inbox.typeVerification"
        case "moderation": "inbox.typeModeration"
        case "expiry": "inbox.typeExpiry"
        case "notification": "inbox.typeNotification"
        case "outcome": "inbox.typeOutcome"
        case "scheduling": "inbox.typeScheduling"
        case "group": "inbox.typeGroup"
        case "chat": "inbox.typeChat"
        default: "inbox.typeOther"
        }
    }

    static func status(_ status: String) -> LocalizedStringKey {
        switch status {
        case "active": "inbox.statusActive"
        case "completed": "inbox.statusCompleted"
        case "cancelled": "inbox.statusCancelled"
        case "expired": "inbox.statusExpired"
        default: "status.unknown"
        }
    }

    /// What this person did: whose post it is, and whether help was offered or asked for.
    static func part(_ connection: Agreement, ownPost: Bool) -> LocalizedStringKey {
        switch connection.postType ?? "request" {
        case "request": ownPost ? "inbox.yourRequest" : "inbox.youOffered"
        case "offer": ownPost ? "inbox.yourOffer" : "inbox.youAsked"
        default: ownPost ? "inbox.yourPost" : "inbox.youAnswered"
        }
    }
}

/// A connection as it shows in the list and on its own screen.
struct ConnectionSummary: View {
    let connection: Agreement
    let data: Inbox
    /// The signed-in person.
    let did: String

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(InboxCopy.status(connection.status)).bold()
            Text("inbox.connected \(data.name(of: connection.counterpartDid))")
            Text(InboxCopy.part(connection, ownPost: connection.requesterDid == did))
        }
    }
}

/// A list of the inbox. While it is in front it reads again, and it says what happened at its top.
struct InboxScreen<Content: View>: View {
    let model: InboxModel
    /// The connection this screen is about, or nil for the lists.
    var connection: String?
    @ViewBuilder let content: Content
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.locale) private var locale
    /// A screen with another one over it does not read, whatever changes underneath.
    @State var visible = false

    private var reading: Int? { visible && scenePhase == .active ? model.restarts : nil }

    var body: some View {
        ScrollViewReader { list in
            List {
                Section {
                    Button("inbox.refresh") { model.reload() }
                        .disabled(model.busy)
                        .id("top")
                        .accessibilityIdentifier("inbox.refresh")
                    if let notice = model.notice {
                        Text(LocalizedStringKey(notice)).accessibilityIdentifier("inbox.notice")
                    }
                    if model.busy || model.loading { ProgressView { Text("inbox.loading") } }
                    if let failure = model.loadFailure {
                        Text(LocalizedStringKey(failure)).accessibilityIdentifier("inbox.error")
                    }
                    if model.paused { Text("inbox.paused").accessibilityIdentifier("inbox.paused") }
                }
                content
            }
            // What was tapped can be far below, where neither the eye nor VoiceOver would notice the answer.
            .onChange(of: model.notice) { _, notice in
                guard let notice else { return }
                list.scrollTo("top", anchor: .top)
                let words = String.LocalizationValue(notice)
                AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale)))
                    .post()
            }
        }
        .navigationBarTitleDisplayMode(.inline)
        .coveredInAppSwitcher(typed: connection != nil)
        .onAppear { visible = true }
        .onDisappear { visible = false }
        // Reading stops with the task: when this screen is left, or the app is no longer in front.
        .task(id: reading) {
            if reading != nil { await model.watch(connection) }
        }
    }
}
