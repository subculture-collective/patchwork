import SwiftUI

/// The public places of the list's own query. Every circle on the map is also a button here.
struct PlaceMapSections: View {
    private static let placesAtOnce = 20

    let browser: DiscoveryBrowser
    let model: PlaceMapModel
    let showList: () -> Void
    /// Opens a place's own page.
    let open: (LinkedResource) -> Void
    @State private var shown = PlaceMapSections.placesAtOnce
    @Environment(\.locale) private var locale

    var body: some View {
        Section {
            if browser.position != nil {
                Text("map.notNearby").accessibilityIdentifier("map.notNearby")
            }
            MapWindow(model: model, label: DiscoveryCopy.placesDescription(model.found, locale)) { target in
                if case .pin(let id) = target, let cell = model.found?.cells.first(where: { $0.id == id }) { choose(cell) }
            }
            MapProblems(model: model) { Text("places.failed").accessibilityIdentifier("places.failed") }
            searchArea
            Button("places.all") { model.showEverywhere() }.accessibilityIdentifier("places.all")
        }
        Section {
            if let address = model.address {
                places(at: address)
            } else if let found = model.found {
                list(found)
            } else if !model.placesFailed {
                Text("places.loading").accessibilityIdentifier("places.loading")
            }
        }
        .onChange(of: model.found) { shown = Self.placesAtOnce }
    }

    @ViewBuilder private var searchArea: some View {
        // While the map is moving, its view is not what the person will see.
        let view = model.move == nil || model.isUnavailable ? model.view : nil
        Button("places.searchArea") {
            guard let circle = view?.circle else { return }
            browser.searchArea(circle: circle)
            showList()
        }
        .disabled(view?.circle == nil)
        .accessibilityIdentifier("places.searchArea")
        if let view, view.circle == nil {
            Text("places.searchCloser").font(.footnote).accessibilityIdentifier("places.searchCloser")
        }
    }

    @ViewBuilder private func list(_ found: PlaceMap) -> some View {
        heading("places.mapped \(found.mapped)").accessibilityIdentifier("places.mapped")
        if found.others > 0 {
            Text("places.others \(found.others)").accessibilityIdentifier("places.others")
        }
        ForEach(found.cells.prefix(shown)) { cell in
            row(cell).accessibilityIdentifier("places.at.\(cell.id)")
        }
        if found.cells.count > shown {
            Button("places.more") { shown += Self.placesAtOnce }.accessibilityIdentifier("places.more")
        }
    }

    @ViewBuilder private func row(_ cell: PlaceCell) -> some View {
        if model.isTooClose(cell) {
            Text("places.tooClose \(cell.count)")
        } else {
            Button { choose(cell) } label: {
                if let place = cell.members.first {
                    if cell.count == 1 { Text(place.name) } else { Text("places.sameAddress \(cell.count) \(place.name)") }
                } else {
                    Text("places.group \(cell.count) \(cell.near)")
                }
            }
        }
    }

    @ViewBuilder private func places(at address: PlaceMapModel.Address) -> some View {
        heading("places.atAddress \(address.count)").accessibilityIdentifier("places.address")
        Button("places.back") { model.closeAddress() }.accessibilityIdentifier("places.address.close")
        ForEach(address.places) { place in
            Button { open(place.id) } label: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(place.listing?.name ?? place.name.name).font(.headline)
                    Group {
                        if let listing = place.listing {
                            let evidence = ListingEvidence(listing: listing, locale: locale)
                            ForEach(evidence.lines, id: \.self) { Text($0) }
                        } else {
                            Text(place.failed ? "places.memberFailed" : "listing.loading")
                        }
                    }
                    .font(.footnote)
                }
                .foregroundStyle(Color.primary)
            }
            .accessibilityIdentifier("places.member.\(place.id)")
        }
        if address.hasMore {
            Text("places.moreAtAddress").accessibilityIdentifier("places.address.more")
        }
    }

    private func heading(_ words: LocalizedStringKey) -> some View {
        Text(words).font(.headline).accessibilityAddTraits(.isHeader)
    }

    private func open(_ uri: String) { open(LinkedResource(uri: uri, dataset: browser.applied.dataset)) }

    private func choose(_ cell: PlaceCell) {
        if cell.count == 1, let place = cell.members.first {
            open(place.uri)
        } else if !cell.members.isEmpty {
            model.open(cell)
        } else if !model.isTooClose(cell) {
            model.zoom(to: cell)
        }
    }
}
