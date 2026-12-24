import Foundation

struct DiscoveryResult: Equatable {
    let page: PublicPage
    /// Why this is a saved copy rather than a fresh answer. Nil when it is fresh.
    var savedBecause: DiscoveryFailure?
}

/// Public discovery: asks the server first and falls back to the saved list.
actor DiscoveryRepository {
    private let baseURL: URL
    private let geographyDirectory: URL
    private let api: PublicAPI
    private let cache: DiscoveryCache
    private var geography: PublicGeography?
    private var counties: [(label: String, point: GeoPoint)]?

    init(baseURL: URL, geographyDirectory: URL, api: PublicAPI = PublicAPI(), cache: DiscoveryCache = .onThisPhone) {
        self.baseURL = baseURL
        self.geographyDirectory = geographyDirectory
        self.api = api
        self.cache = cache
    }

    /// The packaged ZIP and county points, read once and only when something needs them.
    func places() throws -> PublicGeography {
        if let geography { return geography }
        let places = try PublicGeography(directory: geographyDirectory)
        geography = places
        return places
    }

    /// Whether the app knows this ZIP. Answered from the bundled list, without a request.
    func knows(postalCode: String) -> Bool {
        (try? places().postalPoint(postalCode)) != nil
    }

    /// A search by the phone's `position`, around a saved point that may have been one, or of an area chosen on
    /// the map is never read from or written to the saved copies: its address holds the point. `isPublicPoint`
    /// says that the position is the app's own preview area, whose copies are kept.
    func load(_ query: DiscoveryQuery, position: GeoPoint? = nil,
              isPublicPoint: Bool = false) async throws -> DiscoveryResult {
        let sent = query.kind.usesArea ? position : nil
        let chosen = query.kind.usesArea ? query.savedCenter ?? query.mapCircle?.center : nil
        let url = try query.url(base: baseURL, position: sent) { try places() }
        let key = (sent == nil || isPublicPoint) && chosen == nil ? url : nil
        // The server sends no distance for resources, so it is measured from the point searched, as on the web.
        var origin: GeoPoint?
        if query.kind == .resources {
            let point = try query.areaPoint { try places() }
            origin = sent ?? chosen ?? point.map { GeoPoint(latitude: $0.latitude, longitude: $0.longitude) }
        }
        do {
            let page = try PublicDiscoveryDecoder.page(await api.get(url), for: query, fetchedAt: cache.now(),
                                                       origin: origin)
            if let key { cache.write(page, for: key) }
            return DiscoveryResult(page: page)
        } catch let failure as DiscoveryFailure where failure == .maintenance || failure == .failed {
            // A refused or unknown search has no saved copy to show.
            guard let key, let page = cache.read(key) else { throw failure }
            return DiscoveryResult(page: page, savedBecause: failure)
        }
    }

    func mapPlaces(stateBounds: URL) throws -> MapPlaces {
        try MapPlaces(places(), bounds: MapBox.states(stateBounds))
    }

    /// The counts for the map, with the list's filters and its ZIP or county.
    func mapAreas(_ query: DiscoveryQuery, in areas: MapPlaces) async throws -> MapAreas {
        let url = try query.url(base: baseURL, map: true, geography: { try places() })
        // One count for every ZIP and county can take several megabytes.
        return areas.areas(try MapCounts.decode(await api.get(url, limit: 8 * 1024 * 1024)))
    }

    /// The approved public addresses in `view`, with the list's filters and area. The server sends only addresses
    /// that are approved now, so this is never saved.
    func placeMap(_ query: DiscoveryQuery, in view: MapBox) async throws -> PlaceMap {
        let url = try query.url(base: baseURL, map: true, adding: view.viewport, geography: { try places() })
        var map = try PlaceMap.decode(await api.get(url, limit: 2 * 1024 * 1024))
        if map.cells.contains(where: \.members.isEmpty) {
            let counties = try readCounties()
            for index in map.cells.indices where map.cells[index].members.isEmpty {
                let point = GeoPoint(latitude: map.cells[index].latitude, longitude: map.cells[index].longitude)
                map.cells[index].near = counties.min { $0.point.kilometers(to: point) < $1.point.kilometers(to: point) }?.label ?? ""
            }
        }
        return map
    }

    /// Where the search's ZIP or county is, or nil for one without.
    func searchedBox(_ query: DiscoveryQuery) throws -> MapBox? {
        try query.areaPoint { try places() }.map { MapBox(around: $0, radiusKm: query.reachKm(around: $0)) }
    }

    private func readCounties() throws -> [(label: String, point: GeoPoint)] {
        if let counties { return counties }
        let geography = try places()
        let found = geography.countyIDs.compactMap { id -> (label: String, point: GeoPoint)? in
            guard let label = geography.countyLabel(id), let point = geography.countyPoint(id) else { return nil }
            return (label, GeoPoint(latitude: point.latitude, longitude: point.longitude))
        }
        counties = found
        return found
    }

    func organization(id: String) async throws -> PublicListing {
        let url = try DiscoveryQuery.url(base: baseURL, path: "/organizations/profile", items: [("id", id)])
        return try PublicDiscoveryDecoder.organizationProfile(await api.get(url))
    }

    /// The public request or offer that a link names. It always asks the server: nothing about it is saved.
    func post(uri: String) async throws -> PublicListing {
        let url = try DiscoveryQuery.url(base: baseURL, path: "/query/aid-post", items: [("uri", uri)])
        return try PublicDiscoveryDecoder.post(await api.get(url), uri: uri)
    }

    /// One resource's page. It always asks the server: nothing about it is saved.
    func listing(uri: String, dataset: DiscoveryDataset, now: Date = Date()) async throws -> ResourceListing {
        let url = try DiscoveryQuery.url(base: baseURL, path: "/query/directory-resource",
                                         items: [("uri", uri), ("dataset", dataset.rawValue)])
        return try ResourceListing.decode(await api.get(url), uri: uri, now: now)
    }
}
