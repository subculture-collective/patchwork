import SwiftUI

/// The map of the list's own query. Choosing an area changes that query and goes back to the list.
struct RequestMapSections: View {
    /// The SDK reports no error for an archive it cannot read.
    private static let limit = Duration.seconds(20)
    private static let areasAtOnce = 20

    let browser: DiscoveryBrowser
    let model: RequestMapModel
    let showList: () -> Void
    @State private var shown = RequestMapSections.areasAtOnce
    @Environment(\.locale) private var locale
    @Environment(\.colorScheme) private var colors

    var body: some View {
        Section {
            if browser.position != nil {
                Text("map.notNearby").accessibilityIdentifier("map.notNearby")
            }
            VStack(alignment: .leading, spacing: 8) {
                Text("map.levels").font(.subheadline)
                ChoiceButtons(choices: MapLevel.allCases, chosen: model.level, identifier: "map.level",
                              name: { LocalizedStringKey(DiscoveryCopy.mapLevel($0)) }, choose: show)
            }
            map
            problems
        }
        Section { areas }
            .onChange(of: DiscoveryCopy.mapHeading(model, locale)) { shown = Self.areasAtOnce }
    }

    @ViewBuilder private var map: some View {
        if model.isUnavailable {
            Text("map.unavailable").accessibilityIdentifier("map.unavailable")
        } else if let files = model.files {
            let style = "\(colors == .dark ? "dark" : "light")-\(locale.language.languageCode == .spanish ? "es" : "en")"
            RequestMapView(model: model, files: files, style: style, move: model.move, drawing: model.drawing,
                           label: DiscoveryCopy.mapDescription(model.level, model.listed, browser.applied.kind, locale)) {
                if let area = model.area($0, $1) { choose(area) }
            }
            .id("\(style) \(model.attempt)")
            .frame(height: 320)
            .overlay { if !model.isDrawn { loading } }
            .listRowInsets(EdgeInsets())
            .task(id: model.isDrawn) {
                guard !model.isDrawn else { return }
                try? await Task.sleep(for: Self.limit)
                if !Task.isCancelled { model.unavailable() }
            }
            if let credit = URL(string: "https://www.openstreetmap.org/copyright") {
                Link(destination: credit) { Text("map.credit").font(.footnote).underline() }
                    .accessibilityIdentifier("map.credit")
            }
            Button("map.zoomIn") { model.zoom(by: 1) }.accessibilityIdentifier("map.zoomIn")
            Button("map.zoomOut") { model.zoom(by: -1) }.accessibilityIdentifier("map.zoomOut")
        } else {
            loading
        }
    }

    private var loading: some View {
        HStack(spacing: 12) {
            ProgressView()
            Text("map.loading")
        }
        .padding(8)
        .background(.background, in: RoundedRectangle(cornerRadius: 8))
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("map.loading")
    }

    @ViewBuilder private var problems: some View {
        if model.tilesFailed { Text("map.tilesFailed").accessibilityIdentifier("map.tilesFailed") }
        if model.boundariesFailed { Text("map.boundariesFailed").accessibilityIdentifier("map.boundariesFailed") }
        if model.countsFailed { Text("map.countsFailed").accessibilityIdentifier("map.countsFailed") }
        if model.hasProblem {
            Button("map.retry") { model.retry() }.accessibilityIdentifier("map.retry")
        }
    }

    /// Every area the map can show, as buttons, so that nobody needs the map to choose one.
    @ViewBuilder private var areas: some View {
        Text(DiscoveryCopy.mapHeading(model, locale)).font(.headline)
            .accessibilityAddTraits(.isHeader)
            .accessibilityIdentifier("map.heading")
        if let counts = model.areas {
            let listed = model.listed
            Text("map.total \(counts.total)").accessibilityIdentifier("map.total")
            if model.level == .zips, let county = model.focus, county.level == .counties {
                Button("map.nearCounty \(county.label)") {
                    browser.searchArea(county: county.label)
                    showList()
                }
                .accessibilityIdentifier("map.county")
            }
            if listed.isEmpty { Text("map.noAreas").accessibilityIdentifier("map.empty") }
            ForEach(listed.prefix(shown)) { area in
                Button(DiscoveryCopy.mapCount(area, browser.applied.kind, locale)) { choose(area) }
                    .accessibilityIdentifier("map.area.\(area.id)")
            }
            if listed.count > shown {
                Button("map.more") { shown += Self.areasAtOnce }.accessibilityIdentifier("map.more")
            }
            if counts.total > counts.located {
                Text("map.withoutArea \(counts.total - counts.located)").accessibilityIdentifier("map.withoutArea")
            }
            if model.level == .zips && counts.countyOnly > 0 {
                Text("map.countyOnly \(counts.countyOnly)").accessibilityIdentifier("map.countyOnly")
            }
            if counts.truncated { Text("map.truncated").accessibilityIdentifier("map.truncated") }
        } else if !model.countsFailed {
            Text("map.countsLoading").accessibilityIdentifier("map.countsLoading")
        }
    }

    private func choose(_ area: MapArea) {
        if area.level == .zips {
            browser.searchArea(zip: area.id)
            showList()
        } else {
            leaveZip()
            model.open(area)
        }
    }

    private func show(_ level: MapLevel) {
        leaveZip()
        model.show(level)
    }

    /// Another state or county is not inside the ZIP that filters the list.
    private func leaveZip() {
        if !browser.applied.postalCode.isEmpty { browser.clearArea() }
    }
}

/// One choice out of a few, side by side, or below each other when the text is large.
struct ChoiceButtons<Choice: Hashable>: View {
    let choices: [Choice]
    let chosen: Choice
    let identifier: String
    let name: (Choice) -> LocalizedStringKey
    let choose: (Choice) -> Void

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack { buttons }
            VStack(alignment: .leading) { buttons }
        }
    }

    private var buttons: some View {
        ForEach(choices, id: \.self) { choice in
            Button { choose(choice) } label: {
                HStack(spacing: 4) {
                    if choice == chosen { Image(systemName: "checkmark").accessibilityHidden(true) }
                    Text(name(choice))
                }
            }
            // In a list row, only a button with its own style can be tapped by itself.
            .buttonStyle(.bordered)
            .accessibilityAddTraits(choice == chosen ? .isSelected : [])
            .accessibilityIdentifier("\(identifier).\(choice)")
        }
    }
}
