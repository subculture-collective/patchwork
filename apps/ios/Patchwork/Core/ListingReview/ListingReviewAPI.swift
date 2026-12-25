import Foundation

/// What an applied correction changes. A provider's changes go together; otherwise it is one field.
struct ListingChange: Equatable, Unprinted {
    /// Counted as the server counts it, in UTF-16 units.
    static let longestLink = 2000

    /// The listing as it was published when it was loaded. A correction is applied to exactly that version.
    var listing: ListingVersion?
    /// What a reviewer corrects when no provider sent changes.
    var field = ListingField.name
    var values: ListingDetails = [:]
    var source = ""

    init(for item: ReviewItem? = nil) {
        if case .correction(let item) = item { values = item.sent }
    }

    func fields(of item: CorrectionReview) -> [ListingField] {
        let sent = item.sent
        return sent.isEmpty ? [field] : ListingField.allCases.filter { sent[$0] != nil }
    }

    func problem(_ field: ListingField, of item: CorrectionReview) -> ListingProblem? {
        let value = ListingField.trimmed(values[field] ?? "")
        // Only a provider can say that their phone number is gone.
        if value.isEmpty, item.sent.isEmpty { return .missing }
        return field == .website && value.utf16.count > Self.longestLink ? .notALink : field.problem(value)
    }

    func sourceValid(for item: CorrectionReview) -> Bool {
        CorrectionText(source: source).sourceValid && (item.fromProvider || !ListingField.trimmed(source).isEmpty)
    }

    func complete(for item: CorrectionReview) -> Bool {
        listing != nil && sourceValid(for: item) && fields(of: item).allSatisfy { problem($0, of: item) == nil }
    }

    /// What the field reads as once the correction is applied.
    func value(_ field: ListingField, of item: CorrectionReview) -> String {
        ListingField.trimmed((fields(of: item).contains(field) ? values[field] : listing?.details[field]) ?? "")
    }
}

/// One confirmed decision about `item` as the reviewer saw it. It never changes, so it can be sent again.
struct ListingDecision: Encodable, Unprinted {
    let item: ReviewItem
    let choice: ReviewChoice
    let reason: String
    let change: ListingChange
    let key = UUID().uuidString.lowercased()

    private struct Patch: Encodable {
        var name, openHours, eligibilityNotes: String?
        var contact: ListingEdit.Contact?
    }
    private struct CorrectionBody: Encodable {
        let id: String
        let revision: Int
        let action, response: String
        var patch: Patch?
        var expectedUpdatedAt, sourceUrl: String?
    }
    private struct ClaimBody: Encodable { let claimId, action, reason: String }
    private struct FactBody: Encodable {
        let assertionId, decision: String
        let expectedRevision: Int
        let reason: String
    }
    private struct SourceBody: Encodable {
        let candidateId: String
        var expectedUpdatedAt, reason: String?
    }

    var route: (method: String, path: String) {
        switch item {
        case .correction: ("POST", "/resource-corrections/review")
        case .claim: ("PUT", "/organizations/resource-claims/decision")
        case .fact: ("POST", "/admin/source-refresh/directory-evidence/decisions")
        case .source: ("POST", "/admin/source-refresh/candidates/\(choice.rawValue)")
        }
    }

    func encode(to encoder: Encoder) throws {
        switch item {
        case .correction(let item):
            var body = CorrectionBody(id: item.report.id, revision: item.report.revision, action: choice.rawValue,
                                      response: reason)
            if choice == .apply {
                let source = ListingField.trimmed(change.source)
                (body.patch, body.expectedUpdatedAt) = (patch(item), change.listing?.updatedAt)
                body.sourceUrl = source.isEmpty ? nil : source
            }
            try body.encode(to: encoder)
        case .claim(let item):
            try ClaimBody(claimId: item.claim.id, action: choice.rawValue, reason: reason).encode(to: encoder)
        case .fact(let item):
            try FactBody(assertionId: item.id, decision: choice.rawValue, expectedRevision: item.revision,
                         reason: reason).encode(to: encoder)
        case .source(let item):
            // Applying takes neither: the server compares the listing itself.
            let dismisses = choice == .dismiss
            try SourceBody(candidateId: item.id, expectedUpdatedAt: dismisses ? item.version : nil,
                           reason: dismisses ? reason : nil).encode(to: encoder)
        }
    }

    /// The website and phone number are one value to the server, so the one that stays is sent as it is published.
    private func patch(_ item: CorrectionReview) -> Patch {
        let fields = change.fields(of: item)
        func value(_ field: ListingField) -> String? { fields.contains(field) ? change.value(field, of: item) : nil }
        var patch = Patch(name: value(.name), openHours: value(.hours), eligibilityNotes: value(.requirements))
        if fields.contains(.website) || fields.contains(.phone) {
            let phone = change.value(.phone, of: item)
            patch.contact = ListingEdit.Contact(url: change.value(.website, of: item), phone: phone.isEmpty ? nil : phone)
        }
        return patch
    }

