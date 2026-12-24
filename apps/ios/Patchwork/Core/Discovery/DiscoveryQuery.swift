import Foundation

enum DiscoveryFailure: Error, Equatable {
    case invalidQuery, notFound, maintenance, failed
}

enum DiscoveryKind: String, CaseIterable {
    /// `posts` is requests and offers together, as when the web app has no type filter.
    case requests, offers, posts, resources, volunteers, organizations

    var path: String {
        switch self {
        case .requests, .offers, .posts: "/query/feed"
        case .resources: "/query/directory"
        case .volunteers: "/query/volunteers"
        case .organizations: "/organizations"
        }
    }

    var isPosts: Bool { postType != nil || self == .posts }
    var postType: String? {
        switch self {
        case .requests: "request"
        case .offers: "offer"
        default: nil
        }
    }
    /// Only these can be searched near a ZIP, a county or the phone's position, and have categories.
    var usesArea: Bool { isPosts || self == .resources }

    var categories: [String] {
        if self == .resources { ["food-bank", "shelter", "clinic", "legal-aid", "hotline", "library", "other"] }
        else if isPosts { ["food", "shelter", "medical", "transport", "childcare", "other"] }
        else { [] }
    }

    var statuses: [String] {
        switch self {
        case .requests, .offers, .posts: ["open", "in-progress", "resolved", "closed"]
        case .resources: ["unverified", "community-verified", "partner-verified"]
        case .volunteers: ["immediate", "within-24h", "scheduled", "unavailable"]
        case .organizations: []
        }
    }
}

enum DiscoveryDataset: String, CaseIterable {
    case all, community, demo
}

/// The area someone chose on the map of places: its middle, rounded to about 1 km, and how far it reaches.
struct MapCircle: Equatable {
    let center: GeoPoint
    let radiusKm: Int
}

/// One public search. Empty text means no choice.
struct DiscoveryQuery: Equatable {
    static let pageSize = 20
    static let searchLimit = 120

    var kind: DiscoveryKind
    var search = ""
    var postalCode = ""
    /// A five-digit county code, or a county with its state.
    var county = ""
    var category = ""
    var status: String
    var dataset = DiscoveryDataset.all
    var page = 1
    /// For resources.
    var service = ""
    var program = ""
    var includeLibraries = false
    /// How far a ZIP or position search reaches. Zero means `defaultDistanceKm`.
    var radiusKm = 0
    /// The point of an opened saved search that names no ZIP or county, already rounded to about 1 km.
    var savedCenter: GeoPoint?
    /// For requests and offers. Zero means no choice, for both.
    var urgency = 0
    var maxAgeHours = 0
    /// In place of a ZIP or a county. For resources.
    var mapCircle: MapCircle?

    /// Requests and offers start on open ones, as the web app's do.
    init(_ kind: DiscoveryKind = .requests) {
        self.kind = kind
        status = kind.isPosts ? "open" : ""
    }

    /// The start of `text` that fits the server's limit, which counts UTF-16 units, in whole characters.
    static func clipped(_ text: String) -> String {
        var length = 0
        return String(text.prefix {
            length += $0.utf16.count
            return length <= searchLimit
        })
    }

    /// The public point of the ZIP or county that was entered, or nil when neither was.
    func areaPoint(_ geography: () throws -> PublicGeography) throws -> PublicGeography.Point? {
        let (code, name) = (trimmed.postalCode, trimmed.county)
        if code.isEmpty && name.isEmpty { return nil }
        guard code.isEmpty || name.isEmpty else { throw DiscoveryFailure.invalidQuery }
        let places = try geography()
        guard let point = name.isEmpty ? places.postalPoint(code) : places.countyPoint(name) else {
            throw DiscoveryFailure.invalidQuery
        }
        return point
    }

