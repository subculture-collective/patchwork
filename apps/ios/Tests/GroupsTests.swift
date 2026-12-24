import XCTest
@testable import PatchworkCore

@MainActor
final class GroupsTests: XCTestCase {
    /// What the server answers, by method and path. A request without an answer fails as offline.
    private var answers: [String: (Int, String)] = [:]
    private var token: String? = "session"

    private let gardenID = "33333333-3333-4333-8333-333333333333"

    override func setUp() async throws {
        StubServer.calls = []
        answers = [
            "GET /api/groups": (200, try StubServer.fixture("group-mine")),
            "GET /api/groups/join-requests": (200, #"{"requests":[]}"#),
            "GET /api/groups/details": (200, try StubServer.fixture("group-details")),
            "GET /api/identity/handles": (200, try StubServer.fixture("identity-handles"))
        ]
        StubServer.answer = { call in
            guard let answer = self.answers[self.route(call)] else {
                throw URLError(.notConnectedToInternet)
            }
            return answer
        }
    }

    private func model(did: String = "did:plc:alice") -> GroupsModel {
        let api = MemberAPI(http: StubServer.http(), token: { self.token }, refused: {})
        return GroupsModel(api: GroupsAPI(api: api, did: did))
    }

    /// The method and path, without the query.
    private func route(_ call: StubServer.Call) -> String {
        "\(call.method) \(call.path.components(separatedBy: "?")[0])"
    }

    private func requests() -> [String] { StubServer.calls.map(route) }

    private func posts() -> [StubServer.Call] { StubServer.calls.filter { $0.method == "POST" } }

    func testReadsMembershipsInvitationsAndOnlyThePersonsOwnRequests() async throws {
        answers["GET /api/groups/join-requests"] = (200, try StubServer.fixture("group-join-requests"))
        let model = model()
        await model.reload()
        let data = try XCTUnwrap(model.data)
        XCTAssertEqual(data.groups.map(\.name), ["Fictional pantry crew"])
        XCTAssertEqual(data.groups.map(\.actorRole), ["member"])
        XCTAssertEqual(data.groups.map(\.canLeave), [true])
        XCTAssertEqual(data.invitations.map(\.groupName), ["Fictional tool library"])
        XCTAssertEqual(data.invitations.map(\.expiresAt), ["2099-01-01T00:00:00.000Z"])
        // The same list holds another applicant's request, which this person could decide.
        XCTAssertEqual(data.applications.map(\.groupName), ["Fictional garden"])
        XCTAssertEqual(data.applications.map(\.status), ["pending"])
        XCTAssertEqual(data.applications.map(\.introduction), ["I can help on Saturdays."])
        XCTAssertNil(model.notice)
        XCTAssertEqual(StubServer.calls.last?.path, "/api/identity/handles?dids=did:plc:carol")

        answers["GET /api/groups"] = (200, try StubServer.fixture("group-admin-mine"))
        await model.reload()
        // An owner cannot leave before giving the group away.
        XCTAssertEqual(model.data?.groups.map(\.canLeave), [false])
    }

    func testUnknownValuesAllowNothingAndNeverLookKnown() {
        for (role, status) in [("steward", "active"), ("member", "paused"), ("owner", "active"), ("member", "closed")] {
            let group = MemberGroup(id: "1", name: "Fictional", description: "", purpose: "Test", status: status,
                                    actorRole: role)
            XCTAssertFalse(group.canLeave, "\(role) \(status)")
        }
        XCTAssertEqual(GroupsCopy.role("steward"), "groups.roleUnknown")
        XCTAssertEqual(GroupsCopy.status("paused"), "status.unknown")
        XCTAssertEqual(GroupsCopy.application("held"), "status.unknown")
        XCTAssertEqual(GroupsNotice(area: .groups, code: "SOMETHING_NEW").message, "member.failed")
    }

    func testReadsAGroupIDFromAnIDOrASharedLinkOnly() {
        let id = "abcdef00-3333-4333-8333-333333333333"
        for input in [id, " \(id.uppercased())\n", "https://patchwork.example.test/groups?group=\(id)",
                      "https://patchwork.example.test/groups/?from=chat&group=\(id)"] {
            XCTAssertEqual(sharedGroupID(input), id, input)
        }
        for input in ["", "garden", "https://patchwork.example.test/requests?group=\(id)",
                      "https://patchwork.example.test/groups?group=garden", "https://patchwork.example.test/groups"] {
            XCTAssertNil(sharedGroupID(input), input)
        }
        XCTAssertEqual(shortDID("did:plc:abcdefghijklmnop"), "did:plc:abcd…mnop")
        XCTAssertEqual(shortDID("did:plc:alice"), "did:plc:alice")
    }

    func testAnIntroductionLosesLineBreaksAndStaysWithinTheServersLimit() {
        let model = model()
        model.edit(introduction: "One\ntwo\u{7}three")
        XCTAssertEqual(model.introduction, "One two three")
        model.edit(introduction: String(repeating: "a", count: 999) + "🌱")
        XCTAssertEqual(model.introduction.utf16.count, 999)
    }

    /// Private, missing, closed and blocked groups must not be told apart, by text or by what the app does.
    func testAGroupThatMayNotBeSeenLooksTheSameWhateverTheServerAnswers() async throws {
        struct Refusal: Decodable { let status: Int; let code: String }
        let admin = try JSONDecoder().decode([String: Refusal].self,
                                             from: Data(try StubServer.fixture("group-admin-refusals").utf8))
        var refusals = [(404, try StubServer.fixture("group-unavailable"))]
        for name in ["removedModerator", "blockedApplicant", "blockedInvitee", "roomInClosedGroup",
                     "groupLinkedToHiddenRequest"] {
            let refusal = try XCTUnwrap(admin[name])
            refusals.append((refusal.status, #"{"error":{"code":"\#(refusal.code)","message":"Fictional"}}"#))
        }
        for (status, body) in refusals {
            StubServer.calls = []
            answers["GET /api/groups/details"] = (status, body)
            let model = model()
            model.edit(link: gardenID)
            await model.find()
            XCTAssertNil(model.found, body)
            XCTAssertNil(model.data, body)
            XCTAssertFalse(model.busy, body)
            XCTAssertEqual(model.notice?.area, .link, body)
            XCTAssertEqual(model.notice?.message, "groups.unavailable", body)
            XCTAssertEqual(requests(), ["GET /api/groups/details"], body)

            // Answering an invitation or applying says the same sentence.
            answers["POST /api/groups/invitation-responses"] = (status, body)
            model.token = String(repeating: "t", count: 43)
            await model.respond(accept: true)
            XCTAssertEqual(model.notice?.message, "groups.unavailable", body)
        }
    }

    func testAGroupThatStopsBeingAvailableWhileApplyingIsRemovedFromTheScreen() async throws {
        let model = model()
        model.edit(link: "https://patchwork.example.test/groups?group=\(gardenID)")
        await model.find()
        XCTAssertEqual(model.found?.name, "Fictional garden")
        XCTAssertEqual(model.found?.memberCount, 4)
        model.edit(introduction: "I can help on Saturdays.")
        answers["POST /api/groups/join-requests"] = (404, try StubServer.fixture("group-unavailable"))
        await model.apply()
        XCTAssertNil(model.found)
        XCTAssertEqual(model.notice?.message, "groups.unavailable")
    }

    func testALinkOpensThePersonsOwnGroupOrThePublicPage() async {
        let mine = model()
        let own = await mine.show("22222222-2222-4222-8222-222222222222")
        XCTAssertEqual(own?.name, "Fictional pantry crew")
        XCTAssertFalse(requests().contains("GET /api/groups/details"))
        let garden = model()
        let other = await garden.show(gardenID)
        XCTAssertNil(other)
        XCTAssertEqual(garden.found?.name, "Fictional garden")
        // A link only looks. It joins and sends nothing.
        XCTAssertTrue(posts().isEmpty)
    }

    func testAnApplicationIsSentAndWithdrawnAsTheServerThenSaysIt() async throws {
        let model = model()
        model.edit(link: gardenID)
        await model.find()
        model.edit(introduction: "  I can help on Saturdays.  ")
        answers["POST /api/groups/join-requests"] = (201, "{}")
        answers["GET /api/groups/join-requests"] = (200, try StubServer.fixture("group-join-requests"))
        await model.apply()
        XCTAssertEqual(posts().last?.body as? [String: String],
                       ["groupId": gardenID, "introduction": "I can help on Saturdays."])
        XCTAssertEqual(model.introduction, "")
        XCTAssertEqual(model.notice?.message, "groups.updated")
        let application = try XCTUnwrap(model.data?.applications.first)

        answers["POST /api/groups/join-decisions"] = (200, try StubServer.fixture("group-join-withdrawn"))
        await model.withdraw(application)
        XCTAssertEqual(posts().last?.body as? [String: String],
                       ["groupId": gardenID, "requestId": application.id, "action": "withdraw"])
        // The server still says it is pending, so the screen does too.
        XCTAssertEqual(model.data?.applications.map(\.status), ["pending"])
        XCTAssertEqual(requests().suffix(4), ["POST /api/groups/join-decisions", "GET /api/groups",
                                              "GET /api/groups/join-requests", "GET /api/identity/handles"])
    }

    func testARetryReusesItsKeyUntilTheChangeSucceeds() async {
        let model = model()
        model.token = " \(String(repeating: "t", count: 43)) "
        await model.respond(accept: true)
        XCTAssertEqual(model.notice?.message, "member.offline")
        XCTAssertFalse(model.token.isEmpty)
        answers["POST /api/groups/invitation-responses"] = (200, "{}")
        await model.respond(accept: true)
        XCTAssertEqual(model.token, "")
        model.token = String(repeating: "t", count: 43)
        await model.respond(accept: true)
        let sent = posts()
        XCTAssertEqual(sent.map { $0.body["action"] as? String }, ["accept", "accept", "accept"])
        XCTAssertEqual(sent.first?.body["token"] as? String, String(repeating: "t", count: 43))
        let keys = sent.compactMap { $0.headers["Idempotency-Key"] }
        XCTAssertEqual(keys.count, 3)
        XCTAssertEqual(keys[0], keys[1])
        XCTAssertNotEqual(keys[1], keys[2])
    }

    func testARefusedInvitationSaysWhyAndReadsAgain() async throws {
        answers["POST /api/groups/invitation-responses"] = (409, try StubServer.fixture("group-invitation-expired"))
        let model = model()
        model.token = String(repeating: "t", count: 43)
        await model.respond(accept: false)
        XCTAssertEqual(posts().first?.body["action"] as? String, "reject")
        XCTAssertEqual(model.notice, GroupsNotice(area: .invitation, code: "GROUP_INVITATION_EXPIRED"))
        XCTAssertNotNil(model.data)
    }

    func testAChangedRoleRemovesTheActionAfterTheNextRead() async throws {
        let model = model()
        await model.reload()
        let group = try XCTUnwrap(model.data?.groups.first)
        XCTAssertTrue(group.canLeave)
        // Ownership moved to this person since the list was read.
        answers["GET /api/groups"] = (200, try StubServer.fixture("group-admin-mine"))
        answers["POST /api/groups/departures"] = (409, try StubServer.fixture("group-owner-departure"))
        await model.leave(group)
        XCTAssertEqual(posts().first?.body as? [String: String], ["groupId": group.id])
        XCTAssertEqual(model.notice?.message, "groups.ownerCannotLeave")
        XCTAssertEqual(model.data?.groups.map(\.canLeave), [false])
    }

    func testOfflineKeepsTheListButARefusalOrAnEndedSessionClearsIt() async {
        let model = model()
        await model.reload()
        answers["GET /api/groups"] = nil
        await model.reload()
        XCTAssertNotNil(model.data)
        XCTAssertEqual(model.notice?.message, "member.offline")

        answers["GET /api/groups"] = (409, #"{"error":{"code":"ACCOUNT_MODERATED","message":"Fictional"}}"#)
        await model.reload()
        XCTAssertNil(model.data)
        XCTAssertEqual(model.notice?.message, "groups.accountRestricted")

        token = nil
        let sent = StubServer.calls.count
        await model.reload()
        XCTAssertNil(model.data)
        XCTAssertEqual(model.notice?.message, "auth.expired")
        XCTAssertEqual(StubServer.calls.count, sent)
    }
}
