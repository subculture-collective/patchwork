import SwiftUI

/// A listing in the order of the web listing page. `isSaved` is the list's summary, which has no
/// address and is not printed: paper cannot say later that it was out of date.
///
/// Its own copy is read as text for the chosen language, so that the screen and the printed page
/// say the same.
struct ResourceListingSections: View {
    let listing: ResourceListing
    var isSaved = false
    var now = Date()
    @Binding var check: EligibilityCheck
    @Environment(\.locale) private var locale
    @Environment(\.openURL) private var openURL
    // Not private: that would make the memberwise initializer private too.
    /// What no app on this phone could open, to use by hand.
    @State var unopened: String?
    @State var printFailed = false

    var body: some View {
        Section {
            Text(listing.name).font(.title2).accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("listing.title")
            if !about.isEmpty { Text(about) }
            if listing.isDemo { Text(line("listing.demo")).accessibilityIdentifier("listing.demo") }
        }
        // A demonstration listing offers nothing to act on, as on the web.
        if !listing.isDemo {
            visit
            if let services {
                ServiceDetailsSections(profile: services, wording: wording, check: $check)
                Section { confirmation }
            }
            contact
            origin
        }
    }

    private var visit: some View {
        Section {
            if let address = listing.address {
                Text(address.street).bold().textSelection(.enabled).accessibilityIdentifier("listing.address")
                if let lastChecked { Text(lastChecked).accessibilityIdentifier("listing.lastChecked") }
            }
            if let availability { Text(availability) }
            if !listing.hours.isEmpty {
                titled(line("listing.hoursTitle"), listing.hours).accessibilityIdentifier("listing.hours")
            }
            if !listing.visitNotes.isEmpty {
                titled(line("listing.beforeVisit"), listing.visitNotes).accessibilityIdentifier("listing.visit")
            }
            if services == nil { confirmation }
        }
    }

    /// Follows the services, as on the web.
    @ViewBuilder private var confirmation: some View {
        if let confirmed { Text(confirmed).bold().accessibilityIdentifier("listing.confirmed") }
        Text(line("listing.contactHint"))
    }

    /// The listing's service details, when it has any to show.
    private var services: ServiceProfile? {
        listing.services.flatMap { $0.services.isEmpty && !$0.unreadable ? nil : $0 }
    }

    private var wording: ServiceWording { ServiceWording(locale: locale, now: now) }

    private var contact: some View {
        Section {
            if let website = listing.website {
                Button(line("listing.website")) { open(website, or: website.absoluteString) }
                    .accessibilityIdentifier("listing.website")
            }
            if let telephone = listing.telephone {
                Button(line("listing.call \(listing.phone)")) { open(telephone, or: listing.phone) }
                    .accessibilityIdentifier("listing.call")
            }
            if let directions = listing.directions, let street = listing.address?.street {
                Button(line("listing.directions")) { open(directions, or: street) }
                    .accessibilityIdentifier("listing.directions")
            }
            ShareLink(item: shareURL, subject: Text(listing.name)) { Text(line("listing.share")) }
                .accessibilityIdentifier("listing.share")
            if !isSaved {
                Button(line("listing.print")) { printFailed = !page.present() }
                    .accessibilityIdentifier("listing.print")
            }
            if let unopened {
                Text(line("listing.unopened \(unopened)")).textSelection(.enabled)
                    .accessibilityIdentifier("listing.unopened")
            }
            if printFailed { Text(line("listing.printFailed")).accessibilityIdentifier("listing.printFailed") }
            if let noContact { Text(noContact).accessibilityIdentifier("listing.noContact") }
            if let approximate { Text(approximate).accessibilityIdentifier("listing.approximate") }
        }
    }

    private var origin: some View {
        Section {
            if let claim { Text(claim) }
            if let source = listing.source {
                if let link = ResourceListing.webLink(source.url) {
                    Button(line("listing.publicSource")) { open(link, or: link.absoluteString) }
                        .accessibilityIdentifier("listing.sourceLink")
                }
                Text(line("listing.disclaimer"))
            }
            if let sourceLine { Text(sourceLine).accessibilityIdentifier("listing.source") }
            if let provenance { Text(provenance) }
        }
    }

