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

    func load(_ query: DiscoveryQuery) async throws -> DiscoveryResult {
        let url = try query.url(base: baseURL) {
            // Read once, and only for a search that needs it.
            if let geography { return geography }
            let read = try PublicGeography(directory: geographyDirectory)
            geography = read
            return read
        }
        do {
            let page = try PublicDiscoveryDecoder.page(await api.get(url), for: query, fetchedAt: cache.now())
            cache.write(page, for: url)
            return DiscoveryResult(page: page)
        } catch let failure as DiscoveryFailure where failure == .maintenance || failure == .failed {
            // A refused or unknown search has no saved copy to show.
            guard let page = cache.read(url) else { throw failure }
            return DiscoveryResult(page: page, savedBecause: failure)
        }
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
