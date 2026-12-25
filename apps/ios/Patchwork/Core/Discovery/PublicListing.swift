import Foundation

/// One public request, offer, resource, volunteer or organization. Only the fields named
/// here are read from an answer, so nothing else a server adds can reach the screen or the cache.
struct PublicListing: Codable, Hashable, Identifiable {
    let id: String
    let title: String
    var summary = ""
    var origin = "visitor-created"
    /// A post's or resource's status, or a volunteer's availability.
    var status = ""
    var category = ""
    var postType = ""
    var area = ""
    var hours = ""
    var eligibility = ""
    var phone = ""
    var website = ""
    var sourceName = ""
    var sourceURL = ""
    var retrievedAt = ""
    var verifiedAt = ""
    /// When a request or offer last changed.
    var updatedAt = ""
    var nonEndorsement = ""
    var capabilities: [String] = []
    var languages: [String] = []
    var resourceURIs: [String] = []
    /// From the searched point. The server's figure, or the web app's formula where it sends none.
    var distanceKm: Double?
}

struct PublicPage: Codable, Equatable {
    let listings: [PublicListing]
    let page, total: Int
    let hasNextPage: Bool
    let fetchedAt: Date
    /// When the server last read its source data, if it says.
    let projectedAt: String?
}

/// Turns the server's public answers into listings.
enum PublicDiscoveryDecoder {
    private struct Contact: Decodable { let url, phone: String? }
    private struct Listing: Decodable { let sourceName, sourceUrl, sourceRetrievedAt: String? }
    private struct Provenance: Decodable { let sourceUrl, retrievedAt, lastVerifiedAt: String? }
    private struct ServiceArea: Decodable { let areaLabel: String? }
    private struct Freshness: Decodable { let projectedAt: String? }

    private struct Point: Decodable { let latitude, longitude: Double? }

    private struct Post: Decodable {
        let uri, title: String
        let summary, recordOrigin, status, category, postType, updatedAt: String?
        let distanceKm: Double?
    }

    private struct Resource: Decodable {
        let uri, name: String
        let recordOrigin, status, category, serviceArea, openHours, eligibilityNotes: String?
        let contact: Contact?
        let publicListing: Listing?
        let approximateGeo: Point?
        let distanceKm: Double?
    }

    private struct Volunteer: Decodable {
        let uri, displayName: String
        let bio, recordOrigin, availability: String?
        let capabilities, languages: [String]?
        let serviceArea: ServiceArea?
    }

    /// An organization's public profile has no contact details, so none are read.
    private struct Organization: Decodable {
        let id, name: String
        let description, origin, nonEndorsementLabel: String?
        let provenance: Provenance?
    }

    private struct Results<Row: Decodable>: Decodable {
        let results: [Row]
        let page, total: Int
        let hasNextPage: Bool
        let projectionFreshness: Freshness?
    }

    private struct Organizations: Decodable {
        let organizations: [Organization]
        let page, total: Int
        let hasNextPage: Bool
    }

    private struct Profile: Decodable {
        struct Linked: Decodable { let resourceUri: String }
        let organization: Organization
        let resources: [Linked]?
    }

    /// `origin` is the searched point, given only where the app has to measure the distance itself.
    static func page(_ data: Data, for query: DiscoveryQuery, fetchedAt: Date,
                     origin: GeoPoint? = nil) throws -> PublicPage {
        func build(_ listings: [PublicListing], page: Int, total: Int, hasNextPage: Bool,
                   projectedAt: String? = nil) throws -> PublicPage {
            guard listings.count <= DiscoveryQuery.pageSize, page == query.page, total >= 0 else {
                throw DiscoveryFailure.failed
            }
            return PublicPage(listings: listings, page: page, total: total, hasNextPage: hasNextPage,
                              fetchedAt: fetchedAt, projectedAt: projectedAt)
        }
        func results<Row: Decodable>(_ listing: (Row) -> PublicListing) throws -> PublicPage {
            let answer = try decode(Results<Row>.self, data)
            return try build(answer.results.map(listing), page: answer.page, total: answer.total,
                             hasNextPage: answer.hasNextPage, projectedAt: answer.projectionFreshness?.projectedAt)
        }
        switch query.kind {
        case .requests, .offers, .posts: return try results(post)
        case .resources: return try results { directoryEntry($0, origin: origin) }
        case .volunteers: return try results(volunteer)
        case .organizations:
            let answer = try decode(Organizations.self, data)
            return try build(answer.organizations.map(organization), page: answer.page, total: answer.total,
                             hasNextPage: answer.hasNextPage)
        }
    }