    private func titled(_ title: String, _ text: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.headline).accessibilityAddTraits(.isHeader)
            Text(text)
        }
        .accessibilityElement(children: .combine)
    }

    private func open(_ url: URL, or text: String) {
        openURL(url) { accepted in unopened = accepted ? nil : text }
    }

    /// The listing as it is printed.
    private var page: ListingPage {
        var blocks: [ListingPage.Block] = []
        func add(_ text: String?, under heading: String? = nil) {
            if let text, !text.isEmpty { blocks.append(ListingPage.Block(heading: heading, text: text)) }
        }
        add(about)
        add([listing.address?.street, lastChecked].compactMap { $0 }.joined(separator: "\n"))
        add(availability)
        add(listing.hours, under: line("listing.hoursTitle"))
        add(listing.visitNotes, under: line("listing.beforeVisit"))
        if let services {
            add(wording.notes(services).map(\.text).joined(separator: "\n"), under: line("services.heading"))
            for service in services.services {
                var parts = wording.parts(service).map { part in
                    [part.text, part.apply?.absoluteString, part.confirmed, wording.source(part.evidence)]
                        .compactMap { $0 }.joined(separator: "\n")
                }
                if service.incomplete { parts.append(line("services.incomplete")) }
                add(parts.joined(separator: "\n\n"), under: service.name)
            }
        }
        add(confirmed)
        add(line("listing.contactHint"))
        add(listing.telephone == nil ? nil : listing.phone)
        add(listing.website?.absoluteString)
        add(noContact)
        add(approximate)
        add(sourceLine)
        add(listing.source == nil ? nil : line("listing.disclaimer"))
        add(provenance)
        add(shareURL.absoluteString)
        return ListingPage(title: listing.name, blocks: blocks)
    }

    private var shareURL: URL {
        ResourceListing.shareURL(web: AppConfiguration.current.webOrigin, uri: listing.uri)
    }

    // MARK: Copy

    private func line(_ copy: String.LocalizationValue) -> String {
        String(localized: LocalizedStringResource(copy, locale: locale))
    }

    private func day(_ time: String, utc: Bool) -> String {
        ResourceListing.day(time, utc: utc, locale: locale) ?? line("discovery.timeUnknown")
    }

    private var about: String {
        let category = ["", "other"].contains(listing.category)
            ? "" : line(String.LocalizationValue(DiscoveryCopy.category(listing.category)))
        return [category, listing.area].filter { !$0.isEmpty }.joined(separator: " · ")
    }

    private var lastChecked: String? {
        listing.address?.lastChecked.map { line("listing.lastChecked \(day($0, utc: true))") }
    }

    private var availability: String? {
        listing.operationalStatus == "unknown" ? line("listing.availabilityUnknown") : nil
    }

    private var confirmed: String? {
        guard let time = listing.source?.providerConfirmedAt, !time.isEmpty else { return nil }
        return line("listing.confirmed \(day(time, utc: false))")
    }

    private var noContact: String? {
        listing.website == nil && listing.telephone == nil ? line("listing.noContact") : nil
    }

    /// The summary has no address at all, which its own notice already says.
    private var approximate: String? {
        listing.directions == nil && !isSaved ? line("listing.approximate") : nil
    }

    private var claim: String? {
        switch listing.source?.claimStatus {
        case "claimed": line("listing.claimed")
        case "unclaimed": line("listing.unclaimed")
        default: nil
        }
    }

    private var sourceLine: String? {
        listing.source.map { line("listing.source \($0.name) \(day($0.retrievedAt, utc: true))") }
    }

    /// Where a listing without a public source comes from.
    private var provenance: String? {
        guard listing.source == nil else { return nil }
        return switch listing.origin {
        case "sourced-public": line("discovery.sourced")
        case "visitor-created", "member-created": line("discovery.member")
        default: line("discovery.originUnknown")
        }
    }
}
