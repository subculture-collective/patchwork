import XCTest
@testable import PatchworkCore

private let geographyDirectory = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    .appendingPathComponent("../../../packages/at-lexicons/src")

/// A member's own directory listings, against the answers and requests shared with the server's test of them.
@MainActor
final class OwnListingsTests: XCTestCase {
    private let uri = "at://did:plc:alice/app.patchwork.directory.resource/fictional-pantry"
    /// What the server answers next, in order. Nil loses that answer, as does an empty list.
    private var answers: [(Int, String)?] = []
    /// Runs while the next request is still unanswered.
    private var during: (() async -> Void)?
    private var time = "2026-07-10T12:00:00.000Z"

    override func setUp() async throws {
        StubServer.calls = []
        StubServer.answer = { _ in try await self.answer() }
    }

    private func answer() async throws -> (Int, String) {
        let hook = during
        during = nil
        await hook?()
        guard !answers.isEmpty, let next = answers.removeFirst() else { throw URLError(.notConnectedToInternet) }
        return next
    }

    private func form(_ task: OwnTask, postalCode: String = "", county: String = "") -> OwnListingModel {
        let member = Member(did: "did:plc:alice",
                            api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}))
        return OwnListingModel(member: member, task: task, postalCode: postalCode, county: county,
                               places: { try? PublicGeography(directory: geographyDirectory) },
                               now: { self.time })
    }

    /// What a member types for the listing in the fixtures.
    private var typed: OwnDraft {
        OwnListingForm.blank.merging([
            .name: "  Fictional Corner Pantry ", .area: "Fictional North Side",
            .website: "https://pantry.example.org", .phone: "312-555-0100",
            .latitude: "41.9", .longitude: "-87,64", .precision: "2",
            .hours: "Saturdays 9 to 12", .eligibility: "No documents needed",
        ]) { $1 }
    }

    private func type(_ draft: OwnDraft, into model: OwnListingModel) {
        for field in OwnField.allCases { model.change(field, draft[field] ?? "") }
    }

    private func filled() -> OwnListingModel {
        let model = form(.add)
        type(typed, into: model)
        return model
    }

    private func json(_ text: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
    }

    private func fixture(_ name: String) throws -> [String: Any] { try json(try StubServer.fixture(name)) }

    private func request(_ name: String) throws -> NSDictionary {
        try XCTUnwrap(try fixture("own-listing-requests")[name] as? [String: Any]) as NSDictionary
    }

    private func ok(_ name: String, status: Int = 200) throws -> (Int, String) {
        (status, try StubServer.fixture(name))
    }

    private func refusal(_ name: String) throws -> (Int, String) {
        let refusal = try XCTUnwrap(try fixture("own-listing-refusals")[name] as? [String: Any])
        let code = try XCTUnwrap(refusal["code"] as? String)
        return (try XCTUnwrap(refusal["status"] as? Int), #"{"error":{"code":"\#(code)","message":"Fixture"}}"#)
    }

    /// The stored listing with another version, and other text in the given fields.
    private func stored(cid: String = "bafy-listing", _ changes: [String: Any] = [:]) throws -> (Int, String) {
        var listing = try fixture("own-listing")
        let record = try XCTUnwrap(listing["record"] as? [String: Any])
        listing["cid"] = cid
        listing["record"] = record.merging(changes) { $1 }
        return (200, String(decoding: try JSONSerialization.data(withJSONObject: listing), as: UTF8.self))
    }

    private func storedDraft() throws -> OwnDraft {
        let listing = try JSONDecoder().decode(OwnListing.self, from: Data(try StubServer.fixture("own-listing").utf8))
        return try XCTUnwrap(listing.draft)
    }

    private func methods() -> [String] { StubServer.calls.map(\.method) }

    private func keys() -> [String] { StubServer.calls.compactMap { $0.headers["Idempotency-Key"] } }

    // The form's rules.

    func testANewFormHasTheWebsChoicesAndNoPosition() {
        let blank = OwnListingForm.blank
        XCTAssertEqual(blank[.category], "food-bank")
        XCTAssertEqual(blank[.status], "open")
        XCTAssertEqual(blank[.precision], "1")
        XCTAssertEqual(blank[.latitude], "")
        XCTAssertEqual(blank[.longitude], "")
        XCTAssertEqual(OwnListingForm.problems(blank), [
            .name: .missing, .area: .missing, .website: .noContact, .phone: .noContact,
            .latitude: .missing, .longitude: .missing,
        ])
    }

    func testSaysWhichFieldTheServerWouldRefuse() {
        func problems(_ field: OwnField, _ value: String) -> [OwnField: OwnProblem] {
            var draft = typed
            draft[field] = value
            return OwnListingForm.problems(draft)
        }
        XCTAssertEqual(OwnListingForm.problems(typed), [:])
        XCTAssertEqual(problems(.website, ""), [:])
        XCTAssertEqual(problems(.phone, " "), [:])
        XCTAssertEqual(problems(.website, "pantry.example.org"), [.website: .notALink])
        XCTAssertEqual(problems(.website, "ftp://example.org"), [.website: .notALink])
        XCTAssertEqual(problems(.phone, "911"), [.phone: .phoneLength])
        XCTAssertEqual(problems(.phone, String(repeating: "5", count: 33)), [.phone: .phoneLength])
        XCTAssertEqual(problems(.name, String(repeating: "n", count: 121)), [.name: .tooLong])
        XCTAssertEqual(problems(.hours, String(repeating: "h", count: 201)), [.hours: .tooLong])
        XCTAssertEqual(problems(.eligibility, String(repeating: "e", count: 501)), [.eligibility: .tooLong])
        XCTAssertEqual(problems(.latitude, "91"), [.latitude: .latitude])
        XCTAssertEqual(problems(.longitude, "west"), [.longitude: .longitude])
        XCTAssertEqual(problems(.precision, "0.5"), [.precision: .precision])
        XCTAssertEqual(problems(.precision, "51"), [.precision: .precision])
        XCTAssertEqual(problems(.precision, ""), [.precision: .missing])
    }

    func testAPositionIsNeverMoreExactThanAboutOneKilometre() throws {
        var draft = typed
        (draft[.latitude], draft[.longitude]) = ("41.878113", "-87.629799")
        let record = try XCTUnwrap(OwnRecord(draft, at: time, over: nil))
        XCTAssertEqual(record.location.latitude, 41.88)
        XCTAssertEqual(record.location.longitude, -87.63)
        // One published with more decimals, by another app, is shown and saved rounded.
        let exact = try stored(["location": ["latitude": 41.878113, "longitude": -87.629799, "precisionKm": 1]])
        let listing = try JSONDecoder().decode(OwnListing.self, from: Data(exact.1.utf8))
        XCTAssertEqual(listing.draft?[.latitude], "41.88")
        XCTAssertEqual(listing.draft?[.longitude], "-87.63")
        XCTAssertEqual(OwnListingForm.text(-0.0), "0")
        XCTAssertEqual(OwnListingForm.text(2), "2")
    }

    func testARecordThisVersionDoesNotKnowIsNotPutIntoAForm() throws {
        for change in [["category": "tool-library"], ["operationalStatus": "seasonal"]] {
            let listing = try JSONDecoder().decode(OwnListing.self, from: Data(try stored(change).1.utf8))
            XCTAssertNil(listing.draft, "\(change)")
        }
    }

    func testOnlyARecordInTheAccountIsItsOwn() {
        XCTAssertTrue(OwnListingsAPI.owns(uri, by: "did:plc:alice"))
        XCTAssertFalse(OwnListingsAPI.owns(uri, by: "did:plc:bob"))
        XCTAssertFalse(OwnListingsAPI.owns(uri, by: "did:plc:alic"))
        XCTAssertFalse(OwnListingsAPI.owns(uri, by: ""))
        XCTAssertFalse(OwnListingsAPI.owns("at://did:plc:alice/app.patchwork.aid.post/fictional", by: "did:plc:alice"))
    }

    // Publishing.

    func testPublishesTheSharedRecordOnceAndSaysTheDirectoryHasToPickItUp() async throws {
        let model = filled()
        answers = [try ok("own-listing-published", status: 201)]
        await model.submit()
        let sent = try XCTUnwrap(StubServer.calls.first)
        XCTAssertEqual(sent.method, "POST")
        XCTAssertEqual(sent.path, "/api/at/directory-resources")
        XCTAssertEqual(sent.headers["Authorization"], "Bearer session")
        XCTAssertEqual(sent.body as NSDictionary, try request("publish"))
        XCTAssertEqual(keys().count, 1)
        XCTAssertEqual(model.done, .published)
        XCTAssertFalse(model.dirty)
        await model.submit()
        XCTAssertEqual(StubServer.calls.count, 1)
    }

    func testASecondPressWhileSendingSendsNothingAndChangesNothing() async throws {
        let model = filled()
        answers = [try ok("own-listing-published", status: 201)]
        during = {
            XCTAssertTrue(model.sending)
            await model.submit()
            model.change(.name, "Changed while sending")
        }
        await model.submit()
        XCTAssertEqual(StubServer.calls.count, 1)
        XCTAssertEqual(model.draft, typed)
        XCTAssertEqual(model.done, .published)
    }

    func testARetryAfterALostAnswerIsTheSameRequest() async throws {
        let model = filled()
        await model.submit()
        XCTAssertNil(model.done)
        XCTAssertTrue(model.unconfirmed)
        XCTAssertEqual(model.notice, "member.offline")
        XCTAssertEqual(model.draft, typed)
        time = "2026-07-10T12:01:00.000Z"
        answers = [try ok("own-listing-published", status: 201)]
        await model.submit()
        XCTAssertEqual(StubServer.calls.count, 2)
        XCTAssertEqual(keys()[0], keys()[1])
        XCTAssertEqual(StubServer.calls[0].body as NSDictionary, StubServer.calls[1].body as NSDictionary)
        XCTAssertEqual(model.done, .published)
    }

    func testAChangeAfterALostAnswerThatHadPublishedSaysItWasNotSent() async throws {
        let model = filled()
        await model.submit()
        model.change(.name, "Fictional Corner Pantry again")
        answers = [try refusal("earlierTryPublished")]
        await model.submit()
        XCTAssertTrue(model.stuck)
        XCTAssertEqual(model.notice, "ownListings.alreadyPublished")
        model.change(.name, "Fictional Corner Pantry a third time")
        XCTAssertEqual(model.notice, "ownListings.alreadyPublished")
        await model.submit()
        XCTAssertEqual(StubServer.calls.count, 2)
        // The text is still the person's until they say otherwise.
        XCTAssertTrue(model.dirty)
    }

    func testARefusalSaysWhyAndKeepsTheText() async throws {
        let model = filled()
        let texts = [
            "privateDetails": "ownListings.refusedPrivate", "emergency": "ownListings.refusedEmergency",
            "outsideUnitedStates": "ownListings.refusedOutsideUs",
            "safetyUnavailable": "ownListings.refusedSafetyDown", "invalid": "ownListings.refusedInvalid",
            "notTheOwner": "ownListings.notAllowed",
        ]
        for (name, text) in texts {
            answers = [try refusal(name)]
            await model.submit()
            XCTAssertEqual(model.notice, text, name)
            XCTAssertFalse(model.unconfirmed, name)
            XCTAssertFalse(model.stuck, name)
            XCTAssertNil(model.done, name)
            XCTAssertEqual(model.draft, typed, name)
        }
        answers = [try refusal("accountServerUnavailable")]
        await model.submit()
        XCTAssertEqual(model.notice, "ownListings.serverDown")
        XCTAssertTrue(model.unconfirmed)
    }

    /// The server names a listing after its key and keeps a held one hidden, so corrected text needs another key.
    func testCorrectedTextIsNotPublishedAtTheAddressThatWasHeld() async throws {
        let model = filled()
        answers = [try refusal("privateDetails")]
        await model.submit()
        model.change(.eligibility, "Walk in")
        answers = [try ok("own-listing-published", status: 201)]
        await model.submit()
        XCTAssertNotEqual(keys()[0], keys()[1])
        XCTAssertEqual(model.done, .published)
    }

    func testALostAnswerKeepsTheKeyUntilTheSafetyCheckRefuses() async throws {
        let model = filled()
        await model.submit()
        answers = [try refusal("safetyUnavailable")]
        await model.submit()
        // Nothing says what became of the first try.
        XCTAssertTrue(model.unconfirmed)
        answers = [try refusal("privateDetails")]
        await model.submit()
        // The server would have repeated the first answer if that try had published.
        XCTAssertFalse(model.unconfirmed)
        answers = [try ok("own-listing-published", status: 201)]
        await model.submit()
        XCTAssertEqual(Set(keys().prefix(3)).count, 1)
        XCTAssertNotEqual(keys()[0], keys()[3])
    }

    func testNothingIsSentWhileAFieldIsWrong() async {
        let model = form(.add)
        XCTAssertEqual(model.problems, [:])
        await model.submit()
        XCTAssertEqual(model.notice, "ownListings.check")
        XCTAssertEqual(model.problems[.name], .missing)
        XCTAssertTrue(StubServer.calls.isEmpty)
    }

    func testASearchedAreaGivesAPositionToStartFromAndNothingElseDoes() async throws {
        let none = form(.add)
        await none.load()
        XCTAssertEqual(none.draft[.latitude], "")
        XCTAssertFalse(none.fromSearch)

        let geography = try PublicGeography(directory: geographyDirectory)
        let zip = form(.add, postalCode: "60601")
        await zip.load()
        let area = try XCTUnwrap(geography.postalPoint("60601"))
        XCTAssertTrue(zip.fromSearch)
        XCTAssertEqual(zip.draft[.latitude], OwnListingForm.text(OwnListingForm.approximate(area.latitude)))
        XCTAssertEqual(zip.draft[.longitude], OwnListingForm.text(OwnListingForm.approximate(area.longitude)))
        // Nothing has been typed, so there is nothing to ask about.
        XCTAssertFalse(zip.dirty)

        let county = form(.add, county: "17031")
        await county.load()
        XCTAssertTrue(county.fromSearch)
        XCTAssertFalse(county.dirty)
    }

    // Changing.

    func testSavesTheSharedRequestOverTheVersionThatWasRead() async throws {
        let model = form(.edit(uri))
        answers = [try ok("own-listing")]
        await model.load()
        XCTAssertEqual(StubServer.calls.first?.path.hasPrefix("/api/at/directory-resources?uri="), true)
        XCTAssertEqual(model.draft, try storedDraft())
        XCTAssertFalse(model.dirty)
        model.change(.name, "Fictional Corner Pantry and Library")
        time = "2026-07-11T09:00:00.000Z"
        answers = [try ok("own-listing-saved")]
        await model.submit()
        let sent = try XCTUnwrap(StubServer.calls.last)
        XCTAssertEqual(sent.method, "PUT")
        XCTAssertEqual(sent.body as NSDictionary, try request("save"))
        XCTAssertEqual(model.done, .saved)
    }

    func testAListingChangedElsewhereKeepsTheTextAndShowsWhatIsPublished() async throws {
        let model = form(.edit(uri))
        answers = [try ok("own-listing")]
        await model.load()
        model.change(.name, "Fictional Library Pantry")
        answers = [try refusal("changedElsewhere"),
                   try stored(cid: "bafy-elsewhere",
                              ["name": "Fictional Other Pantry", "openHours": "Sundays 1 to 3"])]
        await model.submit()
        XCTAssertNil(model.done)
        XCTAssertEqual(model.notice, "ownListings.conflict")
        // Their field stays, beside the published one. A field they left alone takes what is published.
        XCTAssertEqual(model.draft[.name], "Fictional Library Pantry")
        XCTAssertEqual(model.published?[.name], "Fictional Other Pantry")
        XCTAssertEqual(model.draft[.hours], "Sundays 1 to 3")
        answers = [try ok("own-listing-saved")]
        await model.submit()
        XCTAssertEqual(methods(), ["GET", "PUT", "GET", "PUT"])
        XCTAssertEqual(StubServer.calls[3].body["expectedCid"] as? String, "bafy-elsewhere")
        XCTAssertNotEqual(keys()[0], keys()[1])
        XCTAssertEqual(model.done, .saved)
    }

    func testASaveWhoseAnswerWasLostIsNotAConflictWhenItWentThrough() async throws {
        let model = form(.edit(uri))
        answers = [try ok("own-listing")]
        await model.load()
        model.change(.name, "Fictional Library Pantry")
        await model.submit()
        XCTAssertTrue(model.unconfirmed)
        answers = [try refusal("changedElsewhere"),
                   try stored(cid: "bafy-elsewhere", ["name": "Fictional Library Pantry"])]
        await model.submit()
        XCTAssertEqual(model.done, .saved)
    }

    func testAListingThatCannotBeReadCanBeTriedAgain() async throws {
        let model = form(.edit(uri))
        await model.load()
        XCTAssertEqual(model.loadFailure, "member.offline")
        await model.submit()
        answers = [try ok("own-listing")]
        await model.load()
        XCTAssertNil(model.loadFailure)
        XCTAssertEqual(model.draft, try storedDraft())
        XCTAssertEqual(methods(), ["GET", "GET"])
    }

    func testAListingThatIsGoneOrUnknownSaysSo() async throws {
        let gone = form(.edit(uri))
        answers = [try refusal("gone")]
        await gone.load()
        XCTAssertEqual(gone.loadFailure, "ownListings.gone")

        let unknown = form(.edit(uri))
        answers = [try stored(["category": "tool-library"])]
        await unknown.load()
        XCTAssertNil(unknown.current)
        XCTAssertTrue(unknown.stuck)
        XCTAssertEqual(unknown.notice, "ownListings.unknown")
    }

    func testAnotherRecordThanTheOneAskedForIsNotShown() async throws {
        let model = form(.edit("at://did:plc:alice/app.patchwork.directory.resource/another"))
        answers = [try ok("own-listing")]
        await model.load()
        XCTAssertNil(model.current)
        XCTAssertEqual(model.loadFailure, "ownListings.loadFailed")
    }

    // Deleting.

    func testDeletesOnlyWhenConfirmedAndNamesTheVersion() async throws {
        let model = form(.delete(uri))
        await model.load()
        XCTAssertTrue(StubServer.calls.isEmpty)
        answers = [try ok("own-listing"), (204, "")]
        await model.confirmDelete()
        XCTAssertEqual(methods(), ["GET", "DELETE"])
        XCTAssertEqual(StubServer.calls[1].body as NSDictionary, try request("remove"))
        XCTAssertEqual(keys().count, 1)
        XCTAssertEqual(model.done, .deleted)
    }

    func testADeleteWhoseAnswerWasLostIsFoundToBeDone() async throws {
        let model = form(.delete(uri))
        answers = [try ok("own-listing"), nil]
        await model.confirmDelete()
        XCTAssertTrue(model.unconfirmed)
        XCTAssertNil(model.done)
        answers = [try refusal("gone")]
        await model.confirmDelete()
        XCTAssertEqual(model.done, .deleted)
    }

    func testAListingThatChangedJustNowIsNotDeletedUnasked() async throws {
        let model = form(.delete(uri))
        answers = [try ok("own-listing"), try refusal("changedElsewhere")]
        await model.confirmDelete()
        XCTAssertNil(model.done)
        XCTAssertFalse(model.unconfirmed)
        XCTAssertEqual(model.notice, "ownListings.deleteChanged")
        XCTAssertEqual(methods(), ["GET", "DELETE"])
    }
}
