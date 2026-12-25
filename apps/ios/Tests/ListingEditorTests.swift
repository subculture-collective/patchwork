import XCTest
@testable import PatchworkCore

/// Editing a listing against the shared fixtures.
@MainActor
final class ListingEditorTests: XCTestCase {
    private let uri = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
    private let newHours = "Wednesdays, 11 to 3 (fictional)."
    /// What the public read answers. Nil fails as offline.
    private var listing: String?
    /// What a save is answered. Nil loses the answer.
    private var saved: (Int, String)?
    /// What the listing says once a save was answered with 200.
    private var afterSave: String?

    override func setUp() async throws {
        StubServer.calls = []
        listing = try StubServer.fixture("listing-detail")
        saved = (200, try StubServer.fixture("listing-edit-saved"))
        afterSave = nil
        StubServer.answer = { try await self.answer($0) }
    }

    private func answer(_ call: StubServer.Call) throws -> (Int, String) {
        if call.method == "GET", call.path.hasPrefix("/api/query/directory-resource?"), let listing {
            return (200, listing)
        }
        if call.method == "PUT", call.path == "/api/organizations/public-resource", let saved {
            if saved.0 == 200, let afterSave { listing = afterSave }
            return saved
        }
        throw URLError(.notConnectedToInternet)
    }

    /// The listing with other hours, changed at another time.
    private func published(hours: String, at stamp: String = "2026-11-17T09:00:00.000Z") throws -> String {
        try StubServer.fixture("listing-detail")
            .replacingOccurrences(of: "Tuesdays, 10 to 2 (fictional).", with: hours)
            .replacingOccurrences(of: "2026-11-16T12:00:00.000Z", with: stamp)
    }

