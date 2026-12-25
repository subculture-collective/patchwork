import Foundation

/// What a reviewer can decide. `unknown` stands for a decision that this version of the app does not know.
enum ReviewChoice: String, ModerationWord {
    case ask = "needs-information", apply = "applied", decline = "denied", duplicate
    case approve, deny, revoke
    case accept, reject, flag = "flag-conflict", resolve = "resolve-conflict"
    case applyContact = "apply-contact", dismiss
    case unknown

    var words: String {
        switch self {
        case .ask: "corrections.statusNeedsInformation"
        case .apply: "corrections.statusApplied"
        case .decline: "corrections.statusDenied"
        case .duplicate: "corrections.statusDuplicate"
        case .approve: "listingReview.approve"
        case .deny: "listingReview.deny"
        case .revoke: "listingReview.revoke"
        case .accept: "listingReview.accept"
        case .reject: "listingReview.reject"
        case .flag: "listingReview.flag"
        case .resolve: "listingReview.resolve"
        case .applyContact: "sourceReview.apply"
        case .dismiss: "sourceReview.dismiss"
        case .unknown: "moderation.unknown"
        }
    }
}

/// A correction as a reviewer sees it.
struct CorrectionReview: Decodable, Hashable, Unprinted {
    let report: Correction
    let category, submittedAt: String
    let source: String?
    /// It came through a link that was made for the provider. The link counts as the source.
    let fromProvider: Bool
    /// The provider also said what the whole listing should read.
    let confirms: Bool
    /// False when the provider sent something that this version of the app does not know.
    let readable: Bool
    /// Whom that link was made for, and where that contact is published.
    let recipient, recipientURL: String?

    private enum CodingKeys: String, CodingKey {
        case category, submittedAt = "submitted_at", source = "source_url", answer = "provider_answer",
             link = "provider_link"
    }
    private struct Link: Decodable { let recipient, recipientUrl: String }

    init(from decoder: Decoder) throws {
        report = try Correction(from: decoder)
        let row = try decoder.container(keyedBy: CodingKeys.self)
        category = try row.decode(String.self, forKey: .category)
        submittedAt = try row.decode(String.self, forKey: .submittedAt)
        source = try row.decodeIfPresent(String.self, forKey: .source)
        let answer = try row.decodeIfPresent(PublishedValue.self, forKey: .answer)?.object
        fromProvider = answer != nil
        confirms = answer?["details"]?.object != nil
        let patch = answer?["patch"]?.object ?? [:], contact = patch["contact"]?.object ?? [:]
        readable = patch.keys.allSatisfy(["name", "openHours", "eligibilityNotes", "contact"].contains)
            && contact.keys.allSatisfy(["url", "phone"].contains)
        let link = try row.decodeIfPresent(Link.self, forKey: .link)
        (recipient, recipientURL) = (link?.recipient, link?.recipientUrl)
    }

    /// What the provider sent for each field. A blank one was removed.
    var sent: ListingDetails {
        let names: [String: ListingField] = ["name": .name, "openHours": .hours, "eligibilityNotes": .requirements,
                                             "url": .website, "phone": .phone]
        return Dictionary(report.changes.compactMap { change in names[change.field].map { ($0, change.value) } },
                          uniquingKeysWith: { $1 })
    }
}

/// An organization's claim to a listing.
struct ClaimReview: Decodable, Hashable, Unprinted {
    let claim: ResourceClaim
    let submittedAt: String
    let decidedBy: String?
    /// Private. Only the open claim has it, and it goes when that claim closes.
    private(set) var evidence: String?

    private enum CodingKeys: String, CodingKey {
        case submittedAt = "submitted_at", decidedBy = "decided_by_did", evidence
    }

    init(from decoder: Decoder) throws {
        claim = try ResourceClaim(from: decoder)
        let row = try decoder.container(keyedBy: CodingKeys.self)
        submittedAt = try row.decode(String.self, forKey: .submittedAt)
        decidedBy = try row.decodeIfPresent(String.self, forKey: .decidedBy)
        evidence = try row.decode(String.self, forKey: .evidence)
    }

    var withoutEvidence: ClaimReview {
        var copy = self
        copy.evidence = nil
        return copy
    }

    /// The server refuses the applicant and everyone in their organization. This is the part of that the app can tell.
    func concerns(_ did: String) -> Bool { claim.applicant == did || claim.canEdit == true }
}

/// A service with facts that were copied from websites.
struct ServiceReview: Decodable, Hashable, Identifiable {
    struct Listing: Decodable, Hashable { let resourceUri: String; let name: String? }

