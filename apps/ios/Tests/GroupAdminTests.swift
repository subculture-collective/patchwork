import XCTest
@testable import PatchworkCore

@MainActor
final class GroupAdminTests: XCTestCase {
    /// What the server answers, by method and path. A request without an answer fails as offline.
    private var answers: [String: (Int, String)] = [:]

    private let pantryID = "22222222-2222-4222-8222-222222222222"
    private let sentID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private let requestID = "99999999-9999-4999-8999-999999999999"
    private let code = "fictional-group-invitation-token-000000000000"

    override func setUp() async throws {
        StubServer.calls = []
        // The shared fixture's second request is another group's, so it is moved to the one that is open here.
        let requests = try StubServer.fixture("group-join-requests")
            .replacingOccurrences(of: "44444444-4444-4444-8444-444444444444", with: pantryID)
        answers = [
            "GET /api/groups": (200, try StubServer.fixture("group-admin-mine")),
            "GET /api/groups/join-requests": (200, requests),
            "GET /api/identity/handles": (200, try StubServer.fixture("identity-handles")),
            "GET /api/identity/resolve": (200, try StubServer.fixture("identity-resolve"))
        ]
        StubServer.answer = { call in
            guard let answer = self.answers[self.route(call)] else { throw URLError(.notConnectedToInternet) }
            return answer
        }
    }

