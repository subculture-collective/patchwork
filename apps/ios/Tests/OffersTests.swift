import XCTest
@testable import PatchworkCore

private let uri = "at://did:plc:fictionalowner/app.patchwork.aid.post/groceries"

/// Every answer here is one the server's own test produced, or a small change to it.
@MainActor
final class OffersTests: XCTestCase {
    /// What the server answers, in order. Nil, and an empty queue, is a connection that drops.
    private var queue: [(Int, String)?] = []
    private var refusedSessions = 0

    override func setUp() async throws {
        StubServer.calls = []
        StubServer.answer = { _ in
            guard !self.queue.isEmpty, let answer = self.queue.removeFirst() else { throw URLError(.notConnectedToInternet) }
            return answer
        }
    }

    private func model(_ name: String, post: String? = uri) -> OffersModel {
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: { self.refusedSessions += 1 })
        return OffersModel(api: OffersAPI(api: api, did: "did:plc:fictional\(name)"), uri: post)
    }

    // Fixtures come back as dictionaries that can be changed in place.
    private func fixture(_ name: String) throws -> NSMutableDictionary {
        let data = Data(try StubServer.fixture(name).utf8)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data, options: .mutableContainers) as? NSMutableDictionary)
    }

    private func row(_ object: NSMutableDictionary, _ list: String, _ index: Int = 0) -> NSMutableDictionary {
        (object[list] as! NSMutableArray)[index] as! NSMutableDictionary
    }

    private func nothing() -> NSMutableDictionary {
        ["pickups": NSMutableArray(), "offers": NSMutableArray(), "connections": NSMutableArray()]
    }

    private func received(pickup: [String: Any] = [:], second: [String: Any] = [:]) throws -> NSMutableDictionary {
        let mine = try fixture("coordination-owner")
        row(mine, "pickups").addEntries(from: pickup)
        row(mine, "offers", 1).addEntries(from: second)
        return mine
    }

    private func sent(status: String = "pending") throws -> NSMutableDictionary {
        let mine = try fixture("coordination-responder")
        row(mine, "offers")["status"] = status
        return mine
    }

    private func answer(_ object: Any, _ status: Int = 200) throws {
        queue.append((status, String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)))
    }

    private func answer(fixture name: String, _ status: Int = 200) throws {
        try answer(fixture(name), status)
    }

    private func refuse(_ status: Int, _ code: String) throws {
        try answer(["error": ["code": code, "message": "fictional"]], status)
    }

    private func refuse(_ name: String) throws {
        let refusal = try XCTUnwrap(fixture("coordination-refusals")[name] as? NSDictionary)
        try refuse(XCTUnwrap(refusal["status"] as? Int), XCTUnwrap(refusal["code"] as? String))
    }

    private func drop() { queue.append(nil) }

    /// What a post's screen reads: the member's list, then the post.
    private func answerRead(_ mine: NSMutableDictionary, post change: [String: Any] = [:]) throws {
        try answer(mine)
        let post = try fixture("coordination-post")
        row(post, "results").addEntries(from: change)
        try answer(post)
    }

    private func show(_ model: OffersModel, _ mine: NSMutableDictionary, post: [String: Any] = [:]) async throws {
        try answerRead(mine, post: post)
        await model.reload()
        StubServer.calls = []
    }

    private func changes() -> [StubServer.Call] {
        defer { StubServer.calls = [] }
        return StubServer.calls.filter { $0.method == "POST" }
    }

    private func key(_ call: StubServer.Call) -> String? { call.headers["Idempotency-Key"] }

    private func waiting(_ model: OffersModel) throws -> Offer {
        try XCTUnwrap(model.mine?.offers.first(where: \.pending))
    }

    func testReadsTheListWithTitlesAndTellsEmptyFromFailed() async throws {
        let list = model("owner", post: nil)
        try answer(received())
        let post = ["uri": uri, "title": "Groceries needed", "status": "open", "postType": "request",
                    "publicationState": "projected", "publication": "projected"]
        let page: [String: Any] = ["page": 1, "pageSize": 20, "total": 1, "hasNextPage": false, "requests": [post]]
        try answer(page)
        await list.reload()
        XCTAssertEqual(list.mine?.offers.map(\.status), ["accepted", "pending", "pending"])
        XCTAssertEqual(list.mine?.pickup(uri), Pickup(requestUri: uri, helperCapacity: 2, configured: true,
                                                     status: "assigned", occupied: 1, active: 1))
        XCTAssertEqual(list.mine?.ownPosts, [uri])
        XCTAssertEqual(list.titles[uri], "Groceries needed")
        // Without titles the list still shows.
        try answer(nothing())
        try refuse(503, "UNAVAILABLE")
        await list.reload()
        XCTAssertEqual(list.mine?.offers, [])
        XCTAssertNil(list.loadFailure)
        drop()
        await list.reload()
        XCTAssertNil(list.mine)
        XCTAssertEqual(list.loadFailure, "member.offline")
        let sideways = try sent()
        row(sideways, "offers")["direction"] = "sideways"
        try answer(sideways)
        await list.reload()
        XCTAssertNil(list.mine)
        XCTAssertEqual(list.loadFailure, "member.failed")
    }

    func testSendsOneOfferAndShowsItWaiting() async throws {
        let helper = model("helper")
        try await show(helper, nothing())
        XCTAssertFalse(helper.owner)
        helper.edit(note: " I can bring groceries on Tuesday. ")
        try answer(fixture: "coordination-offer-sent", 201)
        try answerRead(sent())
        await helper.respond()
        let call = try XCTUnwrap(changes().first)
        XCTAssertEqual(call.path, "/api/coordination/offers")
        XCTAssertEqual(call.body["note"] as? String, "I can bring groceries on Tuesday.")
        XCTAssertEqual(Set(call.body.keys), ["requestUri", "note"])
        XCTAssertEqual(helper.notice, "offers.sent")
        XCTAssertEqual(helper.note, "")
        XCTAssertNotNil(helper.mine?.standing(uri))
        // It cannot be sent twice from here.
        await helper.respond()
        XCTAssertEqual(StubServer.calls.count, 0)
    }

    func testALostAnswerRepeatsItsKeyAndNeverCountsAsSent() async throws {
        let helper = model("helper")
        try await show(helper, nothing())
        helper.edit(note: "Fictional note")
        drop()
        try answerRead(nothing())
        await helper.respond()
        XCTAssertEqual(helper.notice, "offers.unconfirmed")
        XCTAssertEqual(helper.note, "Fictional note")
        let first = try XCTUnwrap(changes().first)
        try answer(fixture: "coordination-offer-sent", 201)
        try answerRead(sent())
        await helper.respond()
        let second = try XCTUnwrap(changes().first)
        XCTAssertNotNil(key(first))
        XCTAssertEqual(key(first), key(second))
        XCTAssertEqual(first.body as NSDictionary, second.body as NSDictionary)
        XCTAssertEqual(helper.notice, "offers.sent")
        // Withdrawn and offered again with the same words, it is a new offer.
        let cancelled = try fixture("coordination-offer-sent")
        (cancelled["offer"] as! NSMutableDictionary)["status"] = "cancelled"
        try answer(cancelled)
        try answerRead(sent(status: "cancelled"))
        await helper.decide(try waiting(helper), .cancel)
        XCTAssertEqual(changes().first?.body["decision"] as? String, "cancel")
        XCTAssertEqual(helper.notice, "offers.withdrawn")
        helper.edit(note: "Fictional note")
        try answer(fixture: "coordination-offer-sent", 201)
        try answerRead(sent())
        await helper.respond()
        XCTAssertNotEqual(key(first), changes().first.flatMap(key))
    }

    func testALostAnswerIsFoundInTheListAndAnOldOneIsNotBelieved() async throws {
        let helper = model("helper")
        try await show(helper, nothing())
        drop()
        try answerRead(sent())
        await helper.respond()
        XCTAssertEqual(helper.notice, "offers.sent")

        let other = model("helper")
        try await show(other, nothing())
        drop()
        drop()
        await other.respond()
        XCTAssertNil(other.mine)
        XCTAssertEqual(other.notice, "offers.unconfirmed")
        // Meanwhile the owner declined it. The server repeats its first answer for the key.
        try answerRead(sent(status: "declined"))
        await other.reload()
        try answer(fixture: "coordination-offer-sent", 201)
        try answerRead(sent(status: "declined"))
        await other.respond()
        XCTAssertEqual(other.notice, "offers.changed")
        XCTAssertNil(other.mine?.standing(uri))
    }

    func testEveryRefusalSaysWhyAndKeepsTheNote() async throws {
        let refusals = [
            ("ownRequest", "offers.refusedOwn"), ("examplePost", "offers.refusedDemo"),
            ("closedPost", "offers.refusedClosed"), ("missingPost", "offers.gone"),
            ("otherDeactivated", "offers.refusedDeactivated"), ("blocked", "offers.refusedBlocked"),
            ("underReview", "offers.refusedModeration"), ("alreadyAnswered", "offers.refusedAlready"),
            ("noVolunteerProfile", "offers.refusedProfile"),
        ]
        for (name, text) in refusals {
            let helper = model("helper")
            try await show(helper, nothing())
            helper.edit(note: "Fictional note")
            try refuse(name)
            try answerRead(nothing())
            await helper.respond()
            XCTAssertEqual(helper.notice, text, name)
            XCTAssertEqual(helper.note, "Fictional note")
            XCTAssertEqual(helper.needsProfile, name == "noVolunteerProfile", name)
            let refused = changes().first.flatMap(key)
            // The server settled that try, so the next one is new.
            try refuse(name)
            try answerRead(nothing())
            await helper.respond()
            XCTAssertNotEqual(refused, changes().first.flatMap(key), name)
        }
    }

    func testConsentAndDeactivationChangeNothingAndCheckTheSession() async throws {
        for (code, text) in [("CURRENT_POLICY_CONSENT_REQUIRED", "member.consentRequired"),
                             ("ACCOUNT_DEACTIVATED", "auth.deactivated")] {
            let owner = model("owner")
            try await show(owner, received())
            refusedSessions = 0
            try refuse(403, code)
            try refuse(403, code)
            await owner.decide(try waiting(owner), .accept)
            XCTAssertEqual(owner.notice, text)
            XCTAssertEqual(owner.loadFailure, text)
            XCTAssertNil(owner.mine)
            XCTAssertEqual(refusedSessions, 2)
        }
    }

    func testAcceptsOnlyWithAnArrangementBehindIt() async throws {
        // The fixture accepts the first offer, so it is the one waiting here.
        let unanswered = try received(pickup: ["occupied": 0, "active": 0])
        row(unanswered, "offers")["status"] = "pending"
        unanswered["connections"] = NSMutableArray()

        let owner = model("owner")
        try await show(owner, unanswered)
        XCTAssertTrue(owner.owner)
        try answer(fixture: "coordination-offer-accepted")
        try answerRead(received())
        await owner.decide(try waiting(owner), .accept)
        XCTAssertEqual(owner.notice, "offers.accepted")
        let accepted = try XCTUnwrap(owner.mine?.offers.first)
        XCTAssertEqual(owner.mine?.agreement(accepted)?.counterpartDid, "did:plc:fictionalhelper")

        // An answer without an arrangement is not a success, whatever its HTTP status.
        let other = model("owner")
        try await show(other, unanswered)
        let empty = try fixture("coordination-offer-accepted")
        empty["connection"] = NSNull()
        try answer(empty)
        try answerRead(unanswered)
        await other.decide(try waiting(other), .accept)
        XCTAssertEqual(other.notice, "offers.unconfirmed")
    }

    func testALostDecisionRepeatsItsKey() async throws {
        let owner = model("owner")
        try await show(owner, received())
        let offer = try waiting(owner)
        drop()
        try answerRead(received())
        await owner.decide(offer, .accept)
        XCTAssertEqual(owner.notice, "offers.unconfirmed")
        try refuse(503, "UNAVAILABLE")
        try answerRead(received())
        await owner.decide(offer, .accept)
        // Declining instead is another decision with its own key.
        drop()
        try answerRead(received())
        await owner.decide(offer, .decline)
        let keys = changes().map(key)
        XCTAssertEqual(keys.count, 3)
        XCTAssertEqual(keys[0], keys[1])
        XCTAssertNotEqual(keys[0], keys[2])
    }

    func testStaleAndConcurrentDecisionsAreRefusedAndRefreshed() async throws {
        let cases: [(String, String, NSMutableDictionary)] = [
            ("noLongerWaiting", "offers.refusedStale", try received(second: ["status": "cancelled"])),
            ("expired", "offers.refusedExpired", try received(second: ["status": "expired"])),
            ("pickupFull", "offers.refusedFull", try received(pickup: ["occupied": 2, "active": 2])),
            ("alreadyHelping", "offers.refusedCommitted", try received()),
            ("notYours", "offers.refusedForbidden", try received()),
        ]
        for (name, text, now) in cases {
            let owner = model("owner")
            try await show(owner, received())
            let stale = try waiting(owner)
            try refuse(name)
            try answerRead(now)
            await owner.decide(stale, .accept)
            XCTAssertEqual(owner.notice, text, name)
            XCTAssertEqual(changes().count, 1, name)
            XCTAssertEqual(owner.mine?.pickup(uri)?.full, name == "pickupFull", name)
            // What another device settled cannot be decided again from the old screen.
            if owner.mine?.offers.contains(where: { $0.id == stale.id && $0.pending }) != true {
                await owner.decide(stale, .accept)
                XCTAssertEqual(StubServer.calls.count, 0, name)
            }
        }
    }

    func testNothingCanBeDecidedUntilTheListLoadsAgain() async throws {
        let owner = model("owner")
        try await show(owner, received())
        let offer = try waiting(owner)
        try refuse("noLongerWaiting")
        drop()
        await owner.decide(offer, .accept)
        XCTAssertEqual(owner.notice, "offers.refusedStale")
        XCTAssertEqual(owner.loadFailure, "member.offline")
        StubServer.calls = []
        await owner.decide(offer, .accept)
        await owner.setCapacity(3)
        await owner.closePickup()
        await owner.suggest()
        XCTAssertEqual(StubServer.calls.count, 0)
    }

    func testSetsPlacesNeverBelowWhatIsTakenAndClosesOnlyWithoutHelpers() async throws {
        let owner = model("owner")
        let unset: [String: Any] = ["occupied": 0, "active": 0, "configured": false, "helperCapacity": 1, "status": "open"]
        let free: [String: Any] = ["occupied": 0, "active": 0, "status": "open"]
        try await show(owner, received(pickup: unset))
        XCTAssertEqual(owner.mine?.pickup(uri)?.canClose, false)
        await owner.setCapacity(21)
        await owner.setCapacity(0)
        XCTAssertEqual(StubServer.calls.count, 0)
        try answer(fixture: "coordination-pickup-saved")
        try answerRead(received(pickup: free))
        await owner.setCapacity(2)
        let body = try XCTUnwrap(changes().first?.body)
        XCTAssertEqual(body as NSDictionary, ["action": "set-capacity", "helperCapacity": 2, "requestUri": uri])
        XCTAssertEqual(owner.notice, "offers.placesSaved")
        // Someone was accepted on another device in the meantime.
        try refuse("belowCommitments")
        try answerRead(received(pickup: ["occupied": 2, "active": 2]))
        await owner.setCapacity(1)
        XCTAssertEqual(owner.notice, "offers.refusedCapacity")
        XCTAssertEqual(owner.mine?.pickup(uri)?.places, 2...20)
        StubServer.calls = []
        await owner.closePickup()
        XCTAssertEqual(StubServer.calls.count, 0)

        try await show(owner, received(pickup: free))
        try refuse("activeHelpers")
        try answerRead(received())
        await owner.closePickup()
        XCTAssertEqual(owner.notice, "offers.refusedActive")

        try await show(owner, received(pickup: free))
        let closed = try fixture("coordination-pickup-saved")
        (closed["pickup"] as! NSMutableDictionary)["status"] = "resolved"
        try answer(closed)
        try answerRead(received(pickup: ["status": "resolved"]), post: ["status": "resolved"])
        await owner.closePickup()
        XCTAssertEqual(owner.notice, "offers.pickupClosed")
    }

    func testSuggestionsKeepTheServersReasonsAndNothingElse() async throws {
        let owner = model("owner")
        try await show(owner, received(pickup: ["status": "open"]))
        owner.languages = "es"
        owner.needs = "wheelchair-accessible"
        try answer(fixture: "coordination-suggestions")
        await owner.suggest()
        XCTAssertEqual(changes().first?.body["requiredLanguages"] as? [String], ["es"])
        let volunteer = try XCTUnwrap(owner.suggestions?.first { $0.kind == "volunteer" })
        XCTAssertEqual(volunteer.reasons, [
            SuggestionReason(kind: .category, value: "food"),
            SuggestionReason(kind: .availability, value: "within-24h"),
            SuggestionReason(kind: .distance, value: "1.4"), SuggestionReason(kind: .languages, value: "es"),
            SuggestionReason(kind: .needs, value: "wheelchair-accessible"), SuggestionReason(kind: .notVerified),
        ])
        let listing = try XCTUnwrap(owner.suggestions?.first(where: \.isResource))
        XCTAssertTrue(listing.ref.hasPrefix("at://"))
        XCTAssertFalse(listing.reasons.contains { $0.kind == .other })
        XCTAssertEqual(SuggestionReason("A later reason."), SuggestionReason(kind: .other, value: "A later reason."))
        XCTAssertEqual(SuggestionReason("Approximate distance is 12.0 km from the county area."),
                       SuggestionReason(kind: .distanceCounty, value: "12.0"))
        // An answer that scores or assigns people contradicts what the screen says.
        let assigning = try fixture("coordination-suggestions")
        (assigning["policy"] as! NSMutableDictionary)["automaticAssignment"] = true
        try answer(assigning)
        await owner.suggest()
        XCTAssertNil(owner.suggestions)
        XCTAssertEqual(owner.notice, "member.failed")
        try refuse("requestClosedToSuggestions")
        try answerRead(received())
        await owner.suggest()
        XCTAssertEqual(owner.notice, "offers.refusedClosed")
        StubServer.calls = []
        owner.languages = "x"
        await owner.suggest()
        XCTAssertEqual(owner.notice, "offers.searchInvalid")
        XCTAssertEqual(StubServer.calls.count, 0)
    }

    func testSaysBeforeSendingWhyAPostCannotBeAnswered() async throws {
        let cases: [([String: Any], PostClosed?)] = [
            ([:], nil),
            // Several people can help with a request, but something offered goes to one.
            (["status": "in-progress"], nil),
            (["status": "in-progress", "postType": "offer"], .ended),
            (["status": "resolved"], .ended),
            (["recordOrigin": "synthetic"], .demo),
            (["status": "future"], .unknown),
            (["postType": "future"], .unknown),
        ]
        for (change, closed) in cases {
            let helper = model("helper")
            try await show(helper, nothing(), post: change)
            let post = try XCTUnwrap(helper.post)
            XCTAssertEqual(post.closed, closed, "\(change)")
            if closed != nil {
                await helper.respond()
                XCTAssertEqual(StubServer.calls.count, 0, "\(change)")
            }
        }
        // A block hides the post without saying so.
        let helper = model("helper")
        try answer(nothing())
        try refuse("hiddenPost")
        await helper.reload()
        XCTAssertTrue(helper.gone)
        XCTAssertNil(helper.loadFailure)
        StubServer.calls = []
        await helper.respond()
        XCTAssertEqual(StubServer.calls.count, 0)
    }

    func testAnAcceptedOfferStandsOnlyWhileItsArrangementDoes() async throws {
        for (status, stands) in [("active", true), ("completed", true), ("cancelled", false), ("expired", false),
                                 ("future", false)] {
            let mine = try received()
            row(mine, "offers")["direction"] = "sent"
            row(mine, "connections")["status"] = status
            let helper = model("helper")
            try await show(helper, mine)
            XCTAssertEqual(helper.mine?.standing(uri)?.id == "00000000-0000-4000-8000-000000000001", stands, status)
        }
    }

    func testTheNoteIsCutWhereTheServerCounts() {
        let helper = model("helper")
        helper.edit(note: String(repeating: "x", count: 999) + "\u{1F600}")
        XCTAssertEqual(helper.note.utf16.count, 999)
    }
}
