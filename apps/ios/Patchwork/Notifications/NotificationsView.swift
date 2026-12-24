import SwiftUI

/// The member's notifications. Each one leads to its screen in the app.
struct NotificationsView: View {
    private let member: Member
    /// The notification of the phone that was tapped to get here.
    private let tapped: Arrival?
    @State private var model: NotificationsModel
    @State private var looked = false
    @Environment(\.locale) private var locale

    init(member: Member, tapped: Arrival? = nil) {
        self.member = member
        self.tapped = tapped
        _model = State(initialValue: NotificationsModel(api: NotificationsAPI(api: member.api), did: member.did,
                                                        unread: member.unread))
    }

    var body: some View {
        ScrollViewReader { list in
            List {
                status
                filters
                ForEach(model.items ?? []) { item($0) }
                if model.next != nil {
                    Button("notifications.more") { Task { await model.more() } }
                        .disabled(model.busy)
                        .accessibilityIdentifier("notifications.more")
                }
            }
            // What was tapped can be far below, where neither the eye nor VoiceOver would notice the answer.
            .onChange(of: model.notice ?? model.failure) { _, message in
                guard let message else { return }
                list.scrollTo("top", anchor: .top)
                let words = LocalizedStringResource(String.LocalizationValue(message), locale: locale)
                AccessibilityNotification.Announcement(String(localized: words)).post()
            }
        }
        .navigationTitle(Text("notifications.title"))
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $model.target) { TargetScreen(member: member, target: $0) }
        .coveredInAppSwitcher(typed: false)
        // Not tied to the view: the screen that a tap opens must not stop what marks it as read.
        .onAppear {
            var first: String?
            if !looked, case .notification(let id)? = tapped?.what { first = id }
            looked = true
            Task {
                if let first { await model.tapped(first, owner: tapped?.did) } else { await model.reload() }
            }
        }
    }

    private var status: some View {
        Section {
            if let notice = model.notice {
                Text(LocalizedStringKey(notice)).accessibilityIdentifier("notifications.notice")
            }
            if let page = model.website.flatMap({ AppLinks.page($0, on: AppConfiguration.current.webOrigin) }) {
                Link("notifications.openWebsite", destination: page)
                    .accessibilityIdentifier("notifications.website")
            }
            if let failure = model.failure {
                Text(LocalizedStringKey(failure)).accessibilityIdentifier("notifications.error")
            }
            Button("notifications.refresh") { Task { await model.reload() } }
                .disabled(model.busy)
                .accessibilityIdentifier("notifications.refresh")
            if model.busy { ProgressView { Text("notifications.loading") } }
            NavigationLink("notifications.channels") { ChannelsView(member: member) }
                .accessibilityIdentifier("notifications.channels")
        }
        .id("top")
    }

    private var filters: some View {
        Section {
            if let unread = member.unread.value, model.items != nil {
                Text("notifications.counts \(unread) \(model.total)").accessibilityIdentifier("notifications.counts")
            }
            ChoiceButtons(choices: NotificationFilter.allCases, chosen: model.filter, identifier: "notifications.filter",
                          name: name, choose: { filter in Task { await model.show(filter) } })
                .disabled(model.busy)
            if (member.unread.value ?? 0) > 0 {
                Button("notifications.markAll") { Task { await model.markAllRead() } }
                    .disabled(model.busy)
                    .accessibilityIdentifier("notifications.readAll")
            }
            if model.items?.isEmpty == true, !model.busy {
                Text("notifications.none").accessibilityIdentifier("notifications.none")
            }
        }
    }

    private func name(_ filter: NotificationFilter) -> LocalizedStringKey {
        switch filter {
        case .active: "notifications.filterActive"
        case .unread: "notifications.filterUnread"
        case .read: "notifications.filterRead"
        case .archived: "notifications.filterArchived"
        }
    }

    private func item(_ item: MemberNotification) -> some View {
        Section {
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: item.title).font(.headline)
                Text(verbatim: item.body)
                let time = DiscoveryCopy.time(item.createdAt, locale)
                let state = item.read ? Text("notifications.stateRead \(time)") : Text("notifications.stateUnread \(time)")
                state.font(.footnote)
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("notification.\(item.id)")
            Group {
                if item.actionUrl?.isEmpty == false {
                    Button("notifications.open") { Task { await model.open(item) } }
                        .accessibilityIdentifier("notification.open.\(item.id)")
                }
                if !item.archived {
                    let mark: LocalizedStringKey = item.read ? "notifications.markUnread" : "notifications.markRead"
                    Button(mark) { Task { await model.mark(item, read: !item.read) } }
                        .accessibilityIdentifier("notification.mark.\(item.id)")
                    Button("notifications.archive") { Task { await model.archive(item) } }
                        .accessibilityIdentifier("notification.archive.\(item.id)")
                }
            }
            .disabled(model.busy)
            // Says which notification the button belongs to.
            .accessibilityHint(Text(verbatim: item.title))
        }
    }
}
