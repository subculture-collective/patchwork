import SwiftUI

/// The accepted connections and the recent activity of the signed-in person.
struct InboxView: View {
    private let member: Member
    @State private var model: InboxModel
    /// What a row or button opened. It stays open when a later read no longer lists that row.
    @State private var shown: InboxPlace?
    @Environment(\.locale) private var locale

    init(member: Member) {
        self.member = member
        _model = State(initialValue: InboxModel(api: InboxAPI(api: member.api, did: member.did)))
    }

    var body: some View {
        InboxScreen(model: model) {
            Section {
                NavigationLink("offers.title") { OffersView(member: member) }
                    .accessibilityIdentifier("inbox.offers")
                NavigationLink("posts.title") { MyPostsView(member: member) }
                    .accessibilityIdentifier("inbox.posts")
            }
            if let data = model.data { connections(data) }
            Section("inbox.activity") {
                Toggle("inbox.unreadOnly", isOn: Binding { model.unreadOnly } set: { model.show(unreadOnly: $0) })
                    .disabled(model.busy)
                    .accessibilityIdentifier("inbox.unreadOnly")
                if let data = model.data {
                    Text("inbox.unreadCount \(data.unread)").accessibilityIdentifier("inbox.unread")
                    if data.entries.isEmpty {
                        let none: LocalizedStringKey = model.unreadOnly ? "inbox.noUnread" : "inbox.noActivity"
                        Text(none).accessibilityIdentifier("inbox.empty")
                    }
                    if data.entries.count >= Inbox.limit {
                        Text("inbox.limit \(Inbox.limit)").accessibilityIdentifier("inbox.limit")
                    }
                }
            }
            if let data = model.data {
                ForEach(data.entries) { entry(data, $0) }
            }
        }
        .navigationTitle(Text("inbox.title"))
        .navigationDestination(item: $shown) { destination($0) }
    }

    @ViewBuilder private func destination(_ place: InboxPlace) -> some View {
        switch place {
        case .post(let uri): PostOffersView(member: member, uri: uri)
        case .connection(let id): ConnectionView(member: member, model: model, id: id)
        case .groups: GroupsView(member: member)
        case .organizations: OrganizationsView(member: member)
        case .chat(let id): ChatScreen(member: member, target: .conversation(id))
        case .website: EmptyView()
        }
    }

    private func connections(_ data: Inbox) -> some View {
        Section("inbox.connections") {
            if data.connections.isEmpty {
                Text("inbox.noConnections").accessibilityIdentifier("inbox.connections.none")
            }
            ForEach(data.connections) { connection in
                Button { shown = .connection(connection.id) } label: {
                    ConnectionSummary(connection: connection, data: data, did: member.did)
                        .foregroundStyle(Color.primary)
                }
                .accessibilityIdentifier("inbox.connection")
            }
        }
    }

    private func entry(_ data: Inbox, _ entry: InboxEntry) -> some View {
        Section {
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: entry.title).font(.headline)
                Text(verbatim: entry.summary)
                Text(InboxCopy.type(entry.type)).font(.footnote)
                DiscoveryCopy.time(entry.occurredAt, locale).font(.footnote)
                if entry.unread { Text("inbox.new").bold() }
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("inbox.entry")
            if let place = data.place(entry) { link(place, about: entry.title) }
            if entry.unread {
                Button("inbox.markRead") { Task { await model.markRead(entry) } }
                    .disabled(model.busy)
                    .accessibilityLabel(Text("inbox.markReadFor \(entry.title)"))
                    .accessibilityIdentifier("inbox.entry.read")
            }
        }
    }

    /// The spoken hint says which entry the button belongs to.
    @ViewBuilder private func link(_ place: InboxPlace, about title: String) -> some View {
        if place == .website {
            Text("inbox.onWebsite").accessibilityIdentifier("inbox.website")
        } else {
            Button(label(place)) { shown = place }
                .accessibilityHint(Text(verbatim: title))
                .accessibilityIdentifier("inbox.entry.open")
        }
    }

    private func label(_ place: InboxPlace) -> LocalizedStringKey {
        switch place {
        case .post: "inbox.openPost"
        case .connection: "inbox.openConnection"
        case .groups: "inbox.openGroups"
        case .chat: "chat.open"
        case .organizations, .website: "inbox.openOrganizations"
        }
    }
}
