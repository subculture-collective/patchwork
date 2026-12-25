import SwiftUI

/// One correction, claim, fact or source change: what is known, what it rests on, and one decision about it.
struct ReviewItemView: View {
    @State private var model: ReviewItemModel
    /// The service of the source change whose facts are open.
    @State private var inspecting: ServiceReview?
    private let title: LocalizedStringKey
    private let service: ServiceReview?
    private let review: ListingReviewModel
    @Environment(\.locale) private var locale

    init(_ item: ReviewItem, page: Int, service: ServiceReview?, review: ListingReviewModel) {
        (self.service, self.review) = (service, review)
        // The title stays when the item leaves its list.
        title = switch item {
        case .correction: "listingReview.correction"
        case .claim: "listingReview.claim"
        case .fact: "listingReview.fact"
        case .source: "sourceReview.title"
        }
        _model = State(initialValue: ReviewItemModel(item, page: page, did: review.did, api: review.api,
                                                     gate: review.gate) { [weak review] in review?.deny() })
    }

    var body: some View {
        ScrollViewReader { place in
            List {
                Section {
                    Button("listingReview.lookAgain") { Task { await model.read() } }
                        .disabled(model.work != nil)
                        .accessibilityIdentifier("listingReview.look")
                        .id("top")
                }
                ReviewOutcome(reading: model.work == .reading, sending: model.work == .sending, notice: model.notice,
                              refusal: model.refusal?.words(about: model.item), waiting: model.waiting,
                              failure: model.failure,
                              sendAgain: model.resend ? { Task { await model.sendAgain(unlock: unlock) } } : nil,
                              canSendAgain: model.canSendAgain) { EmptyView() }
                switch model.item {
                case .correction(let item): CorrectionDetails(item: item)
                case .claim(let item): ClaimDetails(item: item)
                case .fact(let item): FactDetails(item: item)
                case .source(let item):
                    SourceDetails(item: item, canLeave: model.work != .sending) { inspecting = $0 }
                case nil:
                    // After this person's own decision that is what was meant to happen.
                    if model.notice != .recorded {
                        Text("listingReview.gone").accessibilityIdentifier("listingReview.gone")
                    }
                }
                if let item = model.item { Decide(model: model, item: item, did: review.did, gate: review.gate) }
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle(Text(title))
            .navigationBarTitleDisplayMode(.inline)
            // Leaving now would lose what the answer says.
            .navigationBarBackButtonHidden(model.work == .sending)
            .navigationDestination(item: $inspecting) { ReviewFacts(service: $0, review: review) }
            .coveredInAppSwitcher()
            .task { await model.appear() }
            .onDisappear { model.disappear() }
            .sheet(isPresented: Binding { model.asking != nil } set: { if !$0 { model.cancel() } }) {
                DecisionQuestion(model: model, listed: service?.listing != nil) {
                    Task { await model.confirm(unlock: unlock) }
                }
                .environment(\.locale, locale)
            }
            .onChange(of: model.notice) { _, notice in show(notice?.words, place) }
            .onChange(of: model.waiting) { _, waiting in show(waiting, place) }
            .onChange(of: model.failure?.code) { announce(model.failure?.reviewWords, locale) }
        }
    }

    /// What became of a decision is at the top, and the person was further down.
    private func show(_ words: String?, _ place: ScrollViewProxy) {
        guard words != nil else { return }
        place.showTop()
        announce(words, locale)
    }

    private var unlock: String { reviewWords("moderation.unlockReason", locale) }
}

// MARK: What is known

private struct CorrectionDetails: View {
    let item: CorrectionReview

