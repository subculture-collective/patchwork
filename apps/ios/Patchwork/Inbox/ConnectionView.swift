import SwiftUI

/// One accepted connection. The two people complete or cancel it here.
struct ConnectionView: View {
    let member: Member
    let model: InboxModel
    let id: String
    /// The change the question is about, and whether it is being asked. The words stay while the alert closes.
    @State var step = ConnectionStep.complete
    @State var asking = false
    @State var writing = false
    /// Kept here, so that picked times and the key of an unanswered change outlive a failed read of the inbox.
    @State var schedule: SchedulingModel?
    @Environment(\.locale) private var locale

    var body: some View {
        InboxScreen(model: model, connection: id) {
            if let data = model.data {
                if let connection = data.connection(id) {
                    details(data, connection)
                    actions(connection)
                    SchedulingSection(member: member, connection: connection, inbox: data, asked: model.restarts,
                                      model: $schedule)
                    Section {
                        ReportButton(uri: connection.requestUri)
                        BlockButton(did: connection.counterpartDid, name: data.name(of: connection.counterpartDid))
                    }
                } else {
                    Section { Text("inbox.gone").accessibilityIdentifier("inbox.gone") }
                }
            }
            // Outside the branch above, so that what was typed outlives a read that failed.
            OutcomeSections(member: member, inbox: model, connection: id)
        }
        .navigationTitle(Text("inbox.connection"))
        // It stays open even if a later read no longer lists the connection as active.
        .navigationDestination(isPresented: $writing) { ChatScreen(member: member, target: .connection(id)) }
        .alert(Text(question), isPresented: confirming) {
            let yes: LocalizedStringKey = step == .complete ? "inbox.complete" : "inbox.cancel"
            Button(yes, role: step == .cancel ? .destructive : nil) {
                guard let connection = model.data?.connection(id) else { return }
                let step = step
                Task { await model.change(connection, step) }
            }
            Button("inbox.goBack", role: .cancel) {}
        } message: {
            let explained: LocalizedStringKey = step == .complete ? "inbox.completeExplained" : "inbox.cancelExplained"
            Text(explained)
        }
    }

    private var question: LocalizedStringKey {
        step == .complete ? "inbox.completeQuestion" : "inbox.cancelQuestion"
    }

    /// A question left open goes away when the connection stops being active.
    private var confirming: Binding<Bool> {
        Binding { asking && model.data?.connection(id)?.active == true } set: { asking = $0 }
    }

    private func ask(_ value: ConnectionStep) {
        step = value
        asking = true
    }

    private func details(_ data: Inbox, _ connection: Agreement) -> some View {
        Section {
            let title = model.post?.uri == connection.requestUri ? model.post?.title : nil
            Group {
                if let title { Text(verbatim: title) } else { Text("inbox.connection") }
            }
            .font(.title2).accessibilityAddTraits(.isHeader)
            .accessibilityIdentifier("inbox.title")
            ConnectionSummary(connection: connection, data: data, did: member.did)
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("inbox.summary")
            Text("inbox.acceptedOn \(DiscoveryCopy.time(connection.acceptedAt, locale))")
            if let completed = connection.completedAt {
                Text("inbox.completedOn \(DiscoveryCopy.time(completed, locale))")
            }
            NavigationLink("inbox.openPost") { PostOffersView(member: member, uri: connection.requestUri) }
                .accessibilityIdentifier("inbox.post")
        }
    }

    /// What can be done now. The exact location is not in the app, and can add its own section after this one. The
    /// outcome of a completed connection is in `OutcomeSections`.
    @ViewBuilder private func actions(_ connection: Agreement) -> some View {
        Section {
            switch connection.status {
            case "active":
                Button("chat.open") { writing = true }.accessibilityIdentifier("chat.open")
                Text("inbox.notHere").accessibilityIdentifier("inbox.notHere")
                Button("inbox.complete") { ask(.complete) }
                    .disabled(model.busy)
                    .accessibilityIdentifier("inbox.complete")
                Button("inbox.cancel", role: .destructive) { ask(.cancel) }
                    .disabled(model.busy)
                    .accessibilityIdentifier("inbox.cancel")
            case "completed", "cancelled", "expired":
                EmptyView()
            default:
                Text("inbox.unknown").accessibilityIdentifier("inbox.unknown")
            }
        }
    }
}
