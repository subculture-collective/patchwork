import Foundation
import Observation

/// The map of public places. It shows only the server's last answer: a failed read, another search or leaving
/// the map removes the pins, so an address that lost its approval does not stay on screen. Like the map of
/// requests, it never knows the phone's position or a saved search's point.
@MainActor @Observable
final class PlaceMapModel: MapModel {
    /// One place at a shared address. Its `listing` is read when the address is opened.
    struct Place: Equatable, Identifiable {
        let name: PlaceName
        var listing: ResourceListing?
        var failed = false

        var id: String { name.uri }
    }

    struct Address: Equatable {
        let cell: PlaceCell
        var places: [Place]

        /// Without the places that turned out to be gone.
        var count: Int { cell.count - cell.members.count + places.count }
        /// The server names no more than the first ones.
        var hasMore: Bool { cell.count > cell.members.count }
    }

    private(set) var found: PlaceMap?
    private(set) var placesFailed = false
    private(set) var address: Address?
    /// The work in progress, so that tests can wait for it.
    private(set) var placing: Task<Void, Never>?
    private(set) var reading: Task<Void, Never>?
    private(set) var opening: Task<Void, Never>?

    private var query: DiscoveryQuery?
    private var isVisible = false
    /// The address that was open when the map left the screen, for example to a listing from its list.
    private var left: PlaceCell?

    /// Addresses lie closer together than ZIP areas, so this map zooms in as far as the web's.
    init(repository: DiscoveryRepository, site: URL, api: PublicAPI = PublicAPI()) {
        super.init(repository: repository, site: site, api: api, zooms: 1...18)
    }

    override var answerFailed: Bool { placesFailed }
    override var overlay: MapOverlay? { .pins(found?.pins ?? []) }

    /// The map is on screen with the list's `next` query. The places are read again each time, because an
    /// approval may have ended in between.
    func show(_ next: DiscoveryQuery) {
        isVisible = true
        findFiles()
        var asked = next
        asked.page = 1
        // It may have been where the phone was.
        asked.savedCenter = nil
        guard asked != query else { return read() }
        // A search that was not looked up yet has not moved the map either.
        let isElsewhere = placing != nil || asked.postalCode != query?.postalCode || asked.county != query?.county
        query = asked
        left = nil
        forget()
        placing?.cancel()
        placing = nil
        guard isElsewhere else { return read() }
        placing = Task {
            let box = try? await repository.searchedBox(asked)
            guard !Task.isCancelled else { return }
            placing = nil
            if let box { go(MapMove(box: box, zoom: 0)) } else { read() }
        }
    }

    /// The map left the screen, and its places with it.
    func hide() {
        isVisible = false
        left = address?.cell ?? left
        forget()
    }

    private func forget() {
        reading?.cancel()
        closeAddress()
        found = nil
        placesFailed = false
    }

    /// Reads the places in the view. The map is given a moment to get there. One that is still loading, or that
    /// was scrolled away, moves later, and the list under it does not wait for that.
    private func read() {
        reading?.cancel()
        guard isVisible, placing == nil, let query else { return }
        reading = Task {
            // The map also reports every stop of a gesture.
            try? await Task.sleep(for: .milliseconds(move == nil || isUnavailable ? 200 : 1000))
            guard !Task.isCancelled else { return }
            if let box = move?.box { view = box }
            guard let view else { return }
            let answer = try? await repository.placeMap(query, in: view)
            guard !Task.isCancelled else { return }
            if let address, answer?.cells.contains(address.cell) != true { closeAddress() }
            found = answer
            placesFailed = answer == nil
            if let left, answer?.cells.contains(left) == true { open(left) }
            left = nil
        }
    }

    private func go(_ next: MapMove) {
        move = next
        read()
    }

    override func moved(_ camera: MapCamera, _ view: MapBox) {
        let isSame = view == self.view && found != nil
        super.moved(camera, view)
        if !isSame { read() }
    }

    override func arrived(_ move: MapMove) {
        super.arrived(move)
        read()
    }

    /// Without a drawn map the same buttons move an area nobody sees, and its places are listed.
    override func unavailable() {
        let last = move?.box ?? view ?? MapMove.start.box
        super.unavailable()
        view = last
        read()
    }

    override func retry() {
        super.retry()
        if placesFailed { read() }
    }

    func showEverywhere() { go(.start) }

    /// Several addresses that the closest view still shows as one circle.
    func isTooClose(_ cell: PlaceCell) -> Bool {
        guard cell.members.isEmpty else { return false }
        return view?.gridZoom == 20 || (!isUnavailable && (camera?.zoom ?? 0) >= zooms.upperBound - 0.1)
    }

    func zoom(to cell: PlaceCell) {
        go(MapMove(box: cell.box.roomy, zoom: min((camera?.zoom ?? 0) + 1, zooms.upperBound)))
    }

    /// Reads every named place at the address again, for its current source and its approval.
    func open(_ cell: PlaceCell) {
        guard let dataset = query?.dataset else { return }
        opening?.cancel()
        address = Address(cell: cell, places: cell.members.map { Place(name: $0) })
        opening = Task {
            for start in stride(from: 0, to: cell.members.count, by: 4) {
                let answers = await listings(cell.members[start..<min(start + 4, cell.members.count)], dataset)
                guard !Task.isCancelled else { return }
                let places = (address?.places ?? []).compactMap { place -> Place? in
                    guard let answer = answers[place.id] else { return place }
                    // A place the server no longer lists is not at this address either.
                    if case .failure(.notFound) = answer { return nil }
                    let listing = try? answer.get()
                    return Place(name: place.name, listing: listing, failed: listing == nil)
                }
                address?.places = places
            }
        }
    }

    func closeAddress() {
        opening?.cancel()
        address = nil
    }

    private func listings(_ names: ArraySlice<PlaceName>,
                          _ dataset: DiscoveryDataset) async -> [String: Result<ResourceListing, DiscoveryFailure>] {
        await withTaskGroup(of: (String, Result<ResourceListing, DiscoveryFailure>).self) { [repository] group in
            for name in names {
                group.addTask {
                    do { return (name.uri, .success(try await repository.listing(uri: name.uri, dataset: dataset))) }
                    catch { return (name.uri, .failure(error as? DiscoveryFailure ?? .failed)) }
                }
            }
            return await group.reduce(into: [:]) { $0[$1.0] = $1.1 }
        }
    }
}
