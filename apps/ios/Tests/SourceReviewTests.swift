import XCTest
@testable import PatchworkCore

/// Reviewing changes from public sources, against the server's shared fixtures.
@MainActor
final class SourceReviewTests: XCTestCase {
    private final class Lock: DeviceLock {
        var secure = true
        var asked = 0

        func unlock(reason: String) async -> Bool {
            asked += 1
            return true
        }
        func cancel() {}
    }

    private let lock = Lock()
    private let did = "did:plc:fictionalreviewer"
    private let words = "The fictional page confirms it."
    private let list = "/api/admin/source-refresh/candidates"
    private var denials = 0
    /// The answers that are left, in order. Without one, the server is offline.
    private var answers: [(Int, String)] = []

    override func setUp() async throws {
        StubServer.calls = []
        StubServer.answer = { [unowned self] _ in
            guard !answers.isEmpty else { throw URLError(.networkConnectionLost) }
            return answers.removeFirst()
        }
    }

    // MARK: Helpers

    private typealias Row = [String: Any]

    private func object(_ name: String) throws -> Row {
        let text = try StubServer.fixture("source-review-\(name)")
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? Row)
    }

    private func json(_ object: Any) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)
    }

    private func rows(_ name: String = "pending") throws -> [Row] { try XCTUnwrap(object(name)["items"] as? [Row]) }

    private func page(_ rows: [Row], _ number: Int = 1, more: Bool = false) throws -> (Int, String) {
        (200, try json(["items": rows, "page": number, "hasNextPage": more] as Row))
    }

    /// The pending changes without those at `indexes`.
    private func without(_ indexes: Int...) throws -> (Int, String) {
        try page(rows().enumerated().filter { !indexes.contains($0.offset) }.map(\.element))
    }

    private func refusal(_ name: String) throws -> (Int, String) {
        let row = try XCTUnwrap(object("refusals")[name] as? Row), code = try XCTUnwrap(row["code"] as? String)
        return (try XCTUnwrap(row["status"] as? Int), #"{"error":{"code":"\#(code)","message":"private canary"}}"#)
    }

    private func item(_ row: Row) throws -> SourceReview {
        try JSONDecoder().decode(SourceReview.self, from: Data(json(row).utf8))
    }

    private func item(_ index: Int, _ edit: (inout Row) -> Void = { _ in }) throws -> SourceReview {
        var row = try rows()[index]
        edit(&row)
        return try item(row)
    }

    private func choices(_ item: SourceReview) -> [ReviewChoice] { ReviewItem.source(item).choices(for: did, at: .now) }

    private var api: ListingReviewAPI {
        ListingReviewAPI(api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}))
    }

    /// The change at `index`, opened and read, with a choice.
    private func open(_ index: Int, _ choice: ReviewChoice) async throws -> ReviewItemModel {
        let model = ReviewItemModel(.source(try item(index)), did: did, api: api, gate: UnlockGate(lock: lock)) {
            self.denials += 1
        }
        answers = [try without()]
        await model.appear()
        model.choose(choice)
        StubServer.calls = []
        return model
    }

    /// Asks and confirms. `then` is what the server answers after the reading before the question.
    private func decide(_ model: ReviewItemModel, then next: [(Int, String)]) async throws {
        answers = [try without()] + next
        await model.ask()
        XCTAssertNotNil(model.asking)
        XCTAssertEqual(StubServer.calls.filter { $0.method != "GET" }.count, 0, "Nothing leaves before it is confirmed")
        await model.confirm(unlock: "why")
    }

    // MARK: Reading

    func testReadsAChangeAsTheServerSendsIt() throws {
        let (contact, review, new, missing) = try (item(0), item(1), item(2), item(3))
        XCTAssertEqual([contact, review, new, missing].map(\.kind), [.contact, .review, .new, .missing])
        XCTAssertEqual(contact.name, "Fictional Community Kitchen")
        XCTAssertEqual(contact.fields, ["phone", "website"])
        XCTAssertEqual(contact.now?["phone"], .text("202-555-0100"))
        XCTAssertEqual(contact.proposed?["phone"], .text("202-555-0199"))
        XCTAssertEqual(contact.sourceName, "Fictional public directory")
        XCTAssertEqual(contact.sourceURL, "https://resources.example.test/source")
        XCTAssertEqual(contact.rest.first, "name")
        XCTAssertFalse(contact.rest.contains("phone"))
        XCTAssertEqual(contact.now?["latitude"]?.plain, "41")

        XCTAssertEqual(review.reasons, ["provider-or-reviewed-profile", "non-contact-change", "contact-removed"])
        XCTAssertNil(review.proposed?["phone"])
        XCTAssertEqual(review.services.map(\.name), ["Fictional phone help"])
        XCTAssertEqual(review.services.first?.listing?.resourceUri, review.listing)

        XCTAssertNil(new.now)
        XCTAssertEqual(Set(new.fields), Set(try XCTUnwrap(new.proposed).keys))
        XCTAssertEqual(new.rest, [])

        // The source says nothing about it any more, not even a name.
        XCTAssertEqual(missing.name, "fictional-shelter")
        XCTAssertEqual(missing.sourceName, "fictional-source")
        XCTAssertEqual(missing.fields, [])
        XCTAssertNil(missing.sourceURL)
        XCTAssertFalse("\(contact)\(ReviewItem.source(contact))".contains("ictional"))
    }

    func testWhatIsDecidedCannotBeDecidedAgain() throws {
        let resolved = try rows("resolved").map { try item($0) }
        XCTAssertEqual(resolved.map(\.status), [.dismissed, .superseded])
        XCTAssertEqual(resolved[0].decisionReason, "The fictional page says otherwise.")
        XCTAssertEqual(resolved.flatMap(choices), [])
    }

    func testEverythingItShowsHasAName() throws {
        for item in try (rows() + rows("resolved")).map({ try self.item($0) }) {
            XCTAssertTrue(item.reasons.allSatisfy { SourceReview.reasonWords[$0] != nil })
            let known = SourceReview.fieldWords.map { $0.key }
            XCTAssertTrue((item.fields + item.rest).allSatisfy(known.contains))
        }
    }

    // MARK: The list

    func testTheListIsReadPageByPageAndOnlyWhenAsked() async throws {
        let review = ListingReviewModel(did: did, api: api, gate: UnlockGate(lock: lock))
        answers = [try page(rows(), more: true)]
        await review.sources.load()
        XCTAssertEqual(StubServer.calls.map(\.path), ["\(list)?status=pending&page=1"])
        XCTAssertTrue(review.sources.hasNext)
        answers = [try page(rows(), 2)]
        await review.sources.load(page: 2)
        XCTAssertEqual(StubServer.calls.count, 2)
        XCTAssertEqual(review.sources.page, 2)
        XCTAssertFalse(review.sources.hasNext)
        // Decisions emptied this page meanwhile.
        answers = [try page([], 2), try page(rows())]
        await review.sources.load()
        XCTAssertEqual(review.sources.page, 1)
        XCTAssertEqual(review.sources.items?.count, 4)

        review.resolved = true
        XCTAssertNil(review.sources.items)
        answers = [try page(rows("resolved"))]
        await review.sources.load()
        XCTAssertEqual(StubServer.calls.last?.path, "\(list)?status=resolved&page=1")
        XCTAssertEqual(review.sources.items?.count, 2)

        review.deny()
        XCTAssertNil(review.sources.items)
        review.resolved = false
        XCTAssertNil(review.sources.items)
    }

    /// Thousands can wait, so finding one again must not read every page before it.
    func testAChangeIsLookedForOnlyWhereItCanBe() async throws {
        let all = try rows(), seen = ReviewItem.source(try item(1))
        // Page 9 starts after it, so it moved to page 8.
        answers = [try page([all[2], all[3]], 9), try page([all[0], all[1]], 8)]
        var found = try await api.read(seen, page: 9)
        XCTAssertEqual(found?.id, seen.id)
        XCTAssertEqual(StubServer.calls.map(\.path), [9, 8].map { "\(list)?status=pending&page=\($0)" })
        // The page starts before where it would be, so it is gone.
        answers = [try page([all[0], all[2]], 9)]
        found = try await api.read(seen, page: 9)
        XCTAssertNil(found)
        XCTAssertEqual(StubServer.calls.count, 3)

        // What is decided moves the other way.
        let closed = try rows("resolved"), first = ReviewItem.source(try item(closed[0]))
        var earlier = closed[1]
        earlier["createdAt"] = "2026-10-01T08:00:00.000Z"
        answers = [try page([earlier], more: true), try page([closed[0]], 2)]
        found = try await api.read(first, page: 1)
        XCTAssertEqual(found?.id, first.id)
        answers = [try page([closed[1]], more: true)]
        found = try await api.read(first, page: 1)
        XCTAssertNil(found)
        XCTAssertEqual(answers.count, 0)
    }

    // MARK: What can be decided

    func testOnlyAPlainContactChangeCanBeApplied() throws {
        XCTAssertEqual(try (0..<4).map { choices(try item($0)) },
                       [[.applyContact, .dismiss], [.dismiss], [.dismiss], [.dismiss]])
        func nested(_ side: String, _ key: String, _ value: Any?) throws -> SourceReview {
            try item(0) { row in
                var values = row[side] as? Row ?? [:]
                values[key] = value
                row[side] = values
            }
        }
        let refused: [(String, SourceReview)] = try [
            ("a reason", item(0) { $0["reasons"] = ["a-new-reason"] }),
            ("a field it names", item(0) { $0["changedFields"] = ["phone", "website", "fax"] }),
            ("a field it does not name", nested("after", "fax", "202-555-0111")),
            ("a phone it cannot show", nested("after", "phone", ["main": "202-555-0111"])),
            ("a phone that goes", nested("after", "phone", nil)),
            ("a blank phone", nested("after", "phone", " ")),
            ("a phone now that it cannot show", nested("before", "phone", ["202-555-0111"])),
            ("nothing to compare with", item(0) { $0["before"] = NSNull() }),
            ("another kind", item(0) { $0["disposition"] = "review" })]
        for (name, item) in refused { XCTAssertEqual(choices(item), [.dismiss], name) }
        // A number where there was none is something the app can show.
        XCTAssertEqual(try nested("before", "phone", nil).contact, ["phone", "website"])
    }

    func testWhatThisVersionDoesNotKnowStaysAsItCame() throws {
        let item = try self.item(1) { row in
            row["disposition"] = "a-new-kind"
            row["reasons"] = ["a-new-reason"]
            var after = row["after"] as? Row ?? [:]
            after["fax"] = ["main": "202-555-0111"]
            row["after"] = after
        }
        XCTAssertEqual(item.kind, .unknown)
        XCTAssertEqual(item.kindSent, "a-new-kind")
        XCTAssertEqual(item.reasons, ["a-new-reason"])
        XCTAssertTrue(item.fields.contains("fax"))
        XCTAssertEqual(item.proposed?["fax"]?.plain, #"{"main":"202-555-0111"}"#)
        XCTAssertEqual(choices(item), [])
        XCTAssertEqual(choices(try self.item(0) { $0["status"] = "paused" }), [])
    }

    // MARK: Deciding

    func testApplyingSendsOneChangeAndOpensNothingElse() async throws {
        let model = try await open(0, .applyContact)
        XCTAssertTrue(model.canDecide, "Applying takes no reason")
        try await decide(model, then: [(200, json(XCTUnwrap(object("decided")["applied"]))), without(0)])
        let sent = try XCTUnwrap(StubServer.calls.first { $0.method == "POST" })
        XCTAssertEqual(sent.path, "\(list)/apply-contact")
        XCTAssertEqual(sent.body as NSDictionary, try XCTUnwrap(object("requests")["applied"] as? NSDictionary))
        XCTAssertEqual(model.notice, .recorded)
        XCTAssertNil(model.item)
        XCTAssertEqual(lock.asked, 1)
    }

    func testDismissingNeedsAReasonAndTheVersionThatWasSeen() async throws {
        let model = try await open(1, .dismiss)
        for bad in ["", "Too short", String(repeating: " ", count: 20), String(repeating: "x", count: 2001)] {
            model.edit(bad)
            XCTAssertFalse(model.canDecide)
        }
        model.edit(" \(words) ")
        try await decide(model, then: [(200, json(XCTUnwrap(object("decided")["dismissed"]))), without(1)])
        let sent = try XCTUnwrap(StubServer.calls.first { $0.method == "POST" })
        XCTAssertEqual(sent.path, "\(list)/dismiss")
        XCTAssertEqual(sent.body as NSDictionary, try XCTUnwrap(object("requests")["dismissed"] as? NSDictionary))
        XCTAssertEqual(model.notice, .recorded)
        XCTAssertEqual(model.reason, "")
    }

    /// The server compares the listing and the source once more. The change then stays in the list.
    func testAnOutdatedChangeIsRefusedWithItsReason() async throws {
        let cases = ["listingMissing": "Missing", "scope": "Scope", "evidence": "Evidence", "ownership": "Ownership",
                     "listingChanged": "Listing", "contactChanged": "Listing", "profileChanged": "Profile",
                     "correctionWaiting": "Correction"]
        for (name, key) in cases {
            let model = try await open(0, .applyContact)
            model.edit(words)
            try await decide(model, then: [refusal(name), without()])
            XCTAssertEqual(model.notice, .refused, name)
            XCTAssertEqual(model.refusal?.words(about: model.item), "sourceReview.refused\(key)", name)
            XCTAssertNil(model.choice, name)
            XCTAssertNil(model.unanswered, name)
            XCTAssertEqual(model.written, words, name)
            XCTAssertTrue(model.ready, name)
            XCTAssertEqual(answers.count, 0, "\(name) was not read again")
        }
    }

    func testSomeoneElsesDecisionIsNotTakenForMine() async throws {
        for (name, choice) in ["notApplicable": ReviewChoice.applyContact, "changed": .dismiss] {
            let model = try await open(0, choice)
            model.edit(words)
            try await decide(model, then: [refusal(name), without(0)])
            XCTAssertEqual(model.notice, .changed, name)
            XCTAssertNil(model.item, name)
            XCTAssertEqual(model.written, words, name)
        }
        let model = try await open(1, .dismiss)
        model.edit(words)
        try await decide(model, then: [refusal("missing"), without(1)])
        XCTAssertEqual(model.refusal?.words(about: model.item), "listingReview.gone")
        XCTAssertNil(model.item)
    }

    func testALostAnswerIsNeverCalledASuccess() async throws {
        let model = try await open(0, .applyContact)
        try await decide(model, then: [])
        XCTAssertNil(model.notice)
        XCTAssertEqual(model.waiting, "moderation.unanswered")
        // It still waits, so the first try may still arrive.
        answers = [try without()]
        await model.read()
        XCTAssertEqual(model.waiting, "moderation.unanswered")
        // The first try arrived after all, or someone else decided it. The server does not say which.
        answers = [try refusal("notApplicable"), try without(0)]
        await model.sendAgain(unlock: "why")
        let sent = StubServer.calls.filter { $0.method == "POST" }
        XCTAssertEqual(sent.count, 2)
        XCTAssertEqual(sent[0].headers["Idempotency-Key"], sent[1].headers["Idempotency-Key"])
        XCTAssertEqual(model.notice, .unsure)
        XCTAssertNil(model.item)
    }

    func testAnAnswerThatDoesNotConfirmIsNotASuccess() async throws {
        for (choice, answer) in [ReviewChoice.applyContact: #"{"applied":false}"#, .dismiss: #"{"applied":true}"#] {
            let model = try await open(0, choice)
            model.edit(words)
            try await decide(model, then: [(200, answer)])
            XCTAssertNil(model.notice)
            XCTAssertEqual(model.waiting, "moderation.unanswered")
        }
    }

    func testOnlyAnIndependentReviewerDecides() async throws {
        let model = try await open(0, .applyContact)
        try await decide(model, then: [refusal("independent")])
        XCTAssertEqual(model.refusal?.words(about: model.item), "listingReview.independentFact")
        XCTAssertEqual(denials, 0)
        answers = [try refusal("notReviewer")]
        await model.read()
        XCTAssertEqual(denials, 1)
    }
}