    var body: some View {
        Section {
            Text(CorrectionsCopy.category(item.category)).font(.headline).accessibilityIdentifier("listingReview.name")
            Fact("listingReview.status", words: CorrectionsCopy.status(item.report.status))
            TimeFact(name: "listingReview.sent", time: item.submittedAt)
            if let recipient = item.recipient { Text("listingReview.fromLink \(recipient)") }
            if let page = item.recipientURL { SourceLink(title: Text("listingReview.contactPage"), address: page) }
            ForEach(ListingField.allCases.filter { item.sent[$0] != nil }) { field in
                Fact(field.label, shown(item.sent[field], or: "corrections.removed"))
            }
            if !item.report.explanation.isEmpty { Text(verbatim: item.report.explanation) }
            if let source = item.source { SourceLink(title: Text("services.source \(source)"), address: source) }
            if !item.report.response.isEmpty {
                Fact("listingReview.earlierResponse", verbatim: item.report.response)
            }
            ListingLink(uri: item.report.resourceURI)
        }
    }
}

private struct ClaimDetails: View {
    let item: ClaimReview

    var body: some View {
        Section {
            Text(verbatim: item.claim.organizationName).font(.headline).accessibilityIdentifier("listingReview.name")
            Fact("listingReview.status", words: StewardshipCopy.status(item.claim.status))
            Fact("listingReview.applicant", verbatim: item.claim.applicant)
            TimeFact(name: "listingReview.sent", time: item.submittedAt)
            Fact("moderation.subject", verbatim: item.claim.resourceURI)
            ListingLink(uri: item.claim.resourceURI)
            if let evidence = item.evidence {
                Fact("listingReview.evidence", verbatim: evidence).accessibilityIdentifier("listingReview.evidence")
            }
            if let reason = item.claim.reason, !reason.isEmpty {
                Fact("listingReview.claimReason", verbatim: reason)
            }
        }
    }
}

private struct FactDetails: View {
    let item: FactReview
    @Environment(\.locale) var locale

    var body: some View {
        Section {
            Text(LocalizedStringKey(item.field.words)).font(.headline).accessibilityIdentifier("listingReview.name")
            FactLines(value: item.value, field: item.field)
            Text(item.current ? LocalizedStringKey("listingReview.current") : "listingReview.notCurrent")
            Fact("listingReview.review", words: item.status.words)
            Fact("listingReview.conflict", words: item.conflict.words)
        }
        Section {
            SourceLink(title: Text("services.source \(item.sourceName)"), address: item.sourceURL)
            if let excerpt = item.excerpt { Text("listingReview.quote \(excerpt)") }
            FactTime(name: "listingReview.expires", time: item.expiresAt)
            FactTime(name: "listingReview.confirmed", time: item.confirmedAt)
            FactTime(name: "listingReview.observed", time: item.observedAt)
            if let last = item.last {
                VStack(alignment: .leading, spacing: 8) {
                    Text("listingReview.lastDecision \(reviewWords(last.decision.words, locale))")
                    TimeFact(name: "moderation.decidedAt", time: last.decidedAt)
                    if let reason = last.reason { Fact("moderation.reasonGiven", verbatim: reason) }
                }
                .accessibilityElement(children: .combine)
            }
            collected.accessibilityIdentifier("listingReview.collected")
        }
    }

    private var collected: Text {
        switch item.collector.kind {
        case .you: Text("listingReview.collectedYou")
        case .account: Text("listingReview.collectedAccount")
        case .source: Text("listingReview.collectedSource \(item.collector.name ?? "")")
        case .unknown: Text("listingReview.collectedUnknown")
        }
    }
}

private struct FactTime: View {
    let name: LocalizedStringKey
    let time: String?

    var body: some View {
        if let time { TimeFact(name: name, time: time) } else { Fact(name, words: "listingReview.noDate") }
    }
}

/// A link that someone sent. One that is not a web address is only shown.
private struct SourceLink: View {
    let title: Text
    let address: String

    var body: some View {
        if let url = ResourceListing.webLink(address) {
            Link(destination: url) { title }
        } else {
            title
        }
    }
}

/// `empty` is a catalog key.
private func shown(_ value: String?, or empty: String = "listingEditor.nothing") -> Text {
    guard let value, !value.isEmpty else { return Text(LocalizedStringKey(empty)) }
    return Text(verbatim: value)
}

// MARK: The decision

private struct Decide: View {
    let model: ReviewItemModel
    let item: ReviewItem
    let did: String
    let gate: UnlockGate

