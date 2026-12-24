import SwiftUI

/// Corrections, claims, copied service details and changes from public sources that wait for a reviewer. Each has its
/// own list.
struct ListingReviewView: View {
    @State private var model: ListingReviewModel
    @Environment(NativeAuth.self) private var auth

    init(member: Member) {
        _model = State(initialValue: ListingReviewModel(did: member.did, api: ListingReviewAPI(api: member.api),
                                                        gate: UnlockGate(lock: PhoneLock.standard())))
    }

    var body: some View {
        let moderates = auth.state.identity?.moderates == true
        List {
            if model.denied || !moderates {
                Text("moderation.denied").accessibilityIdentifier("listingReview.denied")
            } else {
                Section { Text("listingReview.intro") }
                Section {
                    Button("listingReview.corrections") { model.part = .corrections }
                        .accessibilityIdentifier("listingReview.corrections")
                    Button("listingReview.claims") { model.part = .claims }
                        .accessibilityIdentifier("listingReview.claims")
                    Button("listingReview.services") { model.part = .services }
                        .accessibilityIdentifier("listingReview.services")
                    Button("sourceReview.title") { model.part = .sources }
                        .accessibilityIdentifier("listingReview.sources")
                }
            }
        }
        .screenTitle("listingReview.title")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $model.part) { part in
            switch part {
            case .corrections:
                ReviewItems(title: "listingReview.corrections", empty: "corrections.empty", list: model.corrections,
                            review: model) { EmptyView() }
            case .claims:
                ReviewItems(title: "listingReview.claims", empty: "listingReview.noClaims", list: model.claims,
                            review: model) { EmptyView() }
            case .services: ReviewServices(model: model)
            case .sources: ReviewSources(model: model)
            }
        }
        .coveredInAppSwitcher()
        .onChange(of: moderates) { _, moderates in if !moderates { model.deny() } }
        .onChange(of: model.denied) { _, denied in
            // The server took the role away, so the account's screen should not offer this any more.
            if denied { Task { await auth.recheck() } }
        }
    }
}

/// Reading a list again, and what came of it. The rows below stay where they are meanwhile.
private struct ReviewListStatus<Item: Hashable>: View {
    let list: ReviewList<Item>
    let empty: LocalizedStringKey
    @Environment(\.locale) var locale

    var body: some View {
        Button("listingReview.refresh") { Task { await list.load() } }
            .disabled(list.loading)
            .accessibilityIdentifier("listingReview.refresh")
            .id("top")
            .onChange(of: list.failure?.code) { announce(list.failure?.reviewWords, locale) }
        if list.loading { ProgressView { Text("moderation.loading") } }
        if let failure = list.failure {
            Text(LocalizedStringKey(failure.reviewWords)).accessibilityIdentifier("listingReview.failure")
            if list.items != nil { Text("moderation.queueOld") }
        }
        if list.items?.isEmpty == true { Text(empty).accessibilityIdentifier("listingReview.empty") }
    }
}

/// A list of corrections, claims or source changes, or of one service's facts.
struct ReviewItems<Top: View>: View {
    let title: String.LocalizationValue
    let empty: LocalizedStringKey
    let list: ReviewList<ReviewItem>
    let review: ListingReviewModel
    var service: ServiceReview?
    var earlier: LocalizedStringKey = "corrections.previous"
    var later: LocalizedStringKey = "corrections.next"
    @ViewBuilder let top: Top
    // Not private: that would make the memberwise initializer private too.
    @State var open: ReviewItem? = nil

    var body: some View {
        ScrollViewReader { place in
            List {
                top
                Section { ReviewListStatus(list: list, empty: empty) }
                Section {
                    ForEach(Array((list.items ?? []).enumerated()), id: \.element.id) { index, item in
                        Button { open = item } label: { ReviewItemRow(item: item) }
                            .foregroundStyle(Color.primary)
                            .accessibilityIdentifier("listingReview.item.\(index)")
                    }
                    if list.page > 1 {
                        Button(earlier) { turn(-1, place) }
                            .disabled(list.loading)
                            .accessibilityIdentifier("listingReview.previous")
                    }
                    if list.hasNext {
                        Button(later) { turn(1, place) }
                            .disabled(list.loading)
                            .accessibilityIdentifier("listingReview.next")
                    }
                }
            }
        }
        .screenTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $open) { item in
            ReviewItemView(item, page: list.page, service: service, review: review)
        }
        .coveredInAppSwitcher()
        .task(id: ObjectIdentifier(list)) { if list.items == nil { await list.load() } }
        .onChange(of: open) { _, item in
            // What was decided there belongs in the list.
            if item == nil { Task { await list.load() } }
        }
    }

    private func turn(_ step: Int, _ place: ScrollViewProxy) {
        Task {
            await list.load(page: list.page + step)
            place.scrollTo("top", anchor: .top)
        }
    }
}

