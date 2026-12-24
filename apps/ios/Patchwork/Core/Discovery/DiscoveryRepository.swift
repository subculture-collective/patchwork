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

    /// A search by the phone's `position`, or around a saved point that may have been one, is never read
    /// from or written to the saved copies: its address holds the point. `isPublicPoint` says that the
    /// position is the app's own preview area, whose copies are kept.
    func load(_ query: DiscoveryQuery, position: GeoPoint? = nil,
              isPublicPoint: Bool = false) async throws -> DiscoveryResult {
        let sent = query.kind.usesArea ? position : nil
        let saved = query.kind.usesArea ? query.savedCenter : nil
        let url = try query.url(base: baseURL, position: sent) { try places() }
        let key = (sent == nil || isPublicPoint) && saved == nil ? url : nil
        // The server sends no distance for resources, so it is measured from the point searched, as on the web.
        var origin: GeoPoint?
        if query.kind == .resources {
            let point = try query.areaPoint { try places() }
            origin = sent ?? saved ?? point.map { GeoPoint(latitude: $0.latitude, longitude: $0.longitude) }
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

    func organization(id: String) async throws -> PublicListing {
        let url = try DiscoveryQuery.url(base: baseURL, path: "/organizations/profile", items: [("id", id)])
        return try PublicDiscoveryDecoder.organizationProfile(await api.get(url))
    }

    /// One resource's page. It always asks the server: nothing about it is saved.
    func listing(uri: String, dataset: DiscoveryDataset, now: Date = Date()) async throws -> ResourceListing {
        let url = try DiscoveryQuery.url(base: baseURL, path: "/query/directory-resource",
                                         items: [("uri", uri), ("dataset", dataset.rawValue)])
        return try ResourceListing.decode(await api.get(url), uri: uri, now: now)
    }
}