    private func model() -> GroupAdminModel {
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: {})
        return GroupAdminModel(api: GroupsAPI(api: api, did: "did:plc:alice"), groupID: pantryID, pause: .zero)
    }

    /// The method and path, without the query.
    private func route(_ call: StubServer.Call) -> String {
        "\(call.method) \(call.path.components(separatedBy: "?")[0])"
    }

    private func posts() -> [StubServer.Call] { StubServer.calls.filter { $0.method == "POST" } }

    private func keys() -> [String] { posts().compactMap { $0.headers["Idempotency-Key"] } }

    private func moderatorGroups() throws -> String {
        try StubServer.fixture("group-admin-mine")
            .replacingOccurrences(of: #""actorRole": "owner""#, with: #""actorRole": "moderator""#)
    }

    private func person(_ did: String, in model: GroupAdminModel) throws -> GroupMember {
        try XCTUnwrap(model.data?.group.members.first { $0.did == did })
    }

    private func find(_ handle: String, in model: GroupAdminModel) async {
        model.edit(invitee: handle)
        await model.lookUp()
    }

    func testReadsAnOwnersGroupWithWhatIsTheirsToDecide() async throws {
        let model = model()
        await model.reload()
        let data = try XCTUnwrap(model.data)
        XCTAssertEqual(data.group.members.map(\.did), ["did:plc:alice", "did:plc:bob", "did:plc:carol"])
        XCTAssertEqual(data.group.members.map(\.role), ["owner", "moderator", "member"])
        // The person's own request, which the same list holds, is not theirs to decide.
        XCTAssertEqual(data.requests.map(\.id), [requestID])
        XCTAssertEqual(data.requests.map(\.introduction), ["Another fictional applicant's introduction."])
        XCTAssertEqual(data.sent.map(\.inviteeDid), ["did:plc:erin"])
        XCTAssertNil(model.notice)
    }

    func testARoleDrawsOnlyTheButtonsTheServerWouldAllow() {
        let people = ["owner", "moderator", "member", "steward"].map { GroupMember(did: $0, role: $0) }
        let cases: [(role: String, status: String, invite: [String], remove: [String], manage: [String])] = [
            ("owner", "active", ["member", "moderator"], ["moderator", "member"], ["moderator", "member"]),
            ("moderator", "active", ["member"], ["member"], []),
            ("member", "active", [], [], []),
            ("steward", "active", [], [], []),
            ("owner", "closed", [], [], []),
            ("moderator", "paused", [], [], [])
        ]
        for expected in cases {
            let group = MemberGroup(id: "1", name: "Fictional", description: "", purpose: "Test",
                                    status: expected.status, actorRole: expected.role)
            XCTAssertEqual(group.invitableRoles, expected.invite, "\(expected.role) \(expected.status)")
            XCTAssertEqual(people.filter(group.canRemove).map(\.role), expected.remove, expected.role)
            XCTAssertEqual(people.filter(group.canManage).map(\.role), expected.manage, expected.role)
        }
    }

    func testSomeoneWhoMayNotDecideIsNotSentForRequestsOrAbleToChangeAnyone() async throws {
        answers["GET /api/groups"] = (200, try StubServer.fixture("group-admin-mine")
            .replacingOccurrences(of: #""actorRole": "owner""#, with: #""actorRole": "member""#))
        let model = model()
        await model.reload()
        XCTAssertEqual(model.data?.requests, [])
        XCTAssertEqual(model.data?.sent, [])
        XCTAssertFalse(StubServer.calls.contains { route($0) == "GET /api/groups/join-requests" })

        let carol = try person("did:plc:carol", in: model)
        await model.remove(carol)
        await model.changeRole(carol, to: "moderator")
        await model.transfer(to: carol)
        await find("invitee.example.test", in: model)
        await model.invite()
        XCTAssertEqual(posts().count, 0)
    }

    func testEachChangeSendsWhatWasChosenAndReadsTheGroupAgain() async throws {
        for path in ["join-decisions", "invitation-revocations", "role-changes", "member-removals",
                     "ownership-transfers"] {
            answers["POST /api/groups/\(path)"] = (200, "{}")
        }
        let model = model()
        await model.reload()
        let bob = try person("did:plc:bob", in: model)
        let carol = try person("did:plc:carol", in: model)

        await model.decide(try XCTUnwrap(model.data?.requests.first), approve: false)
        XCTAssertEqual(posts().last?.body as? [String: String],
                       ["groupId": pantryID, "requestId": requestID, "action": "decline"])
        await model.decide(try XCTUnwrap(model.data?.requests.first), approve: true)
        XCTAssertEqual(posts().last?.body["action"] as? String, "approve")
        await model.revoke(try XCTUnwrap(model.data?.sent.first))
        XCTAssertEqual(posts().last?.body as? [String: String], ["groupId": pantryID, "invitationId": sentID])
        await model.changeRole(carol, to: "moderator")
        XCTAssertEqual(posts().last?.body as? [String: String],
                       ["groupId": pantryID, "memberDid": "did:plc:carol", "role": "moderator"])
        await model.remove(carol)
        XCTAssertEqual(posts().last?.body as? [String: String], ["groupId": pantryID, "memberDid": "did:plc:carol"])
        XCTAssertEqual(model.notice, GroupsNotice(area: .members))

        // The server now says this person is a moderator, so the screen does too.
        answers["GET /api/groups"] = (200, try moderatorGroups())
        await model.transfer(to: bob)
        XCTAssertEqual(posts().last?.path, "/api/groups/ownership-transfers")
        XCTAssertEqual(posts().last?.body as? [String: String], ["groupId": pantryID, "memberDid": "did:plc:bob"])
        XCTAssertEqual(model.data?.group.actorRole, "moderator")
        XCTAssertEqual(model.notice?.message, "groups.updated")
        XCTAssertEqual(Set(keys()).count, 6)
    }

    func testEveryRefusalSaysWhyAndReadsAgain() async throws {
        struct Refusal: Decodable { let status: Int; let code: String }
        let refusals = try JSONDecoder().decode([String: Refusal].self,
                                                from: Data(try StubServer.fixture("group-admin-refusals").utf8))
        let cases: [(name: String, path: String, message: String)] = [
            ("memberInvites", "invitations", "groups.moderatorRequired"),
            ("moderatorInvitesModerator", "invitations", "groups.inviteModeratorForbidden"),
            ("blockedInvitee", "invitations", "groups.inviteRefused"),
            ("memberNotAuthorizedForRequest", "invitations", "groups.linkedRequired"),
            ("memberRevokes", "invitation-revocations", "groups.moderatorRequired"),
            ("invitationGone", "invitation-revocations", "groups.invitationGone"),
            ("memberRemoves", "member-removals", "groups.moderatorRequired"),
            ("moderatorRemovesModerator", "member-removals", "groups.roleForbidden"),
            ("moderatorRemovesOwner", "member-removals", "groups.roleForbidden"),
            ("memberGone", "member-removals", "groups.memberGone"),
            ("moderatorChangesRole", "role-changes", "groups.ownerRequired"),
            ("ownerRoleChanged", "role-changes", "groups.ownerRoleFixed"),
            ("clientSuppliedRole", "role-changes", "groups.ownerRoleFixed"),
            ("moderatorTransfers", "ownership-transfers", "groups.ownerRequired"),
            ("memberDecides", "join-decisions", "groups.requestUnavailable"),
            ("blockedApplicant", "join-decisions", "groups.requestUnavailable"),
            ("staleDecision", "join-decisions", "groups.joinClosed")
        ]
        for refused in cases {
            StubServer.calls = []
            let refusal = try XCTUnwrap(refusals[refused.name])
            answers["POST /api/groups/\(refused.path)"] =
                (refusal.status, #"{"error":{"code":"\#(refusal.code)","message":"Fictional"}}"#)
            let model = model()
            await model.reload()
            let carol = try person("did:plc:carol", in: model)
            switch refused.path {
            case "invitations":
                await find("invitee.example.test", in: model)
                await model.invite()
            case "invitation-revocations": await model.revoke(try XCTUnwrap(model.data?.sent.first))
            case "member-removals": await model.remove(carol)
            case "role-changes": await model.changeRole(carol, to: "moderator")
            case "ownership-transfers": await model.transfer(to: carol)
            default: await model.decide(try XCTUnwrap(model.data?.requests.first), approve: true)
            }
            XCTAssertEqual(model.notice?.message, refused.message, refused.name)
            XCTAssertNil(model.issued, refused.name)
            XCTAssertFalse(model.busy, refused.name)
            let after = StubServer.calls.drop { $0.method != "POST" }.map(route)
            XCTAssertTrue(after.contains("GET /api/groups"), refused.name)
        }
    }

    func testARemovedModeratorIsLeftWithNothingToDo() async throws {
        answers["GET /api/groups"] = (200, try moderatorGroups())
        let model = model()
        await model.reload()
        let carol = try person("did:plc:carol", in: model)
        answers["POST /api/groups/member-removals"] = (404, try StubServer.fixture("group-unavailable"))
        answers["GET /api/groups"] = (200, #"{"groups":[],"invitations":[],"outgoingInvitations":[]}"#)
        await model.remove(carol)
        XCTAssertNil(model.data)
        XCTAssertEqual(model.notice?.message, "groups.unavailable")
        await model.remove(carol)
        XCTAssertEqual(posts().count, 1)

        // Found on a plain read, the screen says why it is empty.
        await model.reload()
        XCTAssertEqual(model.notice, GroupsNotice(area: .groups, code: "GROUP_NOT_FOUND"))
    }

    func testAnInvitationIsForTheFoundAccountAndItsTokenIsShownOnce() async throws {
        answers["POST /api/groups/invitations"] = (201, try StubServer.fixture("group-invitation-created"))
        let model = model()
        await model.reload()
        await model.invite()
        XCTAssertEqual(posts().count, 0, "Nothing is sent before an account is found")

        await find(" invitee.example.test ", in: model)
        XCTAssertEqual(model.account, ResolvedAccount(did: "did:plc:fictionalinvitee", handle: "invitee.example.test"))
        XCTAssertEqual(StubServer.calls.last?.path, "/api/identity/resolve?q=invitee.example.test")
        model.role = "moderator"
        await model.invite()
        XCTAssertEqual(posts().last?.body as? [String: String],
                       ["groupId": pantryID, "inviteeDid": "did:plc:fictionalinvitee", "role": "moderator"])
        XCTAssertEqual(model.issued, IssuedInvitation(inviteeDid: "did:plc:fictionalinvitee", token: code))
        XCTAssertEqual(model.name(of: "did:plc:fictionalinvitee"), "invitee.example.test")
        XCTAssertEqual(model.invitee, "")
        XCTAssertNil(model.account)

        model.forgetToken()
        XCTAssertNil(model.issued)
    }

    func testARevokedInvitationsTokenIsNotLeftOnScreen() async throws {
        answers["GET /api/identity/resolve"] = (200, #"{"identity":{"did":"did:plc:erin"}}"#)
        answers["POST /api/groups/invitations"] = (201, try StubServer.fixture("group-invitation-created"))
        answers["POST /api/groups/invitation-revocations"] = (200, "{}")
        let model = model()
        await model.reload()
        await find("erin.example.test", in: model)
        await model.invite()
        XCTAssertNotNil(model.issued)
        await model.revoke(try XCTUnwrap(model.data?.sent.first))
        XCTAssertNil(model.issued)
    }

    func testAModeratorInvitesOnlyMembers() async throws {
        answers["GET /api/groups"] = (200, try moderatorGroups())
        answers["POST /api/groups/invitations"] = (201, try StubServer.fixture("group-invitation-created"))
        let model = model()
        await model.reload()
        await find("invitee.example.test", in: model)
        // Chosen while this person was still the owner.
        model.role = "moderator"
        await model.invite()
        XCTAssertEqual(posts().last?.body["role"] as? String, "member")
    }

    func testAnAccountThatCannotBeFoundCannotBeInvited() async {
        let model = model()
        await model.reload()
        let cases = [(404, "IDENTITY_NOT_FOUND", "groups.lookupNotFound"),
                     (400, "INVALID_IDENTIFIER", "groups.lookupNotFound"),
                     (503, "IDENTITY_RESOLUTION_UNAVAILABLE", "groups.lookupUnavailable")]
        for (index, (status, code, message)) in cases.enumerated() {
            answers["GET /api/identity/resolve"] = (status, #"{"error":{"code":"\#(code)","message":"Fictional"}}"#)
            await find("nobody\(index).example.test", in: model)
            XCTAssertEqual(model.lookup, message, code)
            XCTAssertNil(model.account, code)
        }
        answers["GET /api/identity/resolve"] = nil
        await find("away.example.test", in: model)
        XCTAssertEqual(model.lookup, "member.offline")
        await model.invite()
        XCTAssertEqual(posts().count, 0)
    }

    func testAnAnswerForWhatWasTypedBeforeIsDropped() async throws {
        let model = model()
        await model.reload()
        let found = try StubServer.fixture("identity-resolve")
        StubServer.answer = { _ in
            model.edit(invitee: "someone-else.example.test")
            return (200, found)
        }
        await find("invitee.example.test", in: model)
        XCTAssertNil(model.account)
    }

    func testARetryReusesItsKeyUntilTheChangeSucceeds() async throws {
        let model = model()
        await model.reload()
        let carol = try person("did:plc:carol", in: model)
        await model.remove(carol)
        XCTAssertEqual(model.notice?.message, "member.offline")
        XCTAssertNotNil(model.data)
        answers["POST /api/groups/member-removals"] = (200, "{}")
        await model.remove(carol)
        await model.remove(carol)
        let sent = keys()
        XCTAssertEqual(sent.count, 3)
        XCTAssertEqual(sent[0], sent[1])
        XCTAssertNotEqual(sent[1], sent[2])
    }

    func testATokenSurvivesAReadThatFailsAfterIt() async throws {
        answers["POST /api/groups/invitations"] = (201, try StubServer.fixture("group-invitation-created"))
        let model = model()
        await model.reload()
        await find("invitee.example.test", in: model)
        answers["GET /api/groups"] = (500, #"{"error":{"code":"INTERNAL_ERROR","message":"Fictional"}}"#)
        await model.invite()
        // It cannot be asked for again, while what was read before may be out of date.
        XCTAssertEqual(model.issued?.token, code)
        XCTAssertNil(model.data)
        XCTAssertEqual(model.notice, GroupsNotice(area: .load, code: "INTERNAL_ERROR"))
    }
}
