import Foundation

/// The lines about where a listing comes from and who checked it, for its page and for the map's address list.
struct ListingEvidence {
    let listing: ResourceListing
    let locale: Locale

    var lastChecked: String? {
        listing.address?.lastChecked.map { line("listing.lastChecked \(day($0, utc: true))") }
    }

    var confirmed: String? {
        guard let time = listing.source?.providerConfirmedAt, !time.isEmpty else { return nil }
        return line("listing.confirmed \(day(time, utc: false))")
    }

    var source: String? {
        listing.source.map { line("listing.source \($0.name) \(day($0.retrievedAt, utc: true))") }
    }

    /// Where a listing without a public source comes from.
    var provenance: String? {
        guard listing.source == nil else { return nil }
        return switch listing.origin {
        case "sourced-public": line("discovery.sourced")
        case "visitor-created", "member-created": line("discovery.member")
        default: line("discovery.originUnknown")
        }
    }

    /// All of it for one row of a list. A demonstration listing says only that it is one, as on its page.
    var lines: [String] {
        if listing.isDemo { return [line("listing.demo")] }
        return [listing.address?.street, lastChecked, confirmed, source, provenance].compactMap { $0 }
    }

    private func line(_ copy: String.LocalizationValue) -> String {
        String(localized: LocalizedStringResource(copy, locale: locale))
    }

    private func day(_ time: String, utc: Bool) -> String {
        ResourceListing.day(time, utc: utc, locale: locale) ?? line("discovery.timeUnknown")
    }
}