    var body: some View {
        Section("listingReview.decide") {
            if model.notice != .noPasscode { PasscodeHelp(gate: gate) }
            if let hint { Text(LocalizedStringKey(hint)).accessibilityIdentifier("listingReview.hint") }
            if !model.choices.isEmpty {
                Picker("listingReview.decision", selection: Binding { model.choice } set: { model.choose($0) }) {
                    Text("listingReview.choose").tag(ReviewChoice?.none)
                    ForEach(model.choices, id: \.self) { choice in
                        Text(LocalizedStringKey(choice.words)).tag(Optional(choice))
                    }
                }
                .disabled(!model.writable)
                .accessibilityIdentifier("listingReview.choice")
                if model.choice == .apply, case .correction(let item) = item { ApplyFields(model: model, item: item) }
                if model.choice == .applyContact { Text("sourceReview.noReason") } else {
                    VStack(alignment: .leading) {
                        // Held in memory only.
                        PostTextField(title: reasonTitle, identifier: "listingReview.reason",
                                      text: Binding { model.reason } set: { model.edit($0) },
                                      axis: .vertical)
                            .disabled(!model.writable)
                        Text("corrections.explanationLimit \(CorrectionText.shortest) \(CorrectionText.longest)")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                }
                Button("listingReview.save") {
                    closeKeyboard()
                    Task { await model.ask() }
                }
                .disabled(!model.canDecide)
                .accessibilityIdentifier("listingReview.save")
            }
        }
    }

    private var reasonTitle: LocalizedStringKey {
        switch item {
        case .correction: "listingReview.response"
        case .source: "sourceReview.reason"
        default: "listingReview.reason"
        }
    }

    /// The catalog key that says why something, or everything, cannot be decided here.
    private var hint: String? {
        switch item {
        case .correction(let item):
            if !item.readable { return "listingReview.changeUnreadable" }
        case .claim(let item):
            if item.concerns(did) { return "listingReview.independentClaim" }
            if ["denied", "revoked"].contains(item.claim.status) { return "listingReview.claimClosed" }
        case .fact(let item):
            if item.own { return "listingReview.independentFact" }
            switch item.refusal(of: .accept, at: .now) {
            case .conflictOpen: return "listingReview.acceptAfterConflict"
            case .notConfirmed, .notCurrent: return "listingReview.acceptBlocked"
            default: break
            }
        case .source(let item):
            if item.status != .pending, item.status != .unknown { return "sourceReview.closed" }
            if !model.choices.isEmpty, item.contact.isEmpty {
                return item.kind == .contact ? "sourceReview.applyHidden" : "sourceReview.applyNone"
            }
        }
        return model.choices.isEmpty ? "listingReview.useWebsite" : nil
    }
}

/// What an applied correction changes, next to what is published now.
private struct ApplyFields: View {
    let model: ReviewItemModel
    let item: CorrectionReview

    var body: some View {
        Button("listingReview.loadListing") { Task { await model.readListing() } }
            .disabled(!model.ready)
            .accessibilityIdentifier("listingReview.loadListing")
        if model.work == .listing { ProgressView { Text("moderation.loading") } }
        if let failure = model.listingFailure {
            Text(LocalizedStringKey(failure.reviewWords)).accessibilityIdentifier("listingReview.listingFailure")
        }
        if let listing = model.change.listing {
            if item.sent.isEmpty {
                Picker("listingReview.field", selection: Binding { model.change.field } set: { model.edit(field: $0) }) {
                    ForEach(ListingField.allCases) { Text($0.label).tag($0) }
                }
                .disabled(!model.writable)
                .accessibilityIdentifier("listingReview.field")
            }
            ForEach(model.change.fields(of: item)) { field in
                Text("listingEditor.publishedNow \(shown(listing.details[field]))")
                    .accessibilityIdentifier("listingReview.published.\(field.rawValue)")
                VStack(alignment: .leading) {
                    PostTextField(title: field.label, identifier: "listingReview.value.\(field.rawValue)",
                                  text: Binding { model.change.values[field] ?? "" } set: {
                        model.edit(field, $0)
                    }, axis: field == .hours || field == .requirements ? .vertical : .horizontal)
                        .keyboardType(field == .website ? .URL : field == .phone ? .phonePad : .default)
                        .textInputAutocapitalization(field == .website ? .never : .sentences)
                        .autocorrectionDisabled(field == .website || field == .phone)
                        .disabled(!model.writable)
                    help(field).font(.footnote).foregroundStyle(.secondary)
                }
            }
            VStack(alignment: .leading) {
                PostTextField(title: "listingReview.verifiedSource", identifier: "listingReview.source",
                              text: Binding { model.change.source } set: {
                    model.edit(source: $0)
                })
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .disabled(!model.writable)
                if item.fromProvider { Text("listingReview.sourceOptional").font(.footnote).foregroundStyle(.secondary) }
                if !model.change.source.isEmpty, !model.change.sourceValid(for: item) {
                    Text("corrections.sourceInvalid").font(.footnote)
                }
            }
        }
    }

