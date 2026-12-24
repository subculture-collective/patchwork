import Foundation
import Observation

/// What the Browse screen shows: the search being edited, the one behind the results, and its pages.
@MainActor @Observable
final class DiscoveryBrowser {
    enum Phase: Equatable {
        case loading
        case loaded(DiscoveryResult)
        case failed(DiscoveryFailure)
    }

    /// The search fields as the person has filled them in.
    var draft = DiscoveryQuery()
    /// The search behind the results, which paging repeats.
    private(set) var applied = DiscoveryQuery()
    private(set) var phase = Phase.loading
    /// The load in progress, so that tests can wait for it.
    private(set) var loading: Task<Void, Never>?
    /// The phone's position while the person is searching by it. Memory only.
    private(set) var position: GeoPoint?
    private(set) var isLocating = false
    /// The reading in progress, so that tests can wait for it.
    private(set) var locating: Task<Void, Never>?
    private(set) var locationProblem: LocationProblem?
    /// The search text as it was last cut to the server's limit.
    private var cutSearch: String?

    let repository: DiscoveryRepository
    private let location: PositionProvider

    /// `query` is where the screen starts: a new search, or an opened saved one.
    init(repository: DiscoveryRepository, location: PositionProvider, query: DiscoveryQuery = DiscoveryQuery()) {
        self.repository = repository
        self.location = location
        draft = query
        applied = query
    }

    var searchWasCut: Bool { draft.search == cutSearch }

    /// The results are near a ZIP, a county, a saved point or the phone.
    var hasArea: Bool {
        applied.kind.usesArea && (position != nil || applied.savedCenter != nil || applied.mapCircle != nil
            || !applied.postalCode.isEmpty || !applied.county.isEmpty)
    }

    /// The results are near a point that the maps are not told.
    var hidesPoint: Bool { position != nil || applied.savedCenter != nil }

    /// Cuts the search text at the server's limit. The field calls this after each change.
    func limitSearch() {
        let clipped = DiscoveryQuery.clipped(draft.search)
        guard clipped != draft.search else { return }
        draft.search = clipped
        cutSearch = clipped
    }

    /// Loads once, when the screen first appears.
    func start() {
        if loading == nil { load(applied) }
    }

    /// A search begun elsewhere in the app replaces the one on screen, without the phone's position.
    func show(_ query: DiscoveryQuery) {
        draft = query
        position = nil
        load(query)
    }

    /// Another kind of listing starts a new search, without the phone's position.
    func choose(_ kind: DiscoveryKind) {
        guard kind != draft.kind else { return }
        draft = DiscoveryQuery(kind)
        position = nil
        load(draft)
    }

    func search() {
        draft.page = 1
        // Spaces alone are not an area.
        draft.postalCode = draft.postalCode.trimmingCharacters(in: .whitespacesAndNewlines)
        draft.county = draft.county.trimmingCharacters(in: .whitespacesAndNewlines)
        // A saved search's point and an area of the map stay until the person names another area.
        if !draft.postalCode.isEmpty || !draft.county.isEmpty { (draft.savedCenter, draft.mapCircle) = (nil, nil) }
        // A distance with no ZIP or point to measure from would show as a filter that does nothing.
        if !draft.county.isEmpty || (draft.postalCode.isEmpty && position == nil && draft.savedCenter == nil) {
            draft.radiusKm = 0
        }
        load(draft)
    }

    /// Asks for the phone's position, then searches near it. Only a button press calls this.
    func searchNearby() {
        stopLocating()
        locationProblem = nil
        isLocating = true
        locating = Task {
            do {
                let point = try await location.position()
                guard !Task.isCancelled else { return }
                isLocating = false
                position = point
                draft.postalCode = ""
                draft.county = ""
                (draft.savedCenter, draft.mapCircle) = (nil, nil)
                draft.page = 1
                load(draft)
            } catch {
                guard !Task.isCancelled else { return }
                isLocating = false
                locationProblem = error as? LocationProblem ?? .unavailable
            }
        }
    }

    /// Forgets the ZIP, the county, a saved point, the area of the map and the phone's position.
    func clearArea() { searchArea() }

    /// Searches a ZIP, a county or a circle chosen on the map, in place of any other area.
    func searchArea(zip: String = "", county: String = "", circle: MapCircle? = nil) {
        position = nil
        draft.postalCode = zip
        draft.county = county
        (draft.savedCenter, draft.mapCircle) = (nil, circle)
        draft.radiusKm = 0
        var query = applied
        query.postalCode = zip
        query.county = county
        (query.savedCenter, query.mapCircle) = (nil, circle)
        query.radiusKm = 0
        query.page = 1
        load(query)
    }

    /// Takes a filter off the results and its field, and leaves other edits in the fields alone.
    func remove(_ filter: DiscoveryFilter) {
        draft = draft.without(filter)
        load(applied.without(filter))
    }

    func clearFilters() {
        draft = draft.cleared()
        load(applied.cleared())
    }

    func show(page: Int) {
        var query = applied
        query.page = page
        load(query)
    }

    /// A list left on screen for more than a day is no longer shown as it was.
    func refreshIfExpired(now: Date = Date()) {
        guard !isLocating, case .loaded(let result) = phase,
              !DiscoveryCache.isCurrent(result.page.fetchedAt, at: now) else { return }
        // A day-old position is not used again.
        if position == nil { load(applied) } else { clearArea() }
    }

    private func stopLocating() {
        locating?.cancel()
        locating = nil
        isLocating = false
    }

    private func load(_ query: DiscoveryQuery) {
        stopLocating()
        loading?.cancel()
        locationProblem = nil
        // Another area replaces the phone's position, which is then forgotten.
        if !query.postalCode.isEmpty || !query.county.isEmpty || query.savedCenter != nil || query.mapCircle != nil {
            position = nil
        }
        applied = query
        phase = .loading
        let position = position
        loading = Task {
            let next: Phase
            do { next = .loaded(try await repository.load(query, position: position)) }
            catch { next = .failed(error as? DiscoveryFailure ?? .failed) }
            // An answer to a search that has since been replaced is dropped.
            if !Task.isCancelled { phase = next }
        }
    }
}