private struct ReviewItemRow: View {
    let item: ReviewItem

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            switch item {
            case .correction(let item):
                Text(CorrectionsCopy.category(item.category)).font(.headline)
                Fact("listingReview.status", words: CorrectionsCopy.status(item.report.status))
                if let recipient = item.recipient { Text("listingReview.fromLink \(recipient)") }
                if !item.report.explanation.isEmpty { Text(verbatim: item.report.explanation).lineLimit(3) }
                TimeFact(name: "listingReview.sent", time: item.submittedAt)
            case .claim(let item):
                Text(verbatim: item.claim.organizationName).font(.headline)
                Fact("listingReview.status", words: StewardshipCopy.status(item.claim.status))
                Fact("moderation.subject", verbatim: item.claim.resourceURI)
                TimeFact(name: "listingReview.sent", time: item.submittedAt)
            case .fact(let item):
                Text(LocalizedStringKey(item.field.words)).font(.headline)
                FactLines(value: item.value, field: item.field)
                Text(item.current ? LocalizedStringKey("listingReview.current") : "listingReview.notCurrent")
                if item.conflict == .open { Text("listingReview.openConflict").bold() }
                Fact("listingReview.review", words: item.status.words)
                Text("services.source \(item.sourceName)")
            case .source(let item): SourceSummary(item: item)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// Services with facts copied from providers' websites.
private struct ReviewServices: View {
    @Bindable var model: ListingReviewModel
    // Not private: that would make the memberwise initializer private too.
    @State var open: ServiceReview? = nil

    var body: some View {
        let list = model.services
        List {
            Section { Text("listingReview.servicesHelp") }
            Section {
                Picker("listingReview.show", selection: $model.decided) {
                    Text("listingReview.undecided").tag(false)
                    Text("listingReview.decided").tag(true)
                }
                .accessibilityIdentifier("listingReview.show")
                ReviewListStatus(list: list, empty: "listingReview.noServices")
            }
            Section {
                ForEach(Array((list.items ?? []).enumerated()), id: \.element.id) { index, service in
                    Button { open = service } label: { ReviewServiceRow(service: service) }
                        .foregroundStyle(Color.primary)
                        .accessibilityIdentifier("listingReview.service.\(index)")
                }
                if list.cursor != nil {
                    Button("listingReview.more") { Task { await list.more() } }
                        .disabled(list.loading)
                        .accessibilityIdentifier("listingReview.more")
                }
            }
        }
        .screenTitle("listingReview.services")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $open) { ReviewFacts(service: $0, review: model) }
        .coveredInAppSwitcher()
        .task(id: model.decided) { if list.items == nil { await list.load() } }
        .onChange(of: open) { _, service in
            if service == nil { Task { await list.load() } }
        }
    }
}

private struct ReviewServiceRow: View {
    let service: ServiceReview

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(verbatim: service.name).font(.headline)
            if let organization = service.organizationName { Text(verbatim: organization) }
            if let listing = service.listing {
                Fact("listingReview.listing", verbatim: listing.name ?? listing.resourceUri)
            } else {
                Text("listingReview.unlisted")
            }
            if let expiry = service.expiresAt { TimeFact(name: "listingReview.firstExpiry", time: expiry) }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// Everything that was recorded about one service. Each fact is decided on its own.
struct ReviewFacts: View {
    let service: ServiceReview
    let review: ListingReviewModel
    @State private var list: ReviewList<ReviewItem>
    @Environment(\.locale) private var locale

    init(service: ServiceReview, review: ListingReviewModel) {
        (self.service, self.review) = (service, review)
        _list = State(initialValue: review.facts(of: service))
    }

    var body: some View {
        ReviewItems(title: "listingReview.facts", empty: "listingReview.noFacts", list: list, review: review,
                    service: service) {
            Section {
                ReviewServiceRow(service: service).accessibilityElement(children: .combine)
                if let listing = service.listing { ListingLink(uri: listing.resourceUri) }
                Text("listingReview.factsHelp")
                if !missing.isEmpty {
                    Text("listingReview.missing \(missing)").accessibilityIdentifier("listingReview.missing")
                }
            }
        }
    }

    /// The fields that no source says anything about.
    private var missing: String {
        guard let items = list.items, !items.isEmpty else { return "" }
        let fields = items.compactMap { if case .fact(let fact) = $0 { fact.field } else { nil } }
        return FactReview.Field.choices.filter { $0 != .name && !fields.contains($0) }
            .map { reviewWords($0.words, locale) }.formatted(.list(type: .and).locale(locale))
    }
}

/// What a source says, one line for each part.
struct FactLines: View {
    let value: FactReview.Value?
    /// The field, for the values with fixed words.
    var field = FactReview.Field.unknown
    @Environment(\.locale) var locale

    var body: some View {
        switch value {
        case nil: Text("listingReview.unreadable")
        case .words(let words) where words.isEmpty: Text("listingReview.nothingListed")
        case .words(let words):
            Text(verbatim: words.map(word).joined(separator: "\n"))
        case .hours(let hours):
            let lines = ServiceWording(locale: locale, now: .now).openingTimes(hours)
            if lines.isEmpty { Text("listingReview.nothingListed") } else {
                Text(verbatim: (lines + [hours.zoneName]).joined(separator: "\n"))
            }
        }
    }

    private func word(_ value: String) -> String {
        guard let key = ServiceFactKey(rawValue: field.rawValue) else { return value }
        return ServiceWording(locale: locale, now: .now).word(value, for: key)
    }
}

/// The listing as everyone sees it, on the website.
struct ListingLink: View {
    let uri: String

    var body: some View {
        Link("corrections.viewListing",
             destination: ResourceListing.shareURL(web: AppConfiguration.current.webOrigin, uri: uri))
            .accessibilityIdentifier("listingReview.viewListing")
    }
}