    /// What became of this decision by `did`, whose answer was lost. `now` is a new reading, or nil when the item
    /// left its list. Nil while the item is as it was, because the decision may still arrive.
    func outcome(now: ReviewItem?, did: String) -> DecisionNotice? {
        switch (item, now) {
        case (.correction(let seen), .correction(let now)):
            if now.report.revision == seen.report.revision { return nil }
            if now.report.revision != seen.report.revision + 1 { return .unsure }
            return choice == .ask && now.report.status == "needs-information" && now.report.response == reason
                ? .recorded : .notRecorded
        case (.claim(let seen), .claim(let now)):
            let status = now.claim.status, leads: [ReviewChoice: String] = [.approve: "approved", .deny: "denied", .revoke: "revoked"]
            if status == seen.claim.status { return nil }
            if status == leads[choice] {
                return now.decidedBy == did && now.claim.reason == reason ? .recorded : .notRecorded
            }
            // It may have been approved by this decision and revoked since.
            return choice == .approve && status == "revoked" ? .unsure : .notRecorded
        case (.fact(let seen), .fact(let now)):
            if now.revision == seen.revision { return nil }
            if now.revision != seen.revision + 1 { return .unsure }
            return now.last?.reviewerDid == did && now.last?.decision == choice && now.last?.reason == reason
                ? .recorded : .notRecorded
        case (.source(let seen), .source(let now)) where now.version == seen.version: return nil
        // A decided correction or source change leaves the list, and no route says who decided it.
        default: return .unsure
        }
    }
}

/// One answer of a list. `cursor` asks for what follows, where a list has one.
struct ReviewPage<Item> {
    let items: [Item]
    var page = 1
    var hasNext = false
    var cursor: String?
}

/// What listing reviewers read and decide. The server checks the role, and who may decide what, on every request.
struct ListingReviewAPI {
    /// The item is not as this person saw it. Nothing was applied.
    static let changed: Set = ["CORRECTION_CHANGED", "CLAIM_STATE_CONFLICT", "DIRECTORY_ASSERTION_CHANGED",
                               "REFRESH_CANDIDATE_CHANGED", "REFRESH_CANDIDATE_NOT_APPLICABLE"]
    static let missing: Set = ["CORRECTION_NOT_FOUND", "CLAIM_NOT_FOUND", "DIRECTORY_ASSERTION_NOT_FOUND",
                               "REFRESH_CANDIDATE_NOT_FOUND"]
    static let independent = "INDEPENDENT_REVIEW_REQUIRED"
    static let listingChanged = "RESOURCE_REVISION_CONFLICT"
    static let notAllowed = "DIRECTORY_DECISION_NOT_ALLOWED"
    static let managerLeft = "ORGANIZATION_MANAGER_REQUIRED"
    /// A change from a public source no longer fits the listing. It stays in the list and can be dismissed. The values
    /// are catalog keys.
    static let outdated = [
        "REFRESH_RESOURCE_MISSING": "sourceReview.refusedMissing",
        "REFRESH_CONTACT_SCOPE_CHANGED": "sourceReview.refusedScope",
        "REFRESH_EVIDENCE_MISMATCH": "sourceReview.refusedEvidence",
        "REFRESH_OWNERSHIP_CONFLICT": "sourceReview.refusedOwnership",
        "REFRESH_REVISION_CONFLICT": "sourceReview.refusedListing",
        "REFRESH_CONTACT_CONFLICT": "sourceReview.refusedListing",
        "REFRESH_PROFILE_CONFLICT": "sourceReview.refusedProfile",
        "REFRESH_CORRECTION_CONFLICT": "sourceReview.refusedCorrection",
    ]
    /// Refusals that the server makes only after it found the item as it was seen, so no earlier try was recorded.
    static let untouched = Set([listingChanged, notAllowed, managerLeft, "ORGANIZATION_VERIFICATION_REQUIRED",
                                "RESOURCE_ALREADY_CLAIMED"]).union(outdated.keys)

    let api: MemberAPI

    func corrections(page: Int) async throws -> ReviewPage<ReviewItem> {
        struct Answer: Decodable { let items: [CorrectionReview]; let page: Int; let hasNextPage: Bool }
        let answer: Answer = try await api.get("/resource-corrections/review",
                                               query: [URLQueryItem(name: "page", value: String(page))])
        return ReviewPage(items: answer.items.map(ReviewItem.correction), page: answer.page, hasNext: answer.hasNextPage)
    }

    /// The newest 200, without their evidence.
    func claims() async throws -> ReviewPage<ReviewItem> {
        ReviewPage(items: try await everyClaim().map { .claim($0.withoutEvidence) })
    }

    private func everyClaim() async throws -> [ClaimReview] {
        struct Answer: Decodable { let claims: [ClaimReview]; let reviewer: Bool }
        // It has no pages, so it may need the time of a file.
        let data = try await api.download("/organizations/resource-claims")
        guard let answer = try? Readback.decode(Answer.self, from: data) else {
            throw RequestFailure(code: "INVALID_RESPONSE", status: 200)
        }
        // Anyone else is sent only their own claims, which are not for this screen.
        guard answer.reviewer else { throw RequestFailure(code: "REVIEWER_REQUIRED", status: 403) }
        return answer.claims
    }