    @ViewBuilder private func help(_ field: ListingField) -> some View {
        switch model.change.problem(field, of: item) {
        case .notALink: Text("corrections.sourceInvalid")
        case .tooLong: Text("listingEditor.tooLong \(field.limit ?? 0)")
        case .missing: Text("listingEditor.missing")
        case nil: EmptyView()
        }
    }
}

/// The last look before the decision leaves, with everything that it causes.
private struct DecisionQuestion: View {
    let model: ReviewItemModel
    let listed: Bool
    let confirm: () -> Void

    var body: some View {
        if let decision = model.asking {
            ReviewQuestion(title: "moderation.question", yes: LocalizedStringKey(decision.choice.words),
                           sending: model.work == .sending, waiting: model.work == .unlocking,
                           cancel: { model.cancel() }, confirm: confirm) {
                Section { subject(decision.item) }
                Section {
                    Text(LocalizedStringKey(decision.choice.words)).font(.headline)
                    ForEach(effects(decision), id: \.self) { Text(LocalizedStringKey($0)) }
                        .accessibilityIdentifier("listingReview.effect")
                }
                if decision.choice == .apply, case .correction(let item) = decision.item {
                    Section { changes(decision.change, item) }
                }
                if decision.choice == .applyContact, case .source(let item) = decision.item {
                    Section { SourceEffect(item: item) }
                } else {
                    Section { Fact("moderation.reasonGiven", verbatim: decision.reason) }
                }
            }
        }
    }

    private func effects(_ decision: ListingDecision) -> [String] {
        var fields: [ListingField] = []
        if case .correction(let item) = decision.item { fields = decision.change.fields(of: item) }
        return decision.item.effects(of: decision.choice, fields: fields, listed: listed)
    }

    @ViewBuilder private func subject(_ item: ReviewItem) -> some View {
        switch item {
        case .correction(let item):
            Text(CorrectionsCopy.category(item.category)).font(.headline)
            if !item.report.explanation.isEmpty { Text(verbatim: item.report.explanation) }
            Fact("moderation.subject", verbatim: item.report.resourceURI)
        case .claim(let item):
            Text(verbatim: item.claim.organizationName).font(.headline)
            Fact("moderation.subject", verbatim: item.claim.resourceURI)
        case .fact(let item):
            Text(LocalizedStringKey(item.field.words)).font(.headline)
            FactLines(value: item.value, field: item.field)
            Text("services.source \(item.sourceName)")
            FactTime(name: "listingReview.expires", time: item.expiresAt)
        case .source(let item):
            Text(verbatim: item.name).font(.headline)
            Fact("moderation.subject", verbatim: item.listing)
        }
    }

    @ViewBuilder private func changes(_ change: ListingChange, _ item: CorrectionReview) -> some View {
        ForEach(change.fields(of: item)) { field in
            VStack(alignment: .leading, spacing: 4) {
                Text(field.label).font(.subheadline.bold())
                Text("listingEditor.publishedNow \(shown(change.listing?.details[field]))")
                Text("listingReview.afterwards \(shown(change.value(field, of: item)))")
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("listingReview.change.\(field.rawValue)")
        }
        let source = ListingField.trimmed(change.source)
        if !source.isEmpty { Text("services.source \(source)") }
    }
}
