import SwiftUI

/// The member's saved resources and searches, with their daily alerts. They are read from the server
/// each time and held only in memory.
struct SavedView: View {
    @State private var list: SavedList
    @State private var repository: DiscoveryRepository
    /// The saved item whose page is open.
    @State private var opened: String?

    init(member: Member) {
        let repository = DiscoveryRepository.forThisApp()
        _repository = State(initialValue: repository)
        _list = State(initialValue: SavedList(api: SavedAPI(member: member.api)) { try? await repository.places() })
    }

    var body: some View {
        List {
            Section {
                Text("saved.privacy")
                Text("saved.alertHelp").accessibilityIdentifier("saved.alertHelp")
                Text("saved.alertWhere")
            }
            .font(.footnote)

            if let notice = list.notice {
                Section { Text(LocalizedStringKey(notice)).accessibilityIdentifier("saved.notice") }
            }

            if let failure = list.loadFailure {
                Section {
                    Text(LocalizedStringKey(failure)).accessibilityIdentifier("saved.error")
                    Button("saved.retry") { list.reload() }
                        .disabled(list.busy)
                        .accessibilityIdentifier("saved.retry")
                }
            } else if let rows = list.rows {
                if rows.isEmpty {
                    Text("saved.empty").accessibilityIdentifier("saved.empty")
                } else {
                    section("saved.resources", rows.filter { $0.item.kind == .resource }, none: "saved.noResources")
                    section("saved.searches", rows.filter { $0.item.kind == .search }, none: "saved.noSearches")
                    // Something a newer version of the app or the web saved.
                    ForEach(rows.filter { $0.item.kind == .unknown }) { row($0) }
                }
            } else {
                ProgressView { Text("saved.loading") }
            }
        }
        .navigationTitle(Text("saved.title"))
        .coveredInAppSwitcher(typed: false)
        .task { list.reload() }
        .navigationDestination(item: $opened) { destination($0) }
    }

    private func section(_ title: LocalizedStringKey, _ rows: [SavedList.Row],
                         none: LocalizedStringKey) -> some View {
        Section(title) {
            if rows.isEmpty { Text(none) }
            ForEach(rows) { row($0) }
        }
    }

    private func row(_ row: SavedList.Row) -> some View {
        let name = label(row)
        let gone = row.item.kind == .resource && row.item.name.isEmpty
        let canOpen = row.search != nil || (row.item.kind == .resource && row.item.resourceUri != nil && !gone)
        return VStack(alignment: .leading, spacing: 8) {
            name.font(.headline).accessibilityIdentifier("saved.item.\(row.id)")
            if row.item.kind == .search && row.search == nil {
                Text("saved.cannotOpen").accessibilityIdentifier("saved.cannotOpen")
            }
            if row.item.kind != .unknown {
                // It shows what the server last confirmed, so a tap moves it only once that is read back.
                Toggle("saved.alerts", isOn: Binding(get: { row.item.alertsEnabled },
                                                     set: { list.setAlerts(row.id, $0) }))
                    .accessibilityLabel(Text("saved.alertsNamed \(name)"))
                    .accessibilityIdentifier("saved.item.alerts.\(row.id)")
            }
            HStack {
                if canOpen {
                    Button("saved.openItem") { opened = row.id }
                        .accessibilityLabel(Text("saved.openNamed \(name)"))
                        .accessibilityIdentifier("saved.item.open.\(row.id)")
                }
                Spacer()
                Button("saved.remove", role: .destructive) { list.remove(row.id) }
                    .accessibilityLabel(Text("saved.removeNamed \(name)"))
                    .accessibilityIdentifier("saved.item.remove.\(row.id)")
            }
            .buttonStyle(.borderless)
        }
        .disabled(list.busy)
    }

    private func label(_ row: SavedList.Row) -> Text {
        switch row.item.kind {
        case .resource: return row.item.name.isEmpty ? Text("saved.unavailable") : Text(verbatim: row.item.name)
        case .unknown: return Text("saved.unknown")
        case .search:
            var parts: [Text] = []
            if let query = row.search?.query {
                if query.kind != .resources { parts.append(Text(DiscoveryCopy.kind(query.kind))) }
                for words in [query.search, query.postalCode, query.county] where !words.isEmpty {
                    parts.append(Text(verbatim: words))
                }
                if query.savedCenter != nil { parts.append(Text("saved.approximateArea")) }
                if !query.program.isEmpty {
                    parts.append(Text(LocalizedStringKey(DiscoveryCopy.program(query.program))))
                }
                if !query.service.isEmpty {
                    parts.append(Text(LocalizedStringKey(DiscoveryCopy.service(query.service))))
                }
                if !query.category.isEmpty {
                    parts.append(Text(LocalizedStringKey(DiscoveryCopy.category(query.category))))
                }
            }
            return parts.reduce(Text("saved.search")) { $0 + Text(verbatim: " · ") + $1 }
        }
    }

    @ViewBuilder private func destination(_ id: String) -> some View {
        if let row = list.rows?.first(where: { $0.id == id }) {
            if let search = row.search {
                SavedSearchView(search: search, repository: repository)
            } else if let uri = row.item.resourceUri {
                ResourceListingView(uri: uri, dataset: .all, repository: repository)
            }
        }
    }
}
