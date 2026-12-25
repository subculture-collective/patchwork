import Foundation
import Observation

/// Where the map should go next: to fit `box`, or straight to a zoom around the point it shows.
struct MapMove: Equatable {
    var box: MapBox?
    let zoom: Double

    static let start = MapMove(box: MapBox(west: -124.8, south: 24.5, east: -66.9, north: 49.4), zoom: 0)
}

/// What one map draws over the base map: counted areas, or public places.
enum MapOverlay: Equatable {
    case areas(MapDrawing), pins([MapPin])
}

/// The counted areas on the map.
struct MapDrawing: Equatable {
    /// The states whose county and ZIP boundary files are needed.
    let counties, zips: Set<String>
    let areas: [MapArea]
    /// Only counted ZIPs and the chosen one are outlined.
    let zipIds: [String]
    let selected: String
}

/// The drawn map beside the list: its files, its place and what failed. It keeps its place in memory only,
/// while the app runs. What is on it is up to `RequestMapModel` and `PlaceMapModel`.
@MainActor @Observable
class MapModel {
    let zooms: ClosedRange<Double>
    private(set) var files: MapFiles?
    private(set) var isUnavailable = false
    private(set) var isDrawn = false
    /// Map files whose last try failed.
    private(set) var failed: Set<URL> = []
    /// Counts the times the map was asked to start again, so that each one starts a new map.
    private(set) var attempt = 0
    private(set) var camera: MapCamera?
    var view: MapBox?
    var move: MapMove? = .start
    /// The work in progress, so that tests can wait for it.
    private(set) var finding: Task<Void, Never>?

    let repository: DiscoveryRepository
    private let site: URL
    private let api: PublicAPI

    /// `site` is the web app's, which has the map's files.
    init(repository: DiscoveryRepository, site: URL, api: PublicAPI, zooms: ClosedRange<Double>) {
        self.repository = repository
        self.site = site
        self.api = api
        self.zooms = zooms
    }

    var tilesFailed: Bool { files.map { failed.contains($0.archive) } ?? false }
    var boundariesFailed: Bool { files.map { files in failed.contains { $0 != files.archive } } ?? false }
    /// The server's answer for this map could not be read.
    var answerFailed: Bool { false }
    var hasProblem: Bool { isUnavailable || tilesFailed || boundariesFailed || answerFailed }
    /// What the map draws now, or nothing new.
    var overlay: MapOverlay? { nil }

    func findFiles() {
        guard files == nil, finding == nil, !isUnavailable else { return }
        finding = Task {
            let found = try? await MapFiles.load(from: site, api: api)
            finding = nil
            if let found { files = found } else { unavailable() }
        }
    }

    /// Tries everything that failed again. The address of the map may have changed, so it is read again too.
    func retry() {
        guard isUnavailable || tilesFailed || boundariesFailed else { return }
        files = nil
        isUnavailable = false
        isDrawn = false
        failed = []
        attempt += 1
        findFiles()
    }

    func zoom(by steps: Double) {
        guard let zoom = move?.zoom ?? camera?.zoom else { return }
        move = MapMove(zoom: min(max(zoom + steps, zooms.lowerBound), zooms.upperBound))
    }

    /// The map stands still at `camera` and shows `view`.
    func moved(_ camera: MapCamera, _ view: MapBox) {
        self.camera = camera
        self.view = view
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
}