    func services(decided: Bool, after: String?) async throws -> ReviewPage<ServiceReview> {
        struct Answer: Decodable { let items: [ServiceReview]; let nextCursor: String? }
        let query = [URLQueryItem(name: "status", value: decided ? "resolved" : "pending")]
            + (after.map { [URLQueryItem(name: "after", value: $0)] } ?? [])
        let answer: Answer = try await api.get("/admin/source-refresh/directory-evidence/services", query: query)
        return ReviewPage(items: answer.items, cursor: answer.nextCursor)
    }

    /// Everything recorded about a service, because sources can only be compared when all of them are there.
    func facts(of service: String) async throws -> [FactReview] {
        struct Body: Encodable { let subjectType = "service"; let subjectId: String; let after: String? }
        struct Answer: Decodable { let items: [FactReview]; let nextCursor: String? }
        var facts: [FactReview] = [], after: String?
        repeat {
            // The server may repeat its first answer to a key, so each look needs a new one.
            let answer: Answer = try await api.send("POST", "/admin/source-refresh/directory-evidence",
                body: Body(subjectId: service, after: after), idempotencyKey: UUID().uuidString)
            facts += answer.items
            guard answer.nextCursor == nil || answer.nextCursor != after else {
                throw RequestFailure(code: "INVALID_RESPONSE", status: 200)
            }
            after = answer.nextCursor
        } while after != nil
        return facts
    }

    /// The changes from public sources, 50 on a page and the oldest first.
    func sources(resolved: Bool, page: Int) async throws -> ReviewPage<SourceReview> {
        struct Answer: Decodable { let items: [SourceReview]; let page: Int; let hasNextPage: Bool }
        let answer: Answer = try await api.get("/admin/source-refresh/candidates", query: [
            URLQueryItem(name: "status", value: resolved ? "resolved" : "pending"),
            URLQueryItem(name: "page", value: String(page)),
        ])
        return ReviewPage(items: answer.items, page: answer.page, hasNext: answer.hasNextPage)
    }

    /// Finds `seen` again from the page it was on. Thousands can wait, so it stops where the item would have been.
    /// Decisions move what waits to earlier pages, and what is resolved to later ones.
    private func source(_ seen: SourceReview, page: Int) async throws -> SourceReview? {
        let resolved = seen.status != .pending
        var page = page
        while true {
            let found = try await sources(resolved: resolved, page: page)
            if let item = found.items.first(where: { $0.id == seen.id }) { return item }
            if resolved {
                if !found.hasNext || found.items.last?.comes(after: seen) == true { return nil }
                page += 1
            } else {
                if page <= 1 || found.items.first?.comes(after: seen) == false { return nil }
                page -= 1
            }
        }
    }

    /// Reads one item again. Nil when it left its list. A decision can only move a correction to an earlier
    /// page than `page`. A claim comes with its evidence.
    func read(_ item: ReviewItem, page: Int) async throws -> ReviewItem? {
        switch item {
        case .correction:
            for page in stride(from: page, through: 1, by: -1) {
                if let found = try await corrections(page: page).items.first(where: { $0.id == item.id }) { return found }
            }
            return nil
        case .claim: return try await everyClaim().first { $0.claim.id == item.id }.map(ReviewItem.claim)
        case .fact(let fact): return try await facts(of: fact.serviceID).first { $0.id == fact.id }.map(ReviewItem.fact)
        case .source(let seen): return try await source(seen, page: page).map(ReviewItem.source)
        }
    }

    func listing(_ uri: String) async throws -> ListingVersion { try await ListingEditorAPI(api: api).read(uri) }

    func decide(_ decision: ListingDecision) async throws {
        let (method, path) = decision.route
        if case .source = decision.item {
            struct Answer: Decodable { let applied, updated: Bool? }
            let answer: Answer = try await api.send(method, path, body: decision, idempotencyKey: decision.key)
            // An answer that does not say so proves nothing.
            guard (decision.choice == .dismiss ? answer.updated : answer.applied) == true else {
                throw RequestFailure(code: "INVALID_RESPONSE", status: 200)
            }
            return
        }
        let _: NoAnswer = try await api.send(method, path, body: decision, idempotencyKey: decision.key)
    }
}

extension RequestFailure {
    /// The catalog key that says why a decision about `item` was refused.
    func words(about item: ReviewItem?) -> String {
        switch code {
        case ListingReviewAPI.independent:
            switch item {
            case .claim: "listingReview.independentClaim"
            case .fact, .source: "listingReview.independentFact"
            default: "listingReview.independentCorrection"
            }
        case ListingReviewAPI.listingChanged: "listingReview.listingChanged"
        case ListingReviewAPI.notAllowed: "listingReview.notAllowed"
        case ListingReviewAPI.managerLeft: "listingReview.managerLeft"
        case "ORGANIZATION_VERIFICATION_REQUIRED": "listingReview.unverified"
        case "RESOURCE_ALREADY_CLAIMED": "listingReview.taken"
        case _ where ListingReviewAPI.missing.contains(code): "listingReview.gone"
        default: ListingReviewAPI.outdated[code] ?? reviewWords
        }
    }
}