    /// The one request or offer at `uri`. Anything else in the answer is no match.
    static func post(_ data: Data, uri: String) throws -> PublicListing {
        struct Found: Decodable { let results: [Post] }
        guard let row = try decode(Found.self, data).results.first(where: { $0.uri == uri }) else {
            throw DiscoveryFailure.notFound
        }
        return post(row)
    }

    static func organizationProfile(_ data: Data) throws -> PublicListing {
        let answer = try decode(Profile.self, data)
        var listing = organization(answer.organization)
        listing.resourceURIs = (answer.resources ?? []).prefix(100).map(\.resourceUri)
        return listing
    }

    private static func decode<T: Decodable>(_ type: T.Type, _ data: Data) throws -> T {
        do { return try Readback.decode(type, from: data) }
        catch { throw DiscoveryFailure.failed }
    }

    private static func post(_ row: Post) -> PublicListing {
        var listing = PublicListing(id: row.uri, title: short(row.title))
        listing.summary = long(row.summary)
        listing.origin = row.recordOrigin ?? listing.origin
        listing.status = row.status ?? ""
        listing.category = row.category ?? ""
        listing.postType = row.postType ?? "request"
        listing.updatedAt = row.updatedAt ?? ""
        listing.distanceKm = distance(row.distanceKm)
        return listing
    }

    private static func distance(_ kilometers: Double?) -> Double? {
        kilometers.flatMap { $0.isFinite && $0 >= 0 ? $0 : nil }
    }

    private static func directoryEntry(_ row: Resource, origin: GeoPoint?) -> PublicListing {
        var listing = PublicListing(id: row.uri, title: short(row.name))
        listing.origin = row.recordOrigin ?? listing.origin
        listing.status = row.status ?? ""
        listing.category = row.category ?? ""
        listing.area = short(row.serviceArea)
        listing.hours = long(row.openHours)
        listing.eligibility = long(row.eligibilityNotes)
        listing.phone = short(row.contact?.phone)
        listing.website = long(row.contact?.url)
        listing.sourceName = short(row.publicListing?.sourceName)
        listing.sourceURL = long(row.publicListing?.sourceUrl)
        listing.retrievedAt = row.publicListing?.sourceRetrievedAt ?? ""
        listing.distanceKm = distance(row.distanceKm)
        if listing.distanceKm == nil, let origin, let latitude = row.approximateGeo?.latitude,
           let longitude = row.approximateGeo?.longitude {
            listing.distanceKm = origin.kilometers(to: GeoPoint(latitude: latitude, longitude: longitude))
        }
        return listing
    }

    private static func volunteer(_ row: Volunteer) -> PublicListing {
        var listing = PublicListing(id: row.uri, title: short(row.displayName))
        listing.summary = long(row.bio)
        listing.origin = row.recordOrigin ?? listing.origin
        listing.status = row.availability ?? ""
        listing.area = short(row.serviceArea?.areaLabel)
        listing.capabilities = (row.capabilities ?? []).prefix(100).map { short($0) }
        listing.languages = (row.languages ?? []).prefix(100).map { short($0) }
        return listing
    }

    private static func organization(_ row: Organization) -> PublicListing {
        var listing = PublicListing(id: row.id, title: short(row.name))
        listing.summary = long(row.description)
        listing.origin = row.origin ?? listing.origin
        listing.sourceURL = long(row.provenance?.sourceUrl)
        listing.retrievedAt = row.provenance?.retrievedAt ?? ""
        listing.verifiedAt = row.provenance?.lastVerifiedAt ?? ""
        listing.nonEndorsement = long(row.nonEndorsementLabel)
        return listing
    }

    private static func short(_ text: String?) -> String { String((text ?? "").prefix(300)) }
    private static func long(_ text: String?) -> String { String((text ?? "").prefix(5000)) }
}

/// The server's times, with or without fractions of a second.
enum PublicTime {
    static func date(_ value: String) -> Date? {
        (try? Date(value, strategy: Date.ISO8601FormatStyle(includingFractionalSeconds: true)))
            ?? (try? Date(value, strategy: Date.ISO8601FormatStyle()))
    }
}
