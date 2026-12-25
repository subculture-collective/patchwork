import Foundation

/// An address the server sent with this answer.
struct ListingAddress: Equatable {
    let street: String
    let latitude, longitude: Double
    /// When the publisher last had it, once its evidence has expired.
    var lastChecked: String?
}

struct ListingSource: Equatable {
    let name, url, retrievedAt: String
    var claimStatus = ""
    var providerConfirmedAt = ""
}

/// One public resource as its page shows it. It is never cached, so an address cannot outlive the server's answer.
struct ResourceListing: Equatable {
    let uri, name: String
    var category = ""
    var area = ""
    var origin = "visitor-created"
    var operationalStatus = ""
    var hours = ""
    var visitNotes = ""
    var phone = ""
    var contactURL = ""
    var address: ListingAddress?
    var source: ListingSource?
    var services: ServiceProfile?

    var isDemo: Bool { origin == "synthetic" }

    /// A `tel:` link, only for a number made of digits once its punctuation is removed.
    var telephone: URL? {
        let text = phone.trimmingCharacters(in: .whitespacesAndNewlines)
        let plus = text.hasPrefix("+") ? "+" : ""
        let rest = text.dropFirst(plus.count)
        guard !isDemo, (3...30).contains(rest.count), rest.allSatisfy({ "0123456789 ().-".contains($0) }) else { return nil }
        let digits = rest.filter { "0123456789".contains($0) }
        return digits.count < 3 ? nil : URL(string: "tel:" + plus + digits)
    }

    var website: URL? { isDemo ? nil : Self.webLink(contactURL) }

    /// Directions lead only to an address the server published for this listing.
    var directions: URL? {
        guard !isDemo, let address, var maps = URLComponents(string: "https://maps.apple.com/") else { return nil }
        maps.queryItems = [URLQueryItem(name: "daddr", value: "\(address.latitude),\(address.longitude)")]
        return maps.url
    }

    /// An http or https link with a host and no sign-in part, or nothing.
    static func webLink(_ value: String) -> URL? {
        let text = value.trimmingCharacters(in: .whitespacesAndNewlines)
        // Foundation would encode these and browsers read a backslash as a slash, so neither is opened.
        guard !text.contains(where: { $0.isWhitespace || $0 == "\\" }),
              let parts = URLComponents(string: text), ["http", "https"].contains(parts.scheme?.lowercased() ?? ""),
              let host = parts.host, !host.isEmpty, !host.contains("%"), (1...65_535).contains(parts.port ?? 443),
              parts.user == nil, parts.password == nil else { return nil }
        return parts.url
    }

    /// What the address of every listing with a page of its own starts with.
    static let catalog = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/"

    /// The web address to share: the listing's own page, or the directory for one without a page.
    static func shareURL(web: URL, uri: String) -> URL {
        let id = uri.hasPrefix(catalog) ? String(uri.dropFirst(catalog.count)) : ""
        var root = web.absoluteString
        while root.hasSuffix("/") { root.removeLast() }
        let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
        let path = id.range(of: "^[a-z0-9][a-z0-9-]{0,99}\\z", options: .regularExpression) != nil
            ? "/places/" + id
            : "/resources?resource=" + (uri.addingPercentEncoding(withAllowedCharacters: unreserved) ?? "")
        return URL(string: root + path) ?? web
    }

    /// A server time as a day in the chosen language. A retrieval is recorded as a UTC day.
    static func day(_ serverTime: String, utc: Bool, locale: Locale) -> String? {
        guard let date = PublicTime.date(serverTime) else { return nil }
        let zone: TimeZone = utc ? .gmt : .current
        return date.formatted(Date.FormatStyle(date: .abbreviated, time: .omitted, locale: locale, timeZone: zone))
    }
}

extension ResourceListing {
    /// What the list already knew, for when the listing cannot be loaded. It has no address.
    init(saved listing: PublicListing) {
        self.init(uri: listing.id, name: listing.title)
        category = listing.category
        area = listing.area
        origin = listing.origin
        hours = listing.hours
        visitNotes = listing.eligibility
        phone = listing.phone
        contactURL = listing.website
        if !listing.sourceName.isEmpty && !listing.retrievedAt.isEmpty {
            source = ListingSource(name: listing.sourceName, url: listing.sourceURL, retrievedAt: listing.retrievedAt)
        }
    }

    private struct Answer: Decodable {
        struct Contact: Decodable { let url, phone: String? }
        struct Source: Decodable {
            let sourceName, sourceUrl, sourceRetrievedAt, claimStatus, providerConfirmedAt: String?
        }
        struct Address: Decodable {
            let streetAddress, kind, approvalExpiresAt, sourceExpiresAt: String?
            let latitude, longitude: Double?
        }
        struct Row: Decodable {
            let uri, name: String
            let category, serviceArea, recordOrigin, operationalStatus, openHours, eligibilityNotes: String?
            let contact: Contact?
            let publicListing: Source?
            let exactPublicAddress: Address?
            let serviceProfile, reviewedServiceProfile: PublishedValue?
        }
        let results: [Row]
    }

    /// The answer for one resource has the shape of a directory page with that resource alone.
    static func decode(_ data: Data, uri: String, now: Date) throws -> ResourceListing {
        guard let rows = try? Readback.decode(Answer.self, from: data).results, rows.count == 1, let row = rows.first,
              row.uri == uri else { throw DiscoveryFailure.failed }
        var listing = ResourceListing(uri: uri, name: row.name)
        listing.category = row.category ?? ""
        listing.area = row.serviceArea ?? ""
        listing.origin = row.recordOrigin ?? listing.origin
        listing.operationalStatus = row.operationalStatus ?? ""
        listing.hours = row.openHours ?? ""
        listing.visitNotes = row.eligibilityNotes ?? ""
        listing.phone = row.contact?.phone ?? ""
        listing.contactURL = row.contact?.url ?? ""
        if let source = row.publicListing, let name = source.sourceName, !name.isEmpty,
           let retrieved = source.sourceRetrievedAt, !retrieved.isEmpty {
            listing.source = ListingSource(name: name, url: source.sourceUrl ?? "", retrievedAt: retrieved,
                                           claimStatus: source.claimStatus ?? "",
                                           providerConfirmedAt: source.providerConfirmedAt ?? "")
        }
        listing.address = row.exactPublicAddress.flatMap { address($0, listing.source, now) }
        listing.services = ServiceProfile.read(own: row.serviceProfile, reviewed: row.reviewedServiceProfile)
        return listing
    }

    /// The web page's rules: a reviewed address needs a current approval; a publisher's keeps its date.
    private static func address(_ sent: Answer.Address, _ source: ListingSource?, _ now: Date) -> ListingAddress? {
        guard let street = sent.streetAddress, !street.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              let latitude = sent.latitude, (-90...90).contains(latitude),
              let longitude = sent.longitude, (-180...180).contains(longitude) else { return nil }
        func current(_ time: String?) -> Bool { time.flatMap(PublicTime.date).map { $0 > now } ?? false }
        var found = ListingAddress(street: street, latitude: latitude, longitude: longitude)
        switch sent.kind {
        case "exact-public-resource":
            return current(sent.approvalExpiresAt) ? found : nil
        case "sourced-public-resource":
            if !current(sent.sourceExpiresAt) { found.lastChecked = source?.retrievedAt }
            return found
        default:
            return nil
        }
    }
}
