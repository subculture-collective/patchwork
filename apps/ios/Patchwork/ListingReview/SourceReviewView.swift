import SwiftUI

/// Changes that Patchwork found in public sources, one page at a time.
struct ReviewSources: View {
    @Bindable var model: ListingReviewModel

    var body: some View {
        ReviewItems(title: "sourceReview.title", empty: "sourceReview.empty", list: model.sources, review: model,
                    earlier: "sourceReview.previous", later: "sourceReview.next") {
            Section { Text("sourceReview.help") }
            Section {
                Picker("sourceReview.queue", selection: $model.resolved) {
                    Text("sourceReview.pending").tag(false)
                    Text("sourceReview.resolved").tag(true)
                }
                .accessibilityIdentifier("listingReview.queue")
            }
        }
    }
}

/// One row of the list, and the top of the open change.
struct SourceSummary: View {
    let item: SourceReview
    @Environment(\.locale) var locale

    var body: some View {
        let words = SourceWording(locale: locale)
        Text(verbatim: item.name).font(.headline).accessibilityIdentifier("listingReview.name")
        Fact("sourceReview.kind", verbatim: words.kind(item))
        Text("sourceReview.read \(item.sourceName) \(words.day(item.readAt))")
        Fact("sourceReview.fields", verbatim: item.fields.isEmpty ? reviewWords("sourceReview.none", locale)
            : item.fields.map(words.field).formatted(.list(type: .and).locale(locale)))
        if item.status != .pending { Fact("listingReview.status", words: item.status.words) }
    }
}

/// Everything there is to compare before a decision.
struct SourceDetails: View {
    let item: SourceReview
    /// False while a decision is on its way, because leaving would lose what the answer says.
    let canLeave: Bool
    /// Opens the facts about a service.
    let inspect: (ServiceReview) -> Void
    @State private var leaving = false
    @Environment(\.locale) private var locale
    @Environment(\.openURL) private var openURL

    var body: some View {
        let words = SourceWording(locale: locale)
        Section {
            SourceSummary(item: item)
            if let reason = item.decisionReason { Fact("sourceReview.reason", verbatim: reason) }
            // A new listing has no page yet.
            if item.kind != .new { ListingLink(uri: item.listing) }
        }
        Section("sourceReview.reasons") {
            if item.reasons.isEmpty { Text("sourceReview.none") }
            ForEach(Array(item.reasons.enumerated()), id: \.offset) { index, reason in
                Text(verbatim: words.reason(reason)).accessibilityIdentifier("listingReview.why.\(index)")
            }
        }
        Section("sourceReview.comparison") {
            Text(help)
            ForEach(item.fields, id: \.self) { field in
                SourceChange(item: item, field: field).accessibilityIdentifier("listingReview.compare.\(field)")
            }
            if !item.rest.isEmpty {
                DisclosureGroup("sourceReview.rest") {
                    ForEach(item.rest, id: \.self) { field in
                        VStack(alignment: .leading) {
                            Text(verbatim: words.field(field)).font(.subheadline).foregroundStyle(.secondary)
                            Text(verbatim: words.value(field, item.proposed?[field]))
                        }
                        .accessibilityElement(children: .combine)
                    }
                }
                .accessibilityIdentifier("listingReview.rest")
            }
        }
        Section("sourceReview.evidence") {
            if let page = item.sourceURL.flatMap(ResourceListing.webLink) {
                Text(verbatim: page.absoluteString)
                Button("sourceReview.openPage") { leaving = true }
                    .accessibilityIdentifier("listingReview.openPage")
                    .alert(Text("sourceReview.leave"), isPresented: $leaving) {
                        Button("sourceReview.openPage") { openURL(page) }
                        Button("groups.cancel", role: .cancel) {}
                    } message: {
                        Text("sourceReview.leaveHelp \(page.absoluteString)")
                    }
            } else {
                Text("sourceReview.noEvidence")
            }
            Fact("sourceReview.sha", verbatim: item.sha256)
        }
        Section("sourceReview.services") {
            if item.services.isEmpty { Text("sourceReview.noServices") }
            ForEach(Array(item.services.enumerated()), id: \.element.id) { index, service in
                Button("sourceReview.service \(service.name)") { inspect(service) }
                    .disabled(!canLeave)
                    .accessibilityIdentifier("listingReview.service.\(index)")
            }
        }
    }

    private var help: LocalizedStringKey {
        switch item.kind {
        case .missing: "sourceReview.missingHelp"
        case .new: "sourceReview.newHelp"
        default: item.fields.isEmpty ? "sourceReview.sameHelp" : "sourceReview.nowHelp"
        }
    }
}

/// Exactly what applying puts on the listing.
struct SourceEffect: View {
    let item: SourceReview

    var body: some View {
        ForEach(item.contact, id: \.self) { field in
            SourceChange(item: item, field: field).accessibilityIdentifier("listingReview.change.\(field)")
        }
    }
}

/// One field, now and as proposed. A new listing has no "now".
private struct SourceChange: View {
    let item: SourceReview
    let field: String
    @Environment(\.locale) var locale

    var body: some View {
        let words = SourceWording(locale: locale)
        VStack(alignment: .leading, spacing: 8) {
            Text(verbatim: words.field(field)).font(.subheadline.bold())
            if item.kind != .new { Fact("sourceReview.now", verbatim: words.value(field, item.now?[field])) }
            Fact("sourceReview.proposed", verbatim: words.value(field, item.proposed?[field]))
        }
        .accessibilityElement(children: .combine)
    }
}

/// The server's words in the app's language. What this version does not know is shown as it came, and named as such.
struct SourceWording {
    let locale: Locale

    func kind(_ item: SourceReview) -> String {
        item.kind == .unknown ? unknown(item.kindSent) : reviewWords(item.kind.words, locale)
    }

    func field(_ name: String) -> String { known(SourceReview.fieldWords.first { $0.key == name }?.value, name) }

    func reason(_ code: String) -> String { known(SourceReview.reasonWords[code], code) }

    func day(_ time: String) -> String {
        Date(server: time)?.formatted(Date.FormatStyle(date: .abbreviated, time: .omitted).locale(locale)) ?? time
    }

    func value(_ field: String, _ value: PublishedValue?) -> String {
        guard let value else { return reviewWords("sourceReview.nothing", locale) }
        // These fields hold words from a fixed list.
        if ["category", "services", "coordinateBasis", "claimStatus"].contains(field) {
            return (value.list ?? [value]).map { known(word(field, $0.plain), $0.plain) }
                .formatted(.list(type: .and).locale(locale))
        }
        return value.text != nil || value.number != nil ? value.plain : unknown(value.plain)
    }

    private func word(_ field: String, _ value: String) -> String? {
        switch field {
        case "category":
            let key = DiscoveryCopy.category(value)
            return key == "category.unknown" ? nil : key
        case "services":
            // Discovery reads any other word as this one.
            let key = DiscoveryCopy.service(value), known = value == "community"
            return known || key != DiscoveryCopy.service("") ? key : nil
        case "coordinateBasis":
            return ["publisher-address": "sourceReview.basisPublisher",
                    "census-address-range": "sourceReview.basisCensus"][value]
        default: return value == "unclaimed" ? "sourceReview.unclaimed" : nil
        }
    }

    private func known(_ key: String?, _ sent: String) -> String { key.map { reviewWords($0, locale) } ?? unknown(sent) }

    private func unknown(_ sent: String) -> String {
        String(localized: LocalizedStringResource("sourceReview.unknown \(sent)", locale: locale))
    }
}
