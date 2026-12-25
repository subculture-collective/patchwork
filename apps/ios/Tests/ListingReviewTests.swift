import XCTest
@testable import PatchworkCore

/// Reviewing corrections, claims and copied service details, against the server's shared fixtures.
@MainActor
final class ListingReviewTests: XCTestCase {
    private final class Lock: DeviceLock {
        var secure = true
        var unlocks = true
        var asked = 0

        func unlock(reason: String) async -> Bool {
            asked += 1
            return unlocks
        }
        func cancel() {}
    }

    private let lock = Lock()
    private let did = "did:plc:fictionalreviewer"
    private let words = "The fictional page confirms it."
    private var denials = 0
    /// What the server answers to each path. A path without an answer is offline.
    private var routes: [String: (StubServer.Call) throws -> (Int, String)] = [:]

    private let corrections = "/resource-corrections/review", claims = "/organizations/resource-claims"
    private let facts = "/admin/source-refresh/directory-evidence"
    private let services = "/admin/source-refresh/directory-evidence/services"
    private let decideClaim = "/organizations/resource-claims/decision"
    private let decideFact = "/admin/source-refresh/directory-evidence/decisions"
    private let listing = "/query/directory-resource"

    override func setUp() async throws {
        StubServer.calls = []
        StubServer.answer = { [unowned self] call in
            let path = call.path.replacingOccurrences(of: "/api", with: "").split(separator: "?")[0]
            guard let route = routes[String(path)] else { throw URLError(.networkConnectionLost) }
            return try route(call)
        }
        for (path, name) in [(corrections, "corrections"), (claims, "claims"), (facts, "evidence"), (services, "services")] {
            let body = try StubServer.fixture("listing-review-\(name)")
            routes[path] = { _ in (200, body) }
        }
        let published = try StubServer.fixture("listing-detail")
        routes[listing] = { _ in (200, published) }
    }

    // MARK: Helpers