    let id, name: String
    /// Nil for a service that was reached through its listing.
    let expiresAt: String?
    let organizationName: String?
    /// The public listing that shows the service. Nil when there is none.
    let listing: Listing?
}

/// What one source says about one field of a service.
struct FactReview: Decodable, Hashable, Unprinted {
    enum Field: String, ModerationWord {
        case name, delivery, hours, serviceArea, eligibility, eligibilityNotes, cost, languages, accessibility,
             documents, appointment, applicationUrl, unknown

        var words: String {
            switch self {
            case .name: "corrections.fieldName"
            case .delivery: "services.fieldDelivery"
            case .hours: "corrections.categoryHours"
            case .serviceArea: "services.fieldServiceArea"
            case .eligibility: "listingReview.eligibility"
            case .eligibilityNotes: "services.fieldRequirements"
            case .cost: "services.fieldCost"
            case .languages: "services.fieldLanguages"
            case .accessibility: "services.fieldAccessibility"
            case .documents: "services.fieldDocuments"
            case .appointment: "services.fieldAppointment"
            case .applicationUrl: "listingReview.application"
            case .unknown: "moderation.unknown"
            }
        }
    }

    enum Status: String, ModerationWord {
        case pending, reviewed, rejected, unknown

        var words: String {
            switch self {
            case .pending: "listingReview.pending"
            case .reviewed: "listingReview.reviewed"
            case .rejected: "listingReview.rejected"
            case .unknown: "moderation.unknown"
            }
        }
    }

    enum Conflict: String, ModerationWord {
        case none, open, resolved, unknown

        var words: String {
            switch self {
            case .none: "listingReview.conflictNone"
            case .open: "listingReview.conflictOpen"
            case .resolved: "listingReview.conflictResolved"
            case .unknown: "moderation.unknown"
            }
        }
    }

    enum Value: Hashable { case words([String]), hours(ServiceHours) }

    struct Last: Decodable, Hashable {
        let revision: Int
        let decision: ReviewChoice
        let reviewState: Status
        let conflictState: Conflict
        let reviewerDid, reason: String?
        let decidedAt: String
    }

    /// Who collected a fact. The server names a program or an import, but not another person.
    struct Collector: Decodable, Hashable {
        enum Kind: String, TransportState { case you, account, source, unknown }

        let kind: Kind
        let name: String?
    }

    /// Why the server would refuse a decision.
    enum Refusal: String {
        case unchanged, conflictOpen = "conflict-open", notConfirmed = "confirmation-missing",
             notCurrent = "not-current", noConflict = "no-open-conflict"
    }

    let id, serviceID: String
    let field: Field
    /// Nil when this version of the app cannot show it.
    let value: Value?
    let sourceName, sourceURL, observedAt: String
    let excerpt, confirmedAt, expiresAt: String?
    /// These are the last decision's, or else those of the collection.
    let status: Status
    let conflict: Conflict
    let last: Last?
    let current: Bool
    /// Unknown when nobody recorded it.
    let collector: Collector

    /// The server refuses a decision by the person who collected the fact.
    var own: Bool { collector.kind == .you }
    var revision: Int { last?.revision ?? 0 }

    private struct Evidence: Decodable {
        let sourceName, sourceUrl, observedAt: String
        let excerpt, confirmedAt, expiresAt: String?
        let reviewState: Status
        let conflictState: Conflict
    }
    private struct Assertion: Decodable {
        let id, subjectId: String
        let field: Field
        let value: PublishedValue?
        let evidence: Evidence
    }
    private enum CodingKeys: String, CodingKey { case assertion, review, current, collectedBy }

    init(from decoder: Decoder) throws {
        let row = try decoder.container(keyedBy: CodingKeys.self)
        let assertion = try row.decode(Assertion.self, forKey: .assertion), evidence = assertion.evidence
        last = try row.decodeIfPresent(Last.self, forKey: .review)
        current = try row.decode(Bool.self, forKey: .current)
        collector = try row.decodeIfPresent(Collector.self, forKey: .collectedBy) ?? Collector(kind: .unknown, name: nil)
        (id, serviceID, field) = (assertion.id, assertion.subjectId, assertion.field)
        value = Self.read(assertion.field, assertion.value)
        (sourceName, sourceURL, observedAt) = (evidence.sourceName, evidence.sourceUrl, evidence.observedAt)
        (excerpt, confirmedAt, expiresAt) = (evidence.excerpt, evidence.confirmedAt, evidence.expiresAt)
        (status, conflict) = (last?.reviewState ?? evidence.reviewState, last?.conflictState ?? evidence.conflictState)
    }

