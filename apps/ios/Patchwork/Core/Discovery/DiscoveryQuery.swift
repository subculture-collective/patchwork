import Foundation

enum DiscoveryFailure: Error, Equatable {
    case invalidQuery, notFound, maintenance, failed
}

enum DiscoveryKind: String, CaseIterable {
    case requests, offers, resources, volunteers, organizations

    var path: String {
        switch self {
        case .requests, .offers: "/query/feed"
        case .resources: "/query/directory"
        case .volunteers: "/query/volunteers"
        case .organizations: "/organizations"
        }
    }

    var isPosts: Bool { self == .requests || self == .offers }
    /// Only these can be searched near a ZIP or a county, and have categories.
    var usesArea: Bool { isPosts || self == .resources }

    var categories: [String] {
        if self == .resources { ["food-bank", "shelter", "clinic", "legal-aid", "hotline", "library", "other"] }
        else if isPosts { ["food", "shelter", "medical", "transport", "childcare", "other"] }
        else { [] }
    }

    var statuses: [String] {
        switch self {
        case .requests, .offers: ["open", "in-progress", "resolved", "closed"]
        case .resources: ["unverified", "community-verified", "partner-verified"]
        case .volunteers: ["immediate", "within-24h", "scheduled", "unavailable"]
        case .organizations: []
        }
    }
}

enum DiscoveryDataset: String, CaseIterable {
    case all, community, demo
}

/// One public search. Empty text means no choice.
struct DiscoveryQuery: Equatable {
    static let pageSize = 20
    static let searchLimit = 120

    private(set) var kind: DiscoveryKind
    var search = ""
    var postalCode = ""
    /// A five-digit county code, or a county with its state.
    var county = ""
    var category = ""
    var status: String
    var dataset = DiscoveryDataset.all
    var page = 1

    /// Requests and offers start on open ones, as the web app's do.
    init(_ kind: DiscoveryKind = .requests) {
        self.kind = kind
        status = kind.isPosts ? "open" : ""
    }

    func url(base: URL, geography: () throws -> PublicGeography) throws -> URL {
        var trimmed = self
        trimmed.search = search.trimmingCharacters(in: .whitespacesAndNewlines)
        trimmed.postalCode = postalCode.trimmingCharacters(in: .whitespacesAndNewlines)
        trimmed.county = county.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (1...100_000).contains(page), trimmed.search.utf16.count <= Self.searchLimit else {
            throw DiscoveryFailure.invalidQuery
        }
        var items = [("searchText", trimmed.search), ("page", String(page)), ("pageSize", String(Self.pageSize)),
                     ("dataset", dataset.rawValue)]
        if !status.isEmpty, kind != .organizations {
            items.append((kind == .volunteers ? "availability" : "status", status))
        }
        if kind.isPosts { items.append(("postType", kind == .offers ? "offer" : "request")) }
        if kind.usesArea {
            if !category.isEmpty { items.append(("category", category)) }
            items += try trimmed.area(geography)
        }
        return try Self.url(base: base, path: kind.path, items: items)
    }

    private func area(_ geography: () throws -> PublicGeography) throws -> [(String, String)] {
        if postalCode.isEmpty && county.isEmpty { return [] }
        guard postalCode.isEmpty || county.isEmpty else { throw DiscoveryFailure.invalidQuery }
        let places = try geography()
        let point = county.isEmpty ? places.postalPoint(postalCode) : places.countyPoint(county)
        guard let point else { throw DiscoveryFailure.invalidQuery }
        // Requests and offers for a ZIP are matched by the ZIP itself, as on the web.
        if kind.isPosts && !postalCode.isEmpty { return [("postalCode", postalCode)] }
        // A county reaches at least across itself; a ZIP reaches as far as the web app's default.
        let radius = county.isEmpty ? 20 : max(25, point.radiusKm)
        return [("latitude", String(point.latitude)), ("longitude", String(point.longitude)), ("radiusKm", String(radius))]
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