    private func json(_ object: Any) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)
    }

    private func object(_ name: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(StubServer.fixture(name).utf8)) as? [String: Any])
    }

    private func refusal(_ status: Int, _ code: String) -> (Int, String) {
        (status, #"{"error":{"code":"\#(code)","message":"private canary"}}"#)
    }

    private var api: ListingReviewAPI {
        ListingReviewAPI(api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}))
    }

    private func review() -> ListingReviewModel {
        ListingReviewModel(did: did, api: api, gate: UnlockGate(lock: lock))
    }

    /// The fixture's rows of one list, with `changes` in the one at `index`.
    private func rows(_ name: String, _ key: String, _ index: Int, _ changes: [String: Any]) throws -> String {
        var answer = try object(name), items = try XCTUnwrap(answer[key] as? [[String: Any]])
        items[index].merge(changes) { $1 }
        answer[key] = items
        return try json(answer)
    }

    private func correction(_ index: Int, _ changes: [String: Any] = [:]) throws -> CorrectionReview {
        struct Answer: Decodable { let items: [CorrectionReview] }
        let body = try rows("listing-review-corrections", "items", index, changes)
        return try JSONDecoder().decode(Answer.self, from: Data(body.utf8)).items[index]
    }

    private func claim(_ index: Int, _ changes: [String: Any] = [:]) throws -> ClaimReview {
        struct Answer: Decodable { let claims: [ClaimReview] }
        let body = try rows("listing-review-claims", "claims", index, changes)
        return try JSONDecoder().decode(Answer.self, from: Data(body.utf8)).claims[index]
    }

    /// The fact at `index` with `evidence` and, instead of its value, `value`.
    private func fact(_ index: Int, evidence: [String: Any] = [:], field: String? = nil, value: Any? = nil,
                      review: [String: Any]? = nil) throws -> FactReview {
        let body = try factRows(index, evidence: evidence, field: field, value: value, review: review)
        struct Answer: Decodable { let items: [FactReview] }
        return try JSONDecoder().decode(Answer.self, from: Data(body.utf8)).items[index]
    }

    private func factRows(_ index: Int, evidence: [String: Any] = [:], field: String? = nil, value: Any? = nil,
                          review: [String: Any]? = nil) throws -> String {
        let items = try XCTUnwrap(object("listing-review-evidence")["items"] as? [[String: Any]])
        var assertion = try XCTUnwrap(items[index]["assertion"] as? [String: Any])
        assertion["evidence"] = try XCTUnwrap(assertion["evidence"] as? [String: Any]).merging(evidence) { $1 }
        if let field { assertion["field"] = field }
        if let value { assertion["value"] = value }
        var changes: [String: Any] = ["assertion": assertion]
        if let review { changes["review"] = review }
        return try rows("listing-review-evidence", "items", index, changes)
    }

    private func reviewed(by did: String, _ decision: String = "accept", revision: Int = 1) -> [String: Any] {
        ["revision": revision, "decision": decision, "reviewState": "reviewed", "conflictState": "none",
         "reviewerDid": did, "reason": words, "decidedAt": "2026-12-15T12:00:00.000Z"]
    }

    /// An open item that was read, with a choice and a reason.
    private func open(_ item: ReviewItem, _ choice: ReviewChoice) async -> ReviewItemModel {
        let model = ReviewItemModel(item, did: did, api: api, gate: UnlockGate(lock: lock)) { self.denials += 1 }
        await model.appear()
        model.choose(choice)
        model.edit("  \(words)  ")
        StubServer.calls = []
        return model
    }

    private func calls(_ path: String, _ method: String) -> [StubServer.Call] {
        StubServer.calls.filter { $0.path == "/api" + path && $0.method == method }
    }

    /// Answers the reading of the corrections and the decision, which share a path.
    private func answerCorrections(_ list: String? = nil, decision: @escaping () throws -> (Int, String)) throws {
        let first = try list ?? StubServer.fixture("listing-review-corrections")
        routes[corrections] = { call in call.method == "GET" ? (200, first) : try decision() }
    }

    // MARK: Rules

    func testAFactOffersExactlyWhatTheServerAllows() throws {
        struct Table: Decodable {
            struct Row: Decodable {
                let reviewState, conflictState: String
                let confirmedAt, expiresAt: String?
                let refusals: [String?]
            }
            let now: String
            let decisions: [ReviewChoice]
            let cases: [Row]
        }
        let table = try JSONDecoder().decode(Table.self, from: Data(StubServer.fixture("listing-review-transitions").utf8))
        let now = try XCTUnwrap(PublicTime.date(table.now))
        XCTAssertFalse(table.cases.isEmpty)
        for row in table.cases {
            let fact = try self.fact(0, evidence: [
                "reviewState": row.reviewState, "conflictState": row.conflictState,
                "confirmedAt": row.confirmedAt as Any? ?? NSNull(), "expiresAt": row.expiresAt as Any? ?? NSNull()])
            XCTAssertEqual(table.decisions.map { fact.refusal(of: $0, at: now)?.rawValue }, row.refusals, "\(row)")
            XCTAssertEqual(ReviewItem.fact(fact).choices(for: did, at: now),
                           zip(table.decisions, row.refusals).filter { $1 == nil }.map(\.0))
        }
    }

    func testWhatThisVersionCannotReadCannotBeDecided() throws {
        let odd: [ReviewItem] = try [
            .fact(fact(0, value: "brand-new")), .fact(fact(0, field: "brandNew")), .fact(fact(4, value: ["weekly": [Int]()])),
            .fact(fact(0, evidence: ["reviewState": "brand-new"])), .fact(fact(0, evidence: ["conflictState": "brand-new"])),
            .claim(claim(0, ["status": "brand-new"])), .correction(correction(0, ["status": "brand-new"]))]
        for item in odd { XCTAssertEqual(item.choices(for: did, at: .now), []) }
        // Applying it would leave something out, but the rest is possible.
        let answer = ["patch": ["openHours": "Fictional", "brandNew": "Fictional"]]
        XCTAssertEqual(ReviewItem.correction(try correction(0, ["provider_answer": answer])).choices(for: did, at: .now),
                       [.ask, .decline, .duplicate])
    }

    func testAClaimIsNotOfferedToThoseWhoMadeIt() throws {
        XCTAssertEqual(ReviewItem.claim(try claim(0)).choices(for: did, at: .now), [.approve, .deny])
        XCTAssertEqual(ReviewItem.claim(try claim(1)).choices(for: did, at: .now), [], "They manage the organization")
        XCTAssertEqual(ReviewItem.claim(try claim(0)).choices(for: "did:plc:fictionalapplicant", at: .now), [])
        XCTAssertEqual(ReviewItem.claim(try claim(2)).choices(for: did, at: .now), [.revoke])
        XCTAssertEqual(ReviewItem.claim(try claim(2, ["status": "revoked"])).choices(for: did, at: .now), [])
    }

    func testAFactIsNotOfferedToThePersonWhoCollectedIt() throws {
        struct Answer: Decodable { let items: [FactReview] }
        func collected(by who: Any) throws -> FactReview {
            let body = try rows("listing-review-evidence", "items", 0, ["collectedBy": who])
            return try JSONDecoder().decode(Answer.self, from: Data(body.utf8)).items[0]
        }
        XCTAssertEqual(ReviewItem.fact(try collected(by: ["kind": "you"])).choices(for: did, at: .now), [])
        for (who, kind) in [(["kind": "account"] as Any, FactReview.Collector.Kind.account), (["kind": "brand-new"], .unknown), (NSNull(), .unknown)] {
            let fact = try collected(by: who)
            XCTAssertEqual(fact.collector.kind, kind)
            XCTAssertFalse(ReviewItem.fact(fact).choices(for: did, at: .now).isEmpty)
        }
        XCTAssertEqual(try fact(0).collector, .init(kind: .source, name: "fictional-import"))
    }

    func testReadsWhatSourcesSay() throws {
        XCTAssertEqual(try fact(0).value, .words(["walk-in"]))
        XCTAssertEqual(try fact(3).value, .words(["Ages 18 and over"]))
        XCTAssertEqual(try fact(5).value, .words(["English", "Spanish"]))
        guard case .hours(let hours) = try fact(4).value else { return XCTFail("No hours") }
        XCTAssertEqual(hours.weekly, [WeeklyHours(day: 2, interval: ServiceInterval(start: 600, end: 840))])
        // The last decision counts, not what the collection said.
        XCTAssertEqual(try fact(1).status, .reviewed)
        XCTAssertEqual(try fact(1).revision, 1)
        XCTAssertNil(try fact(2).expiresAt)
        let sent = try correction(2)
        XCTAssertEqual(sent.sent, [.hours: "Wednesdays, 9 to 1 (fictional).", .website: "https://resources.example.test/info",
                                   .phone: ""])
        XCTAssertTrue(sent.fromProvider && sent.confirms && sent.readable)
        XCTAssertEqual(sent.recipient, "kitchen@resources.example.test")
    }

    func testSaysWhatADecisionCauses() throws {
        let plain = ReviewItem.correction(try correction(0)), provider = ReviewItem.correction(try correction(2))
        XCTAssertEqual(plain.effects(of: .apply, fields: [.phone]), ["listingReview.applyEffect"])
        XCTAssertEqual(provider.effects(of: .apply, fields: [.hours, .website, .phone]),
                       ["listingReview.applyEffect", "listingReview.applyHoursEffect", "listingReview.applyConfirmsEffect"])
        let closure = ReviewItem.correction(try correction(0, ["category": "closure"]))
        XCTAssertTrue(closure.effects(of: .apply, fields: [.name]).contains("listingReview.applyClosureEffect"))
        let fact = ReviewItem.fact(try self.fact(0))
        XCTAssertEqual(fact.effects(of: .accept, listed: true), ["listingReview.acceptEffect"])
        XCTAssertEqual(fact.effects(of: .accept, listed: false), ["listingReview.acceptUnlistedEffect"])
        for choice in ReviewChoice.choices { XCTAssertFalse(plain.effects(of: choice).isEmpty, "\(choice)") }
    }

    // MARK: Lists

    func testTheClaimsListHoldsNoEvidenceAndNothingPrintsWhatPeopleWrote() async throws {
        let model = review()
        await model.claims.load()
        await model.corrections.load()
        XCTAssertEqual(model.claims.items?.count, 3)
        for item in model.claims.items ?? [] {
            guard case .claim(let claim) = item else { return XCTFail("No claim") }
            XCTAssertNil(claim.evidence)
        }
        let open = await open(.claim(try claim(0)), .approve)
        await open.ask()
        var dumped = ""
        dump(model, to: &dumped)
        dump(model.corrections, to: &dumped)
        dump(open, to: &dumped)
        dump(try claim(0), to: &dumped)
        dump(try correction(0), to: &dumped)
        dump(try fact(0), to: &dumped)
        dump(try XCTUnwrap(open.asking), to: &dumped)
        let printed = "\(try claim(0))\(try correction(0))\(try fact(0))\(try XCTUnwrap(open.asking))\(ReviewItem.claim(try claim(0)))"
        XCTAssertFalse((dumped + printed).lowercased().contains("fictional staff"))
        XCTAssertFalse((dumped + printed).contains("phone number"))
        XCTAssertFalse((dumped + printed).contains("No appointment"))
    }

    func testAListKeepsItsRowsWhileItLoadsAndFindsTheirPageAgain() async throws {
        let model = review()
        await model.corrections.load()
        let rows = model.corrections.items
        routes[corrections] = nil
        await model.corrections.load()
        XCTAssertEqual(model.corrections.items, rows)
        XCTAssertEqual(model.corrections.failure?.code, "OFFLINE")
        // The decisions made on page 2 emptied it.
        let first = try StubServer.fixture("listing-review-corrections")
        routes[corrections] = { call in
            (200, call.path.contains("page=2") ? #"{"items":[],"page":2,"hasNextPage":false}"# : first)
        }
        await model.corrections.load(page: 2)
        XCTAssertEqual(model.corrections.page, 1)
        XCTAssertEqual(model.corrections.items, rows)
    }

    func testServicesAreReadAgainAsFarAsBefore() async throws {
        let items = try XCTUnwrap(object("listing-review-services")["items"] as? [[String: Any]])
        let first = try json(["items": [items[0]], "nextCursor": "one"])
        let second = try json(["items": [items[1]], "nextCursor": NSNull()])
        routes[services] = { call in (200, call.path.contains("after=one") ? second : first) }
        let model = review()
        await model.services.load()
        XCTAssertEqual(model.services.items?.map(\.id), ["fictional-meals"])
        await model.services.more()
        XCTAssertEqual(model.services.items?.map(\.id), ["fictional-meals", "fictional-warmline"])
        await model.services.load()
        XCTAssertEqual(model.services.items?.count, 2)
        XCTAssertNil(model.services.cursor)
        XCTAssertTrue(StubServer.calls.allSatisfy { $0.path.contains("status=pending") })
        model.decided = true
        XCTAssertNil(model.services.items)
        await model.services.load()
        XCTAssertTrue(StubServer.calls.last?.path.contains("status=resolved") == true)
    }

    func testFactsAreReadToTheEndAndNeverInCircles() async throws {
        let items = try XCTUnwrap(object("listing-review-evidence")["items"] as? [[String: Any]])
        let first = try json(["items": [items[0]], "nextCursor": "one"])
        let last = try json(["items": [items[1]], "nextCursor": NSNull()])
        routes[facts] = { call in (200, call.body["after"] == nil ? first : last) }
        let found = try await api.facts(of: "fictional-meals")
        XCTAssertEqual(found.count, 2)
        XCTAssertEqual(Set(StubServer.calls.map { $0.headers["Idempotency-Key"] }).count, 2)
        routes[facts] = { _ in (200, first) }
        do {
            _ = try await api.facts(of: "fictional-meals")
            XCTFail("It never ends")
        } catch let failure as RequestFailure { XCTAssertEqual(failure.code, "INVALID_RESPONSE") }
    }

    func testSomeoneWithoutTheRoleSeesNothing() async throws {
        // The server answers with that person's own claims.
        var own = try object("listing-review-claims")
        own["reviewer"] = false
        let body = try json(own)
        routes[claims] = { _ in (200, body) }
        let model = review()
        await model.corrections.load()
        model.part = .claims
        await model.claims.load()
        XCTAssertTrue(model.denied)
        XCTAssertNil(model.claims.items)
        XCTAssertNil(model.corrections.items)
        XCTAssertNil(model.part)

        let refused = refusal(403, "REVIEWER_REQUIRED")
        let open = await open(.fact(try fact(0)), .accept)
        await open.ask()
        routes[decideFact] = { _ in refused }
        await open.confirm(unlock: "why")
        XCTAssertEqual(denials, 1)
        XCTAssertNil(open.notice)
    }

    // MARK: What is sent

    func testSendsWhatTheServerExpects() async throws {
        let decided = try object("listing-review-decided"), expected = try object("listing-review-requests")
        let answers = try ["correction", "claim", "fact"].map { try json(XCTUnwrap(decided[$0])) }
        try answerCorrections { (200, answers[0]) }
        routes[decideClaim] = { _ in (200, answers[1]) }
        routes[decideFact] = { _ in (200, answers[2]) }

        func sent(_ name: String, _ path: String, _ method: String, _ model: ReviewItemModel) async throws {
            await model.ask()
            XCTAssertNotNil(model.asking, name)
            XCTAssertEqual(calls(path, method).count, 0, "Nothing leaves before the confirmation")
            await model.confirm(unlock: "why")
            XCTAssertEqual(model.notice, .recorded, name)
            XCTAssertEqual(model.reason, "")
            let body = try XCTUnwrap(calls(path, method).last?.body, name) as NSDictionary
            XCTAssertEqual(body, try XCTUnwrap(expected[name] as? NSDictionary), name)
        }

        var model = await open(.correction(try correction(0)), .ask)
        model.edit("Which fictional number is right?")
        try await sent("correctionAsked", corrections, "POST", model)

        model = await open(.correction(try correction(0)), .apply)
        XCTAssertFalse(model.canDecide, "The listing was not loaded")
        await model.readListing()
        model.edit(field: .phone)
        XCTAssertFalse(model.canDecide)
        model.edit(.phone, "+1-202-555-0199")
        XCTAssertFalse(model.canDecide, "It needs a source")
        model.edit(source: "https://resources.example.test/contact")
        try await sent("correctionApplied", corrections, "POST", model)

        model = await open(.correction(try correction(2)), .apply)
        await model.readListing()
        try await sent("providerAnswerApplied", corrections, "POST", model)

        try await sent("claimApproved", decideClaim, "PUT", open(.claim(claim(0)), .approve))
        try await sent("factAccepted", decideFact, "POST", open(.fact(fact(4)), .accept))
        XCTAssertEqual(lock.asked, 5)
    }

    func testAReasonHasTheServersLength() async throws {
        let model = await open(.fact(try fact(0)), .accept)
        XCTAssertTrue(model.canDecide)
        for bad in ["Too short", String(repeating: "a", count: 2001), "         x         "] {
            model.edit(bad)
            XCTAssertFalse(model.canDecide)
            await model.ask()
            XCTAssertNil(model.asking)
        }
    }

    func testNothingIsSentWithoutTheUnlock() async throws {
        let model = await open(.fact(try fact(0)), .accept)
        lock.unlocks = false
        await model.ask()
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .notUnlocked)
        lock.secure = false
        await model.ask()
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .noPasscode)
        await model.ask()
        model.cancel()
        await model.confirm(unlock: "why")
        XCTAssertEqual(calls(decideFact, "POST").count, 0)
        XCTAssertEqual(model.written, words)
    }

    // MARK: Changed meanwhile

    func testAnItemThatChangedIsReadBeforeItCanBeDecided() async throws {
        let claimed = try rows("listing-review-claims", "claims", 0, ["organization_name": "Fictional New Name"])
        let edited = try rows("listing-review-corrections", "items", 0, ["revision": 2, "explanation": "Fictional answer"])
        let competing = try factRows(0, review: reviewed(by: "did:plc:fictionalotherreviewer"))
        let cases: [(ReviewItem, ReviewChoice, String, String)] = try [
            (.claim(claim(0)), .approve, claims, claimed), (.correction(correction(0)), .decline, corrections, edited),
            (.fact(fact(0)), .accept, facts, competing)]
        for (item, choice, path, body) in cases {
            let model = await open(item, choice)
            routes[path] = { _ in (200, body) }
            await model.ask()
            XCTAssertNil(model.asking)
            XCTAssertEqual(model.notice, .changed)
            XCTAssertNil(model.choice)
            XCTAssertFalse(model.canDecide)
            XCTAssertEqual(model.written, words, "What was written stays")
            XCTAssertNotEqual(model.item?.withoutEvidence, item.withoutEvidence)
        }
        XCTAssertTrue(StubServer.calls.allSatisfy { $0.method == "GET" || $0.path == "/api" + facts })
    }

    func testAnOutdatedDecisionIsRefusedAndReadAgain() async throws {
        let model = await open(.correction(try correction(0)), .duplicate)
        await model.ask()
        let refused = refusal(409, "CORRECTION_CHANGED")
        let newer = try rows("listing-review-corrections", "items", 0, ["revision": 2])
        try answerCorrections(newer) { refused }
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .changed)
        XCTAssertNil(model.choice)
        XCTAssertNil(model.unanswered)
        guard case .correction(let now) = model.item else { return XCTFail("No correction") }
        XCTAssertEqual(now.report.revision, 2)
    }

    func testAChangedListingHasToBeLoadedAgain() async throws {
        let model = await open(.correction(try correction(2)), .apply)
        await model.readListing()
        await model.ask()
        let refused = refusal(409, "RESOURCE_REVISION_CONFLICT")
        try answerCorrections { refused }
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .refused)
        XCTAssertEqual(model.refusal?.words(about: model.item), "listingReview.listingChanged")
        XCTAssertNil(model.change.listing)
        XCTAssertEqual(model.choice, .apply)
        XCTAssertFalse(model.canDecide)
    }

    func testRefusalsSayWhyAndRecordNothing() async throws {
        let refusals = try object("listing-review-refusals")
        func said(_ name: String, _ item: ReviewItem, _ choice: ReviewChoice, _ path: String) async throws -> String? {
            let row = try XCTUnwrap(refusals[name] as? [String: Any])
            let answer = refusal(try XCTUnwrap(row["status"] as? Int), try XCTUnwrap(row["code"] as? String))
            let model = await open(item, choice)
            await model.ask()
            if path == corrections { try answerCorrections { answer } } else { routes[path] = { _ in answer } }
            await model.confirm(unlock: "why")
            XCTAssertEqual(model.notice, .refused, name)
            XCTAssertNil(model.unanswered, name)
            return model.refusal?.words(about: model.item)
        }
        let claim = ReviewItem.claim(try self.claim(0)), fact = ReviewItem.fact(try self.fact(0))
        let correction = ReviewItem.correction(try self.correction(0))
        let cases: [(String, ReviewItem, ReviewChoice, String, String)] = [
            ("independent", correction, .ask, corrections, "listingReview.independentCorrection"),
            ("independent", claim, .approve, decideClaim, "listingReview.independentClaim"),
            ("independent", fact, .accept, decideFact, "listingReview.independentFact"),
            ("claimApplicantLeft", claim, .approve, decideClaim, "listingReview.managerLeft"),
            ("claimUnverified", claim, .approve, decideClaim, "listingReview.unverified"),
            ("claimTaken", claim, .approve, decideClaim, "listingReview.taken"),
            ("claimMissing", claim, .deny, decideClaim, "listingReview.gone"),
            ("factNotAllowed", fact, .accept, decideFact, "listingReview.notAllowed"),
            ("factMissing", fact, .accept, decideFact, "listingReview.gone")]
        for (name, item, choice, path, expected) in cases {
            let words = try await said(name, item, choice, path)
            XCTAssertEqual(words, expected, name)
        }
        XCTAssertEqual(denials, 0, "None of these takes the role away")
    }

    // MARK: Lost answers

    func testALostAnswerIsNeverCalledRecordedUntilTheServerSaysSo() async throws {
        let model = await open(.fact(try fact(0)), .accept)
        await model.ask()
        await model.confirm(unlock: "why")
        XCTAssertNil(model.notice)
        XCTAssertEqual(model.waiting, "moderation.unanswered")
        model.edit("Something else entirely")
        XCTAssertEqual(model.written, words)
        // It is as it was, so the first try may still arrive.
        await model.read()
        XCTAssertEqual(model.waiting, "moderation.unanswered")

        await model.sendAgain(unlock: "why")
        let sent = calls(decideFact, "POST")
        XCTAssertEqual(sent.count, 2)
        XCTAssertEqual(sent[0].headers["Idempotency-Key"], sent[1].headers["Idempotency-Key"])
        XCTAssertEqual(sent[0].body as NSDictionary, sent[1].body as NSDictionary)

        // The first try had arrived, so the second is refused as outdated.
        let refused = refusal(409, "DIRECTORY_ASSERTION_CHANGED")
        let now = try factRows(0, review: reviewed(by: did))
        routes[decideFact] = { _ in refused }
        routes[facts] = { _ in (200, now) }
        await model.sendAgain(unlock: "why")
        XCTAssertEqual(model.notice, .recorded)
        XCTAssertNil(model.waiting)
    }

    func testReadsWhatBecameOfALostDecision() throws {
        func fate(_ item: ReviewItem, _ choice: ReviewChoice, _ now: ReviewItem?) -> DecisionNotice? {
            ListingDecision(item: item, choice: choice, reason: words, change: ListingChange(for: item))
                .outcome(now: now, did: did)
        }
        let correction = ReviewItem.correction(try self.correction(0))
        func answered(_ revision: Int, _ response: String) throws -> ReviewItem {
            .correction(try self.correction(0, ["revision": revision, "status": "needs-information", "response": response]))
        }
        XCTAssertNil(fate(correction, .ask, correction))
        XCTAssertEqual(fate(correction, .ask, try answered(2, words)), .recorded)
        XCTAssertEqual(fate(correction, .ask, try answered(2, "Someone else asked")), .notRecorded)
        XCTAssertEqual(fate(correction, .ask, try answered(3, words)), .unsure)
        XCTAssertEqual(fate(correction, .apply, nil), .unsure, "It left the list, and nothing says who decided it")

        let claim = ReviewItem.claim(try self.claim(0))
        func decided(_ status: String, _ by: String) throws -> ReviewItem {
            .claim(try self.claim(0, ["status": status, "decided_by_did": by, "decision_reason": words]))
        }
        XCTAssertNil(fate(claim, .approve, claim))
        XCTAssertEqual(fate(claim, .approve, try decided("approved", did)), .recorded)
        XCTAssertEqual(fate(claim, .approve, try decided("approved", "did:plc:other")), .notRecorded)
        XCTAssertEqual(fate(claim, .approve, try decided("denied", did)), .notRecorded)
        XCTAssertEqual(fate(claim, .approve, try decided("revoked", did)), .unsure)

        let fact = ReviewItem.fact(try self.fact(0))
        XCTAssertEqual(fate(fact, .accept, .fact(try self.fact(0, review: reviewed(by: did)))), .recorded)
        XCTAssertEqual(fate(fact, .accept, .fact(try self.fact(0, review: reviewed(by: "did:plc:other")))), .notRecorded)
        XCTAssertEqual(fate(fact, .reject, .fact(try self.fact(0, review: reviewed(by: did)))), .notRecorded)
        XCTAssertEqual(fate(fact, .accept, .fact(try self.fact(0, review: reviewed(by: did, revision: 2)))), .unsure)
    }

    func testAStoredServerErrorOfAClaimIsReadAndNotRepeated() async throws {
        let model = await open(.claim(try claim(0)), .deny)
        await model.ask()
        let failed = refusal(500, "REQUEST_FAILED")
        routes[decideClaim] = { _ in failed }
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.waiting, "moderation.unansweredLook")
        await model.sendAgain(unlock: "why")
        XCTAssertEqual(calls(decideClaim, "PUT").count, 1)
        await model.read()
        XCTAssertEqual(model.notice, .notRecorded)
        XCTAssertTrue(model.canDecide)
    }

    func testAPausedServiceRefusesClearly() async throws {
        let model = await open(.fact(try fact(0)), .accept)
        await model.ask()
        let paused = refusal(503, "MAINTENANCE_MODE_ACTIVE")
        routes[decideFact] = { _ in paused }
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .refused)
        XCTAssertNil(model.unanswered)
    }

    // MARK: Afterwards

    func testAfterADecisionTheItemStaysAndADecidedCorrectionIsGone() async throws {
        let model = await open(.correction(try correction(0)), .duplicate)
        await model.ask()
        let rest = try json(["items": Array(XCTUnwrap(object("listing-review-corrections")["items"] as? [Any]).dropFirst()),
                             "page": 1, "hasNextPage": false])
        try answerCorrections(rest) { (200, #"{"updated":true}"#) }
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .recorded)
        XCTAssertNil(model.item, "Nothing else opens in its place")
        XCTAssertFalse(model.canDecide)
    }

    func testEvidenceIsThereOnlyWhileItsClaimIsOpen() async throws {
        func evidence(_ model: ReviewItemModel) -> String? {
            if case .claim(let claim) = model.item { claim.evidence } else { nil }
        }
        let model = ReviewItemModel(.claim(try claim(0).withoutEvidence), did: did, api: api,
                                    gate: UnlockGate(lock: lock)) {}
        XCTAssertNil(evidence(model))
        await model.appear()
        XCTAssertNotNil(evidence(model))
        model.choose(.approve)
        model.edit(words)
        await model.ask()
        guard case .claim(let asked) = model.asking?.item else { return XCTFail("No question") }
        XCTAssertNil(asked.evidence)
        model.disappear()
        XCTAssertNil(evidence(model))
        XCTAssertNil(model.asking)
        XCTAssertFalse(model.ready)
        // An answer that comes after that does not bring it back.
        await model.read()
        XCTAssertNil(evidence(model))
        await model.appear()
        XCTAssertNotNil(evidence(model))
        XCTAssertTrue(model.ready)
    }
}
