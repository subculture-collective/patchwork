import Foundation

/// What the map shows at a zoom. MapLibre counts zoom in 512-pixel tiles, so each number is one lower than
/// on the web. `zoom` is where the level's button goes; the level itself starts at `from`.
enum MapLevel: String, CaseIterable {
    case states, counties, zips

    var from: Double {
        switch self {
        case .states: 0
        case .counties: 6
        case .zips: 9
        }
    }
    var zoom: Double { self == .states ? 4 : from + 1 }
    /// Far enough past `from` that rounding does not drop the map back a level.
    var inside: Double { from + 0.1 }

    static func at(_ zoom: Double) -> MapLevel { allCases.last { zoom >= $0.from } ?? .states }
}

/// Degrees. A box across the date line has a west below -180.
struct MapBox: Equatable {
    let west, south, east, north: Double

    init(west: Double, south: Double, east: Double, north: Double) {
        (self.west, self.south, self.east, self.north) = (west, south, east, north)
    }

    /// A square as wide as the circle. It only sets how far the map zooms.
    init(around point: PublicGeography.Point, radiusKm: Double) {
        let high = radiusKm / 111
        let wide = high / cos(point.latitude * .pi / 180)
        self.init(west: point.longitude - wide, south: point.latitude - high,
                  east: point.longitude + wide, north: point.latitude + high)
    }

    func meets(_ other: MapBox) -> Bool {
        south <= other.north && north >= other.south
            && [-360.0, 0, 360].contains { west + $0 <= other.east && east + $0 >= other.west }
    }

    /// The states' bounds, by ID, from the shared map package.
    static func states(_ file: URL) throws -> [String: MapBox] {
        try JSONDecoder().decode([String: [Double]].self, from: Data(contentsOf: file)).mapValues {
            guard $0.count == 4 else { throw DiscoveryFailure.failed }
            return MapBox(west: $0[0], south: $0[1], east: $0[2], north: $0[3])
        }
    }
}

struct MapCamera: Equatable {
    let latitude, longitude, zoom: Double
}

/// The server's counts. Each cell is one published ZIP or county, never a person's place.
struct MapCounts: Decodable {
    struct Cell: Decodable {
        let count: Int
        let countyId, postalCode: String?
    }

    let requestCount, locatedRequestCount: Int
    let truncated: Bool?
    let cells: [Cell]

    static func decode(_ data: Data) throws -> MapCounts {
        struct Answer: Decodable { let aggregates: MapCounts }
        let counts = try Readback.decode(Answer.self, from: data).aggregates
        guard counts.locatedRequestCount >= 0, counts.locatedRequestCount <= counts.requestCount,
              counts.cells.allSatisfy({ $0.count >= 0 }) else { throw DiscoveryFailure.failed }
        return counts
    }
}

/// A state, county or ZIP with its count, at its published reference point.
struct MapArea: Equatable, Identifiable {
    let id: String
    let level: MapLevel
    let label: String
    let latitude, longitude: Double
    let box: MapBox
    let stateId: String
    var countyId = ""
    var count = 0
}

/// The counted areas of each level, largest count first.
struct MapAreas: Equatable {
    let byLevel: [MapLevel: [MapArea]]
    let total, located: Int
    let truncated: Bool

    subscript(level: MapLevel) -> [MapArea] { byLevel[level] ?? [] }

    /// Matches that name a county and no ZIP, so no ZIP area shows them.
    var countyOnly: Int {
        func sum(_ level: MapLevel) -> Int { self[level].reduce(0) { $0 + $1.count } }
        return sum(.counties) - sum(.zips)
    }

    /// What the list beside the map offers: everything in the chosen area, or everything on screen.
    func listed(_ level: MapLevel, in focus: MapArea?, view: MapBox?) -> [MapArea] {
        self[level].filter { area in
            if level == .states { return true }
            guard let focus else { return view?.meets(area.box) ?? true }
            return focus.level == .counties && level == .zips ? area.countyId == focus.id : area.stateId == focus.stateId
        }
    }
}

/// Turns IDs into places, from the same published files the web app and the server use.
struct MapPlaces {
    private let geography: PublicGeography
    private let bounds: [String: MapBox]
    private var states: [String: MapArea] = [:]

    init(_ geography: PublicGeography, bounds: [String: MapBox]) {
        self.geography = geography
        self.bounds = bounds
        for (id, counties) in Dictionary(grouping: geography.countyIDs.compactMap(county), by: \.stateId) {
            guard let box = bounds[id], let name = geography.name(id) else { continue }
            // The middle of its counties, which unlike the middle of the box is on land.
            let latitude = counties.reduce(0) { $0 + $1.latitude } / Double(counties.count)
            let longitude = counties.reduce(0) { $0 + ($1.longitude > box.east ? $1.longitude - 360 : $1.longitude) }
                / Double(counties.count)
            states[id] = MapArea(id: id, level: .states, label: name, latitude: latitude, longitude: longitude,
                                 box: box, stateId: id)
        }
    }

    func area(_ level: MapLevel, _ id: String) -> MapArea? {
        switch level {
        case .states: states[id]
        case .counties: county(id)
        case .zips: zip(id)
        }
    }

    /// A county by its code, or as "Cook County, Illinois".
    func county(_ name: String) -> MapArea? {
        guard let id = geography.countyID(name), let label = geography.countyLabel(id),
              let point = geography.countyPoint(id) else { return nil }
        return MapArea(id: id, level: .counties, label: label, latitude: point.latitude, longitude: point.longitude,
                       box: MapBox(around: point, radiusKm: point.radiusKm), stateId: String(id.prefix(2)), countyId: id)
    }

    private func zip(_ id: String) -> MapArea? {
        guard let point = geography.postalPoint(id), let county = geography.postalArea(id)?.countyId,
              let label = geography.countyLabel(county) else { return nil }
        return MapArea(id: id, level: .zips, label: "\(id), \(label)", latitude: point.latitude,
                       longitude: point.longitude, box: MapBox(around: point, radiusKm: point.radiusKm),
                       stateId: String(county.prefix(2)), countyId: county)
    }

    /// The states whose boundary files `view` needs.
    func states(in view: MapBox) -> Set<String> { Set(bounds.filter { view.meets($0.value) }.keys) }

    func areas(_ counts: MapCounts) -> MapAreas {
        var sums: [MapLevel: [String: Int]] = [:]
        for cell in counts.cells where cell.count > 0 {
            // An ID this app does not know stays in the list and off the map.
            let zip = cell.countyId == nil ? cell.postalCode ?? "" : nil
            guard let county = cell.countyId ?? zip.flatMap({ geography.postalArea($0)?.countyId }),
                  geography.countyLabel(county) != nil else { continue }
            sums[.states, default: [:]][String(county.prefix(2)), default: 0] += cell.count
            sums[.counties, default: [:]][county, default: 0] += cell.count
            if let zip { sums[.zips, default: [:]][zip, default: 0] += cell.count }
        }
        let byLevel = sums.reduce(into: [MapLevel: [MapArea]]()) { all, level in
            all[level.key] = level.value.compactMap { id, count in
                var area = area(level.key, id)
                area?.count = count
                return area
            }.sorted { ($1.count, $0.label) < ($0.count, $1.label) }
        }
        return MapAreas(byLevel: byLevel, total: counts.requestCount, located: counts.locatedRequestCount,
                        truncated: counts.truncated ?? false)
    }
}