    private static func read(_ field: Field, _ value: PublishedValue?) -> Value? {
        let words: [String]?
        switch field {
        case .hours:
            guard let hours = ServiceProfile.hours(value?.object), hours.zone != nil else { return nil }
            return .hours(hours)
        case .name: words = value?.text.map { [$0] }
        case .applicationUrl: words = value?.text.flatMap { ResourceListing.webLink($0) == nil ? nil : [$0] }
        case .eligibility:
            let rules = value?.list, texts = rules?.compactMap { $0.object?["description"]?.text }
            words = texts?.count == rules?.count ? texts : nil
        default: words = ServiceFactKey(rawValue: field.rawValue).flatMap { ServiceProfile.values($0, value) }
        }
        return words.map(Value.words)
    }

    /// Why the server would refuse `choice` at `now`. Nil when it is possible.
    func refusal(of choice: ReviewChoice, at now: Date) -> Refusal? {
        switch choice {
        case .accept:
            if status == .reviewed { return .unchanged }
            if conflict == .open { return .conflictOpen }
            guard let confirmedAt, let expiresAt else { return .notConfirmed }
            guard let confirmed = PublicTime.date(confirmedAt), let expires = PublicTime.date(expiresAt),
                  confirmed <= now, expires > now else { return .notCurrent }
            return nil
        case .reject: return status == .rejected ? .unchanged : nil
        case .flag: return conflict == .open ? .unchanged : nil
        case .resolve: return conflict == .open ? nil : .noConflict
        default: return .unchanged
        }
    }
}

/// Something a reviewer decides. The words in it are other people's: never keep or log them.
enum ReviewItem: Hashable, Unprinted {
    case correction(CorrectionReview), claim(ClaimReview), fact(FactReview), source(SourceReview)

    var id: String {
        switch self {
        case .correction(let item): item.report.id
        case .claim(let item): item.claim.id
        case .fact(let item): item.id
        case .source(let item): item.id
        }
    }

    /// What a list may hold, and what counts when two readings are compared. Nobody can edit a claim's evidence.
    var withoutEvidence: ReviewItem {
        if case .claim(let item) = self { .claim(item.withoutEvidence) } else { self }
    }

    /// What `did` can decide now. Nothing about a state or value that this version of the app would misread.
    func choices(for did: String, at now: Date) -> [ReviewChoice] {
        switch self {
        case .correction(let item):
            guard ["pending", "needs-information"].contains(item.report.status) else { return [] }
            // Applying would silently leave out the part that this app cannot show.
            return [.ask, .apply, .decline, .duplicate].filter { item.readable || $0 != .apply }
        case .claim(let item):
            if item.concerns(did) { return [] }
            return switch item.claim.status {
            case "pending": [.approve, .deny]
            case "approved": [.revoke]
            default: []
            }
        case .fact(let item):
            guard !item.own, item.value != nil, item.status != .unknown, item.conflict != .unknown else { return [] }
            return [.accept, .reject, .flag, .resolve].filter { item.refusal(of: $0, at: now) == nil }
        case .source(let item):
            guard item.status == .pending, item.kind != .unknown else { return [] }
            return item.contact.isEmpty ? [.dismiss] : [.applyContact, .dismiss]
        }
    }

    /// The catalog keys that say what `choice` does. `listed` says that a public listing shows the service.
    func effects(of choice: ReviewChoice, fields: [ListingField] = [], listed: Bool = true) -> [String] {
        switch choice {
        case .ask: return ["listingReview.askEffect"]
        case .apply:
            guard case .correction(let item) = self else { return [] }
            // The provider's own service details may say otherwise now, so the server marks them.
            return ["listingReview.applyEffect"]
                + (fields.contains(.hours) || item.category == "closure" ? ["listingReview.applyHoursEffect"] : [])
                + (fields.contains(.requirements) ? ["listingReview.applyRequirementsEffect"] : [])
                + (item.category == "closure" ? ["listingReview.applyClosureEffect"] : [])
                + (item.confirms ? ["listingReview.applyConfirmsEffect"] : [])
        case .decline, .duplicate: return ["listingReview.closeEffect"]
        case .approve: return ["listingReview.approveEffect"]
        case .deny: return ["listingReview.denyEffect"]
        case .revoke: return ["listingReview.revokeEffect"]
        case .accept: return [listed ? "listingReview.acceptEffect" : "listingReview.acceptUnlistedEffect"]
        case .reject: return ["listingReview.rejectEffect"]
        case .flag: return ["listingReview.flagEffect"]
        case .resolve: return ["listingReview.resolveEffect"]
        case .applyContact: return ["sourceReview.applyEffect"]
        case .dismiss: return ["sourceReview.dismissEffect"]
        case .unknown: return []
        }
    }
}