    /// `position` is the phone's, when the person is searching by it. It is not part of the query,
    /// so that it cannot be kept with one.
    /// `map` asks for the map of the whole search in place of a page of it: counts, or places.
    func url(base: URL, position: GeoPoint? = nil, map: Bool = false, adding more: [(String, String)] = [],
             geography: () throws -> PublicGeography) throws -> URL {
        let query = trimmed
        guard (1...100_000).contains(page), query.search.utf16.count <= Self.searchLimit,
              (0...5).contains(urgency), (0...8760).contains(maxAgeHours), (0...250).contains(radiusKm) else {
            throw DiscoveryFailure.invalidQuery
        }
        var items = [("searchText", query.search), ("page", String(page)), ("pageSize", String(map ? 1 : Self.pageSize)),
                     ("dataset", dataset.rawValue)]
        if !status.isEmpty, kind != .organizations {
            items.append((kind == .volunteers ? "availability" : "status", status))
        }
        if let type = kind.postType { items.append(("postType", type)) }
        if kind.isPosts {
            // The web app's five levels on the server's four.
            if urgency > 0 { items.append(("minimumUrgency", ["low", "low", "medium", "high", "critical"][urgency - 1])) }
            if maxAgeHours > 0 { items.append(("freshnessHours", String(maxAgeHours))) }
        }
        if kind == .resources {
            if !service.isEmpty { items.append(("service", service)) }
            if !program.isEmpty { items.append(("program", program)) }
            if includeLibraries { items.append(("includeLibraries", "true")) }
        }
        if kind.usesArea {
            if !category.isEmpty { items.append(("category", category)) }
            items += try query.area(position: position, geography)
        }
        return try Self.url(base: base, path: path(map: map), items: items + more)
    }

    private func path(map: Bool) -> String {
        if !map { return kind.path }
        return kind == .resources ? "/query/resource-map" : "/query/map"
    }

    /// How far the search reaches around its ZIP or county.
    func reachKm(around point: PublicGeography.Point) -> Double {
        // A county reaches at least across itself; a ZIP reaches as far as the person says.
        trimmed.county.isEmpty ? chosenKm : point.countyRadiusKm
    }

    private var chosenKm: Double { Double(radiusKm > 0 ? radiusKm : Self.defaultDistanceKm) }

    private var trimmed: DiscoveryQuery {
        var query = self
        query.search = search.trimmingCharacters(in: .whitespacesAndNewlines)
        query.postalCode = postalCode.trimmingCharacters(in: .whitespacesAndNewlines)
        query.county = county.trimmingCharacters(in: .whitespacesAndNewlines)
        return query
    }

    private func area(position: GeoPoint?, _ geography: () throws -> PublicGeography) throws -> [(String, String)] {
        let point = try areaPoint(geography)
        // One area at a time.
        guard [point != nil, position != nil, savedCenter != nil, mapCircle != nil].filter({ $0 }).count <= 1 else {
            throw DiscoveryFailure.invalidQuery
        }
        // Requests and offers for a ZIP are matched by the ZIP itself, as on the web.
        if kind.isPosts && !postalCode.isEmpty { return [("postalCode", postalCode)] }
        let center: (latitude: Double, longitude: Double, radius: Double)
        if let near = position ?? savedCenter {
            center = (near.latitude, near.longitude, chosenKm)
        } else if let mapCircle {
            center = (mapCircle.center.latitude, mapCircle.center.longitude, Double(mapCircle.radiusKm))
        } else if let point {
            center = (point.latitude, point.longitude, reachKm(around: point))
        } else {
            return []
        }
        return [("latitude", String(center.latitude)), ("longitude", String(center.longitude)),
                ("radiusKm", String(center.radius))]
    }

    static func url(base: URL, path: String, items: [(String, String)]) throws -> URL {
        var root = base.absoluteString
        while root.hasSuffix("/") { root.removeLast() }
        guard var components = URLComponents(string: root + path) else { throw DiscoveryFailure.invalidQuery }
        components.queryItems = items.map { URLQueryItem(name: $0.0, value: $0.1) }
        // The server reads a bare plus sign as a space.
        components.percentEncodedQuery = components.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        guard let url = components.url else { throw DiscoveryFailure.invalidQuery }
        return url
    }
}
