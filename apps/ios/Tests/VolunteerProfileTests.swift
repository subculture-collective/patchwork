import Foundation
import XCTest
@testable import PatchworkCore

@MainActor
final class VolunteerProfileTests: XCTestCase {
    private let did = "did:example:mobile-fixture"
    private let geography = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        .appendingPathComponent("../../../packages/at-lexicons/src").standardizedFileURL
    /// The server's copy of the person's profile, or nil when there is none.
    private var profile: [String: Any]?
    /// What the next change is answered with instead of being applied.
    private var refusal: (status: Int, body: String)?
    private var offline = false

    override func setUp() async throws {
        StubServer.calls = []
        profile = try object("volunteer-profile")
        refusal = nil
        offline = false
        StubServer.answer = { [unowned self] call in try await answer(call) }
    }

    private func object(_ name: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(StubServer.fixture(name).utf8)) as? [String: Any])
    }

    private func answer(_ call: StubServer.Call) async throws -> (Int, String) {
        if call.method != "GET" {
            if offline { throw URLError(.notConnectedToInternet) }
            if let refusal { return refusal }
            if call.method == "DELETE" { return (204, "") }
            return (200, try text(profile ?? object("volunteer-profile")))
        }
        if call.path.hasPrefix("/api/query/volunteers?page=1&") {
            return (200, try text(["results": [["uri": "at://other", "authorDid": "did:example:other"]],
                                   "hasNextPage": true]))
        }
        if call.path.hasPrefix("/api/query/volunteers?") {
            let own = profile.map { [["uri": $0["uri"] as? String ?? "", "authorDid": did]] } ?? []
            return (200, try text(["results": own, "hasNextPage": false]))
        }
        guard let profile else { return (404, #"{"error":{"code":"NOT_FOUND","message":""}}"#) }
        return (200, try text(profile))
    }

    private func text(_ object: [String: Any]) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)
    }

    private func loaded() async -> VolunteerProfileModel {
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: {})
        let model = VolunteerProfileModel(api: api, did: did, geography: geography)
        await model.load()
        return model
    }

    private var changes: [StubServer.Call] { StubServer.calls.filter { $0.method != "GET" } }

    private func edit(_ model: VolunteerProfileModel, _ change: (inout VolunteerForm) -> Void) throws {
        var form = try XCTUnwrap(model.form)
        change(&form)
        model.edit(form)
    }

    /// Changes a field of the server's copy, as another device would.
    private func changeElsewhere(_ values: [String: Any]) {
        var record = profile?["record"] as? [String: Any] ?? [:]
        record.merge(values) { $1 }
        profile?["record"] = record
        profile?["cid"] = "bafy-fictional-profile-2"
    }

    func testTheOwnProfileIsFoundOnALaterPageAndSavedAsTheSharedRequest() async throws {
        let model = await loaded()
        XCTAssertTrue(model.published)
        XCTAssertFalse(model.unsaved)
        XCTAssertEqual(model.form?.skills, "route planning, meal delivery")
        XCTAssertEqual(model.form?.area.precision, "28")
        try edit(model) { $0.availability = "immediate" }
        XCTAssertTrue(model.unsaved)
        await model.save()

        let sent = try XCTUnwrap(changes.first)
        XCTAssertEqual(sent.method, "PUT")
        // Nothing but the accepted fields, with no role, verification or trust value.
        XCTAssertEqual(sent.body as NSDictionary, try object("volunteer-profile-save") as NSDictionary)
        XCTAssertEqual(model.notice, "profile.updated")
    }

    func testAProfileWithoutItsPrivatePartIsRefused() async throws {
        profile?["privateProfile"] = nil
        let model = await loaded()
        XCTAssertNil(model.form)
        XCTAssertEqual(model.failure, "INVALID_RESPONSE")
    }

    func testValuesFromANewerServerAreKept() async throws {
        changeElsewhere(["availability": "someday", "capabilities": ["drone-delivery"]])
        let model = await loaded()
        try edit(model) { $0.displayName = "Another Fictional Name" }
        await model.save()
        let record = try XCTUnwrap(changes.first?.body["profile"] as? [String: Any])
        XCTAssertEqual(record["availability"] as? String, "someday")
        XCTAssertEqual(record["capabilities"] as? [String], ["drone-delivery"])
    }

    func testWhatTheServerWouldRefuseIsNotSent() async throws {
        profile = nil
        let model = await loaded()
        XCTAssertFalse(model.published)
        try edit(model) {
            $0.languages = "english please"
            $0.contactEmail = "not an address"
            $0.area.noPermanentAddress = true
        }
        await model.save()
        XCTAssertEqual(model.problems, [.name, .capabilities, .languages, .email, .area])
        XCTAssertEqual(changes.count, 0)

        // No permanent address is an answer like any other, and empty lists and texts are left out.
        try edit(model) {
            $0.displayName = "  Fictional Helper  "
            $0.capabilities = ["transport"]
            $0.languages = " "
            $0.contactEmail = ""
            $0.area.label = "Cook County, Illinois"
        }
        await model.save()
        let sent = try XCTUnwrap(changes.first)
        XCTAssertEqual(sent.method, "POST")
        XCTAssertNil(sent.body["uri"])
        let record = try XCTUnwrap(sent.body["profile"] as? [String: Any])
        XCTAssertEqual(record["displayName"] as? String, "Fictional Helper")
        XCTAssertEqual(Set(record.keys),
                       ["displayName", "capabilities", "availability", "contactPreference", "serviceArea"])
        XCTAssertEqual(record["serviceArea"] as? NSDictionary,
                       ["areaLabel": "Cook County, Illinois", "noPermanentAddress": true])
        let hidden = try XCTUnwrap(sent.body["privateProfile"] as? [String: Any])
        XCTAssertTrue(hidden["contactEmail"] is NSNull)
        XCTAssertTrue(hidden["contactPhone"] is NSNull)
    }

    func testAZIPGivesOnlyAPublicCountyPoint() async throws {
        let model = await loaded()
        model.areaSearch = "00000"
        await model.useArea()
        XCTAssertTrue(model.areaUnknown)
        model.areaSearch = "60601"
        XCTAssertFalse(model.areaUnknown)
        await model.useArea()
        XCTAssertEqual(model.form?.area.label, "Cook County, Illinois")
        XCTAssertEqual(model.form?.area.point, VolunteerForm.Area.Point(latitude: 41.88483, longitude: -87.62348))
        XCTAssertEqual(model.form?.area.precision, "1")
        XCTAssertEqual(model.areaSearch, "")
    }

    func testAStaleSaveKeepsWhatWasTypedAndShowsWhatChanged() async throws {
        let model = await loaded()
        try edit(model) { $0.bio = "Typed on this phone." }
        refusal = (400, try StubServer.fixture("volunteer-profile-conflict"))
        changeElsewhere(["displayName": "Renamed Elsewhere", "availability": "unavailable"])
        await model.save()

        XCTAssertTrue(model.conflicted)
        XCTAssertEqual(model.form?.bio, "Typed on this phone.")
        XCTAssertEqual(model.changed, [.name, .availability])
        XCTAssertEqual(model.serverForm?.displayName, "Renamed Elsewhere")
        XCTAssertFalse(model.edited(.name))
        // Nothing more is sent until the person decides.
        await model.save()
        XCTAssertEqual(changes.count, 1)

        model.keepMine()
        XCTAssertFalse(model.conflicted)
        XCTAssertEqual(model.form?.displayName, "Renamed Elsewhere")
        XCTAssertEqual(model.form?.bio, "Typed on this phone.")
        XCTAssertEqual(changes.count, 1)
        refusal = nil
        await model.save()
        XCTAssertEqual(changes[1].body["expectedCid"] as? String, "bafy-fictional-profile-2")
        let record = try XCTUnwrap(changes[1].body["profile"] as? [String: Any])
        XCTAssertEqual(record["availability"] as? String, "unavailable")
        XCTAssertEqual(record["bio"] as? String, "Typed on this phone.")
        XCTAssertNotEqual(changes[0].headers["Idempotency-Key"], changes[1].headers["Idempotency-Key"])
    }

    func testTheSavedVersionCanReplaceWhatWasTyped() async throws {
        let model = await loaded()
        try edit(model) { $0.displayName = "Mine" }
        refusal = (400, try StubServer.fixture("volunteer-profile-conflict"))
        changeElsewhere(["displayName": "Theirs"])
        await model.save()
        XCTAssertTrue(model.edited(.name))
        model.useTheirs()
        XCTAssertEqual(model.form?.displayName, "Theirs")
        XCTAssertFalse(model.unsaved)
    }

    func testAProfileDeletedElsewhereCanBePublishedAgain() async throws {
        let model = await loaded()
        try edit(model) { $0.bio = "Still here." }
        refusal = (404, #"{"error":{"code":"NOT_FOUND","message":""}}"#)
        profile = nil
        await model.save()
        XCTAssertEqual(model.notice, "profile.removed")
        XCTAssertFalse(model.published)
        XCTAssertEqual(model.form?.bio, "Still here.")
    }

    func testAProfilePublishedElsewhereIsNotPublishedTwice() async throws {
        profile = nil
        let model = await loaded()
        try edit(model) {
            $0.displayName = "Second Device"
            $0.capabilities = ["other"]
        }
        profile = try object("volunteer-profile")
        await model.save()
        XCTAssertTrue(model.conflicted)
        XCTAssertEqual(changes.count, 0)
        XCTAssertEqual(model.form?.displayName, "Second Device")
    }

    func testALostAnswerToPublishingDoesNotPublishAgain() async throws {
        profile = nil
        let model = await loaded()
        try edit(model) {
            $0.displayName = "Fictional Helper"
            $0.capabilities = ["transport"]
        }
        offline = true
        await model.save()
        XCTAssertEqual(model.failureMessage, "member.offline")
        XCTAssertEqual(model.form?.displayName, "Fictional Helper")

        // The server had applied it before the connection dropped.
        let sent = try XCTUnwrap(changes.first?.body)
        profile = try object("volunteer-profile")
        profile?["record"] = sent["profile"]
        profile?["privateProfile"] = sent["privateProfile"]
        offline = false
        await model.save()
        XCTAssertEqual(model.notice, "profile.published")
        XCTAssertTrue(model.published)
        XCTAssertEqual(changes.count, 1)
    }

    func testARetryRepeatsTheKeyAndAnEditDoesNot() async throws {
        let model = await loaded()
        try edit(model) { $0.bio = "Offline." }
        offline = true
        await model.save()
        await model.save()
        try edit(model) { $0.bio = "Offline, then edited." }
        await model.save()
        let keys = changes.map { $0.headers["Idempotency-Key"] }
        XCTAssertEqual(keys.count, 3)
        XCTAssertEqual(keys[0], keys[1])
        XCTAssertNotEqual(keys[1], keys[2])
        XCTAssertEqual(model.form?.bio, "Offline, then edited.")
    }

    func testDeletingSendsTheLoadedRevision() async throws {
        let model = await loaded()
        await model.delete()
        let sent = try XCTUnwrap(changes.first)
        XCTAssertEqual(sent.method, "DELETE")
        XCTAssertEqual(sent.body as NSDictionary, [
            "uri": "at://did:example:mobile-fixture/app.patchwork.volunteer.profile/demo",
            "expectedCid": "bafy-fictional-profile-1"])
        XCTAssertEqual(model.notice, "profile.deleted")
        XCTAssertEqual(model.form, VolunteerForm())
        XCTAssertFalse(model.published)
    }
}
