import Foundation
import Observation

/// Where the map should go next: to fit `box`, or straight to a zoom around the point it shows.
struct MapMove: Equatable {
    var box: MapBox?
    let zoom: Double

    static let start = MapMove(box: MapBox(west: -124.8, south: 24.5, east: -66.9, north: 49.4), zoom: 0)
}

/// What the map draws over the base map.
struct MapDrawing: Equatable {
    /// The states whose county and ZIP boundary files are needed.
    let counties, zips: Set<String>
    let areas: [MapArea]
    /// Only counted ZIPs and the chosen one are outlined.
    let zipIds: [String]
    let selected: String
}

/// The map beside the list. It keeps its place in memory only, while the app runs. It never knows the phone's
/// position: `open` takes the list's query, which does not hold it.
@MainActor @Observable
final class RequestMapModel {
    static let zooms = 1.0...14.0

    private(set) var level = MapLevel.states
    /// The state or county someone opened. The ZIP they chose is in the list's own query.
    private(set) var focus: MapArea?
    private(set) var zip: MapArea?
    private(set) var areas: MapAreas?
    private(set) var countsFailed = false
    private(set) var files: MapFiles?
    private(set) var isUnavailable = false
    private(set) var isDrawn = false
    /// Map files whose last try failed.
    private(set) var failed: Set<URL> = []
    /// Counts the times the map was asked to start again, so that each one starts a new map.
    private(set) var attempt = 0
    private(set) var camera: MapCamera?
    private(set) var view: MapBox?
    private(set) var move: MapMove? = .start
    /// The work in progress, so that tests can wait for it.
    private(set) var counting: Task<Void, Never>?
    private(set) var finding: Task<Void, Never>?

    private let repository: DiscoveryRepository
    private let site, stateBounds: URL
    private let api: PublicAPI
    private var places: MapPlaces?
    private var query: DiscoveryQuery?

    /// `site` is the web app's, which has the map's files.
    init(repository: DiscoveryRepository, site: URL, stateBounds: URL, api: PublicAPI = PublicAPI()) {
        self.repository = repository
        self.site = site
        self.stateBounds = stateBounds
        self.api = api
    }

    var tilesFailed: Bool { files.map { failed.contains($0.archive) } ?? false }
    var boundariesFailed: Bool { files.map { files in failed.contains { $0 != files.archive } } ?? false }
    var hasProblem: Bool { isUnavailable || tilesFailed || boundariesFailed || countsFailed }
    var listed: [MapArea] { areas?.listed(level, in: focus, view: view) ?? [] }

    /// Shows the counts for the list's `next` query and goes to the ZIP or county it names.
    func open(_ next: DiscoveryQuery) {
        if files == nil && finding == nil && !isUnavailable { findFiles() }
        var asked = next
        // The page and the distance change nothing here.
        asked.page = 1
        asked.radiusKm = 0
        guard asked != query else { return }
        let last = query
        query = asked
        areas = nil
        countsFailed = false
        counting?.cancel()
        counting = Task {
            if places == nil { places = try? await repository.mapPlaces(stateBounds: stateBounds) }
            guard !Task.isCancelled else { return }
            guard let places else { return countsFailed = true }
            let chosen = asked.postalCode.isEmpty ? places.county(asked.county) : places.area(.zips, asked.postalCode)
            zip = chosen?.level == .zips ? chosen : nil
            if let chosen, asked.postalCode != last?.postalCode || asked.county != last?.county {
                focus = places.area(.counties, chosen.countyId)
                level = .zips
                move = MapMove(box: chosen.box, zoom: MapLevel.zips.inside)
            }
            let counted = try? await repository.mapAreas(asked, in: places)
            guard !Task.isCancelled else { return }
            areas = counted
            countsFailed = counted == nil
        }
    }

    private func findFiles() {
        finding = Task {
            files = try? await MapFiles.load(from: site, api: api)
            isUnavailable = files == nil
            finding = nil
        }
    }

    /// Tries everything that failed again. The address of the map may have changed, so it is read again too.
    func retry() {
        if isUnavailable || tilesFailed || boundariesFailed {
            files = nil
            isUnavailable = false
            isDrawn = false
            failed = []
            attempt += 1
            if finding == nil { findFiles() }
        }
        if countsFailed, let asked = query {
            query = nil
            open(asked)
        }
    }

    /// Opens a state or a county, from the map or from its button.
    func open(_ area: MapArea) {
        focus = area
        level = area.level == .states ? .counties : .zips
        move = MapMove(box: area.box, zoom: level.inside)
    }

    func show(_ next: MapLevel) {
        // A county is not open any more once its state, or the whole country, is on screen.
        switch next {
        case .states: focus = nil
        case .counties: focus = focus.flatMap { places?.area(.states, $0.stateId) }
        case .zips: break
        }
        level = next
        move = MapMove(zoom: next.zoom)
    }

    func zoom(by steps: Double) {
        guard let zoom = move?.zoom ?? camera?.zoom else { return }
        move = MapMove(zoom: min(max(zoom + steps, Self.zooms.lowerBound), Self.zooms.upperBound))
    }

    /// The map stands still at `camera` and shows `view`.
    func moved(_ camera: MapCamera, _ view: MapBox) {
        self.camera = camera
        self.view = view
        level = .at(camera.zoom)
        if let focus, !view.meets(focus.box) { self.focus = nil }
    }

    func arrived(_ move: MapMove) {
        if self.move == move { self.move = nil }
    }

    /// A new map has to prove itself again.
    func started() { isDrawn = false }
    func drawn() { isDrawn = true }

    func unavailable() {
        files = nil
        isUnavailable = true
        isDrawn = false
        view = nil
    }

    func read(_ file: URL, _ read: Bool) {
        // Nothing is on screen yet that would be worth keeping without the archive.
        if !read && file == files?.archive && !isDrawn { return unavailable() }
        if read { failed.remove(file) } else { failed.insert(file) }
    }

    /// The files and counts the map draws now, or nothing new before the first camera position and while
    /// the map is about to move: the level is already the next one then, and the view still the old one.
    var drawing: MapDrawing? {
        guard let places, let view, move == nil else { return nil }
        let near = places.states(in: view)
        let zips = areas?[.zips].filter { near.contains($0.stateId) } ?? []
        let withZips = Set((zips + [zip].compactMap { $0 }).map(\.stateId))
        return MapDrawing(counties: level == .states ? [] : near,
                          // A state without a counted ZIP needs no file.
                          zips: level == .zips ? withZips.intersection(near) : [],
                          areas: areas?[level].filter { view.meets($0.box) } ?? [],
                          zipIds: (zips + [zip].compactMap { $0 }).map(\.id), selected: (zip ?? focus)?.id ?? "")
    }

    func area(_ level: MapLevel, _ id: String) -> MapArea? { places?.area(level, id) }
}