    private func opened() async -> ListingEditorModel {
        let member = Member(did: "did:plc:fictionalowner",
                            api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}))
        let model = ListingEditorModel(member: member, uri: uri)
        await model.load()
        return model
    }

    private func saves() -> [StubServer.Call] { StubServer.calls.filter { $0.method == "PUT" } }

    private func keys() -> [String] { saves().compactMap { $0.headers["Idempotency-Key"] } }

    func testTheRulesAreTheServers() {
        for (field, limit) in [(ListingField.name, 120), (.hours, 200), (.requirements, 500), (.phone, 32)] {
            XCTAssertNil(field.problem(" \(String(repeating: "a", count: limit)) "))
            XCTAssertEqual(field.problem(String(repeating: "a", count: limit + 1)), .tooLong)
        }
        XCTAssertEqual(ListingField.name.problem(" \u{FEFF} "), .missing)
        XCTAssertNil(ListingField.phone.problem(""))
        XCTAssertEqual(ListingField.website.problem(""), .missing)
        XCTAssertNil(ListingField.website.problem("https://resources.example.test/info"))
        for wrong in ["resources.example.test", "ftp://resources.example.test", "https://", "https://a b"] {
            XCTAssertEqual(ListingField.website.problem(wrong), .notALink, wrong)
        }
    }

    func testSendsTheSharedRequestWithoutServiceDetailsAndShowsWhatIsPublished() async throws {
        afterSave = try published(hours: newHours)
        let model = await opened()
        XCTAssertNil(StubServer.calls.first?.headers["Authorization"])
        XCTAssertFalse(model.canSave)
        model.edit(.hours, "  \(newHours) ")
        await model.save()

        let sent = try XCTUnwrap(saves().first)
        let expected = try JSONSerialization.jsonObject(
            with: Data(try StubServer.fixture("listing-edit-request").utf8))
        // Equal as a whole, so there is no service key that could replace or drop the services.
        XCTAssertEqual(sent.body as NSDictionary, expected as? NSDictionary)
        XCTAssertEqual(sent.headers["Authorization"], "Bearer session")
        XCTAssertEqual(model.notice, "listingEditor.updated")
        XCTAssertEqual(model.draft[.hours], newHours)
        XCTAssertFalse(model.dirty)
        XCTAssertTrue(model.stale)
    }

    func testSaysSoWhenWhatIsPublishedDiffersFromWhatWasSent() async throws {
        afterSave = try published(hours: "Mondays only (fictional).")
        let model = await opened()
        model.edit(.hours, newHours)
        await model.save()
        XCTAssertEqual(model.notice, "listingEditor.updatedDiffers")
        XCTAssertEqual(model.draft[.hours], "Mondays only (fictional).")
    }

    func testALostAnswerRepeatsTheKeyAndDoesNotClaimSuccess() async throws {
        saved = nil
        let model = await opened()
        model.edit(.hours, newHours)
        await model.save()
        XCTAssertEqual(model.notice, "listingEditor.unconfirmed")
        XCTAssertEqual(model.draft[.hours], newHours)
        XCTAssertFalse(model.stale)

        saved = (200, try StubServer.fixture("listing-edit-saved"))
        afterSave = try published(hours: newHours)
        await model.save()
        XCTAssertEqual(keys().count, 2)
        XCTAssertEqual(Set(keys()).count, 1)
        XCTAssertEqual(saves().first?.body as NSDictionary?, saves().last?.body as NSDictionary?)
        XCTAssertEqual(model.notice, "listingEditor.updated")
    }

    func testAListingChangedElsewhereKeepsTheTextAndIsNotOverwritten() async throws {
        let model = await opened()
        model.edit(.phone, "+1-202-555-0199")
        listing = try published(hours: "Mondays only (fictional).")
        saved = try refusal("editChanged")
        await model.save()

        XCTAssertTrue(model.conflict)
        XCTAssertEqual(model.draft[.phone], "+1-202-555-0199")
        XCTAssertEqual(model.published?.details[.hours], "Mondays only (fictional).")
        XCTAssertTrue(model.reloadLosesText)
        XCTAssertFalse(model.canSave)
        await model.save()
        XCTAssertEqual(saves().count, 1)

        model.keepChanges()
        XCTAssertFalse(model.conflict)
        XCTAssertEqual(model.draft[.phone], "+1-202-555-0199")
        // The other person's change is not undone.
        XCTAssertEqual(model.draft[.hours], "Mondays only (fictional).")
        XCTAssertEqual(saves().count, 1)

        saved = (200, try StubServer.fixture("listing-edit-saved"))
        await model.save()
        XCTAssertEqual(saves().last?.body["expectedUpdatedAt"] as? String, "2026-11-17T09:00:00.000Z")
        XCTAssertEqual(Set(keys()).count, 2)
    }

    func testComparesLaterWhenThePublishedListingCannotBeReadAndCanTakeIt() async throws {
        let model = await opened()
        model.edit(.hours, newHours)
        listing = nil
        saved = try refusal("editChanged")
        await model.save()
        XCTAssertTrue(model.conflict)
        XCTAssertNil(model.published)
        XCTAssertEqual(model.draft[.hours], newHours)

        listing = try published(hours: "Mondays only (fictional).")
        await model.compare()
        model.takePublished()
        XCTAssertEqual(model.draft[.hours], "Mondays only (fictional).")
        XCTAssertFalse(model.dirty)
    }

    func testARefusalSaysWhyAndKeepsTheText() async throws {
        let model = await opened()
        model.edit(.hours, newHours)
        for (name, notice) in [("editNotClaimed", "listingEditor.claimRequired"),
                               ("editByMember", "listingEditor.managerRequired"),
                               ("editUnverified", "listingEditor.verificationRequired"),
                               ("editGone", "listingEditor.gone")] {
            saved = try refusal(name)
            await model.save()
            XCTAssertEqual(model.notice, notice, name)
            XCTAssertEqual(model.draft[.hours], newHours)
            XCTAssertTrue(model.stale)
        }
    }

    func testAListingThatCannotBeReadCanBeAskedForAgain() async throws {
        listing = nil
        let model = await opened()
        XCTAssertEqual(model.loadFailure, "member.offline")
        XCTAssertNil(model.original)
        listing = try StubServer.fixture("listing-detail")
        await model.load()
        XCTAssertNil(model.loadFailure)
        XCTAssertEqual(model.draft[.name], "Fictional Community Kitchen")
    }

    func testOnlyAnApprovedClaimOfAnOwnerOrAdminOffersEditing() async throws {
        let list = try StubServer.fixture("resource-claim-list")
        StubServer.answer = { _ in (200, list) }
        let api = StewardshipAPI(api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}))
        let claims = try await api.claims(of: "did:plc:fictionalowner")
        XCTAssertEqual(claims.filter(\.mayEdit).map(\.status), ["approved"])
        StubServer.answer = { _ in (200, list.replacingOccurrences(of: #""can_edit": true"#, with: #""can_edit": false"#)) }
        let stewards = try await api.claims(of: "did:plc:fictionalowner")
        XCTAssertTrue(stewards.filter(\.mayEdit).isEmpty)
    }

    private func refusal(_ name: String) throws -> (Int, String) {
        struct Refusal: Decodable { let status: Int; let code: String }
        let all = try JSONDecoder().decode([String: Refusal].self,
            from: Data(try StubServer.fixture("listing-edit-refusals").utf8))
        let found = try XCTUnwrap(all[name])
        return (found.status, #"{"error":{"code":"\#(found.code)","message":"Fictional"}}"#)
    }
}
