import XCTest
@testable import PatchworkCore

@MainActor
final class OrganizationsTests: XCTestCase {
    /// What the server answers, by method and path. A request without an answer fails as offline.
    private var answers: [String: (Int, String)] = [:]
    /// Runs while a request is being answered, to change something before the app reads the answer.
    private var meanwhile: [String: () -> Void] = [:]
    private var token: String? = "session"

    private let libraryID = "33333333-3333-4333-8333-333333333333"
    private let inviteCode = "fictionalInvitationTokenForTestsOnly0000000"

    override func setUp() async throws {
        StubServer.calls = []
        answers = [
            "GET /api/organizations/mine": (200, try StubServer.fixture("organization-mine")),
            "GET /api/organizations/members": (200, try StubServer.fixture("organization-members")),
            "GET /api/identity/handles": (200, try StubServer.fixture("identity-handles")),
            "GET /api/identity/resolve": (200, try StubServer.fixture("identity-resolve"))
        ]
        meanwhile = [:]
        StubServer.answer = { call in
            let route = self.route(call)
            self.meanwhile[route]?()
            guard let answer = self.answers[route] else { throw URLError(.notConnectedToInternet) }
            return answer
        }
    }

    private func model() -> OrganizationsModel {
        let api = MemberAPI(http: StubServer.http(), token: { self.token }, refused: {})
        return OrganizationsModel(api: OrganizationsAPI(api: api))
    }

    /// The method and path, without the query.
    private func route(_ call: StubServer.Call) -> String {
        "\(call.method) \(call.path.components(separatedBy: "?")[0])"
    }

    private func requests() -> [String] { StubServer.calls.map(route) }

    private func changes() -> [StubServer.Call] { StubServer.calls.filter { $0.method != "GET" } }

    private func keys() -> [String] { changes().compactMap { $0.headers["Idempotency-Key"] } }

    private func refusal(_ status: Int, _ code: String) -> (Int, String) {
        (status, #"{"error":{"code":"\#(code)","message":"Fictional"}}"#)
    }

    /// The signed-in person's list, with their role in the Tool Library changed.
    private func mine(role: String) throws -> (Int, String) {
        (200, try StubServer.fixture("organization-mine")
            .replacingOccurrences(of: #""role": "owner""#, with: #""role": "\#(role)""#))
    }

    private func openedLibrary() async -> OrganizationsModel {
        let model = model()
        await model.reload()
        await model.open(libraryID)
        return model
    }

    private func member(_ name: String, in model: OrganizationsModel) throws -> OrganizationMember {
        try XCTUnwrap(model.roster?.members.first { $0.memberDid == "did:plc:fictional\(name)" })
    }

    private func readyToInvite(_ model: OrganizationsModel) async {
        model.edit(invitee: " invitee.example.test ")
        await model.lookUp()
    }

    func testReadsMembershipsAndTheMembersOfTheOneOpened() async throws {
        let model = await openedLibrary()
        XCTAssertEqual(model.organizations?.map(\.name), ["Fictional Seed Bank", "Fictional Tool Library"])
        XCTAssertEqual(model.organizations?.map(\.role), ["member", "owner"])
        XCTAssertEqual(model.organizations?.map(\.sourceURL?.absoluteString),
                       ["https://resources.example.test/seed-bank", nil])
        XCTAssertEqual(model.opened?.nonEndorsementLabel,
                       "A public listing does not imply participation or endorsement.")
        XCTAssertEqual(model.roster?.members.map(\.role), ["owner", "admin", "steward", "member"])
        XCTAssertEqual(model.label(of: "did:plc:fictionaladmin"), "@admin.example.test")
        XCTAssertEqual(model.label(of: "did:plc:fictionalmember"), "did:plc:fict…mber")
        XCTAssertNil(model.notice)
        XCTAssertNil(model.loadFailure)
        XCTAssertTrue(StubServer.calls.contains { $0.path == "/api/organizations/members?organizationId=\(libraryID)" })
    }

    func testEachRoleOffersOnlyWhatTheServerAllows() {
        func acting(as role: String) -> MyOrganization {
            MyOrganization(id: "1", name: "Fictional", description: "", origin: "visitor-created",
                           nonEndorsementLabel: "", provenance: nil, membership: .init(role: role))
        }
        let members = ["owner", "admin", "steward", "member", "keeper"].map {
            OrganizationMember(memberDid: "did:plc:\($0)", role: $0)
        }
        let expected: [(role: String, assignable: [String], manages: [String])] = [
            ("owner", ["admin", "steward", "member"], ["admin", "steward", "member"]),
            ("admin", ["steward", "member"], ["steward", "member"]),
            ("steward", [], []),
            ("member", [], []),
            ("keeper", [], [])
        ]
        for (role, assignable, manages) in expected {
            let organization = acting(as: role)
            XCTAssertEqual(organization.assignableRoles, assignable, role)
            XCTAssertEqual(members.filter(organization.canManage).map(\.role), manages, role)
            XCTAssertEqual(organization.canAdminister, !assignable.isEmpty, role)
        }
        XCTAssertEqual(OrganizationsCopy.role("keeper"), "organizations.roleUnknown")
    }

    func testEveryRefusalIsExplained() throws {
        struct Refusal: Decodable { let code: String }
        let refusals = try JSONDecoder().decode([String: Refusal].self,
            from: Data(try StubServer.fixture("organization-refusals").utf8))
        XCTAssertEqual(refusals.count, 10)
        for (name, refusal) in refusals {
            XCTAssertTrue(OrganizationsCopy.failure(refusal.code).hasPrefix("organizations."), name)
        }
        XCTAssertEqual(OrganizationsCopy.failure("SOMETHING_NEW"), "member.failed")
    }

    func testCreatingOpensTheNewOrganizationAndALostAnswerKeepsWhatWasTyped() async throws {
        let model = model()
        await model.reload()
        model.name = "  Fictional Tool Library "
        model.about = "Fictional organization for native tests."
        await model.create()
        XCTAssertEqual(model.notice, OrganizationsNotice(area: .create, message: "member.offline"))
        XCTAssertEqual(model.name, "  Fictional Tool Library ")

        answers["POST /api/organizations"] = (201, try StubServer.fixture("organization-created"))
        await model.create()
        XCTAssertEqual(changes().last?.body as? [String: String],
                       ["name": "Fictional Tool Library", "description": "Fictional organization for native tests."])
        XCTAssertEqual(keys().count, 2)
        XCTAssertEqual(keys()[0], keys()[1])
        XCTAssertEqual(model.opened?.id, libraryID)
        XCTAssertEqual(model.name, "")
        XCTAssertEqual(model.notice, OrganizationsNotice(area: .top, message: "organizations.created"))

        // The same words again are now a new organization.
        model.name = "Fictional Tool Library"
        model.about = "Fictional organization for native tests."
        await model.create()
        XCTAssertNotEqual(keys()[1], keys()[2])
    }

    func testANameOrDescriptionThatIsTooLongIsNotSent() async {
        let model = model()
        XCTAssertFalse(model.canCreate)
        model.name = String(repeating: "a", count: 161)
        XCTAssertFalse(model.canCreate)
        model.name = "Fictional"
        model.about = String(repeating: "a", count: 2001)
        XCTAssertFalse(model.canCreate)
        await model.create()
        XCTAssertEqual(StubServer.calls.count, 0)
        model.about = String(repeating: "a", count: 2000)
        XCTAssertTrue(model.canCreate)
    }

    func testAcceptingJoinsAndARefusedCodeStaysInTheField() async throws {
        let model = model()
        await model.reload()
        model.token = " \(inviteCode)\n"
        answers["POST /api/organization-invitations/accept"] = refusal(410, "INVITATION_EXPIRED")
        await model.accept()
        XCTAssertEqual(model.notice,
                       OrganizationsNotice(area: .join, message: "organizations.invitationExpired"))
        XCTAssertEqual(model.token, " \(inviteCode)\n")

        answers["POST /api/organization-invitations/accept"] =
            (200, try StubServer.fixture("organization-invitation-accepted"))
        await model.accept()
        XCTAssertEqual(changes().last?.body as? [String: String], ["token": inviteCode])
        XCTAssertEqual(keys()[0], keys()[1])
        XCTAssertEqual(model.token, "")
        XCTAssertEqual(model.opened?.id, libraryID)
        XCTAssertEqual(model.notice, OrganizationsNotice(area: .top, message: "organizations.accepted"))
    }

    func testInvitingNeedsAFoundAccountAndShowsTheCodeOnlyUntilTheScreenCloses() async throws {
        let model = await openedLibrary()
        await model.invite()
        XCTAssertEqual(changes().count, 0)

        await readyToInvite(model)
        XCTAssertEqual(model.found, FoundAccount(did: "did:plc:fictionalinvitee", handle: "invitee.example.test"))
        XCTAssertTrue(StubServer.calls.contains { $0.path == "/api/identity/resolve?q=invitee.example.test" })

        answers["POST /api/organizations/invitations"] = (201, try StubServer.fixture("organization-invitation"))
        await model.invite()
        XCTAssertEqual(changes().last?.body as? [String: String],
                       ["organizationId": libraryID, "inviteeDid": "did:plc:fictionalinvitee", "role": "steward"])
        XCTAssertEqual(model.code, inviteCode)
        XCTAssertEqual(model.invitee, "")
        XCTAssertNil(model.found)

        model.close()
        XCTAssertNil(model.code)
        await model.open(libraryID)
        XCTAssertNil(model.code)
    }

    func testAnUnknownHandleAndAMemberWhoIsAlreadyThereAreSaidPlainly() async throws {
        let model = await openedLibrary()
        answers["GET /api/identity/resolve"] = refusal(404, "IDENTITY_NOT_FOUND")
        await readyToInvite(model)
        XCTAssertNil(model.found)
        XCTAssertEqual(model.lookup, "organizations.notFound")

        answers["GET /api/identity/resolve"] = (200, try StubServer.fixture("identity-resolve"))
        model.edit(invitee: "")
        await readyToInvite(model)
        answers["POST /api/organizations/invitations"] = refusal(409, "ORGANIZATION_MEMBER_EXISTS")
        await model.invite()
        XCTAssertEqual(model.notice, OrganizationsNotice(area: .invite, message: "organizations.memberExists"))
        // What was typed stays, to correct or send again.
        XCTAssertEqual(model.invitee, " invitee.example.test ")
        XCTAssertNil(model.code)
    }

    func testARoleTakenAwayElsewhereExplainsAndStopsOffering() async throws {
        let model = await openedLibrary()
        await readyToInvite(model)
        answers["GET /api/organizations/mine"] = try mine(role: "member")
        answers["POST /api/organizations/invitations"] = refusal(403, "ORGANIZATION_CAPABILITY_REQUIRED")
        await model.invite()
        XCTAssertEqual(model.notice, OrganizationsNotice(area: .invite, message: "organizations.roleForbidden"))
        XCTAssertEqual(model.opened?.role, "member")
        XCTAssertEqual(model.opened?.canAdminister, false)
        XCTAssertNil(model.code)

        // Nothing that the new role forbids is sent any more.
        let sent = changes().count
        await model.invite()
        await model.changeRole(try member("steward", in: model), to: "member")
        await model.remove(try member("member", in: model))
        XCTAssertEqual(changes().count, sent)
    }

    func testBeingRemovedElsewhereClosesTheOrganizationAndSaysSo() async throws {
        let model = await openedLibrary()
        answers["GET /api/organizations/mine"] = (200, #"{"organizations":[]}"#)
        answers["DELETE /api/organizations/members"] = refusal(403, "ORGANIZATION_MEMBERSHIP_REQUIRED")
        await model.remove(try member("member", in: model))
        XCTAssertNil(model.openID)
        XCTAssertNil(model.roster)
        XCTAssertEqual(model.organizations, [])
        XCTAssertEqual(model.notice, OrganizationsNotice(area: .top, message: "organizations.unavailable"))
    }

    func testChangingARoleAndRemovingAMemberReadTheListAgain() async throws {
        let model = await openedLibrary()
        answers["PUT /api/organizations/members/role"] = (200, #"{"membership":{}}"#)
        let before = requests().count
        await model.changeRole(try member("steward", in: model), to: "member")
        XCTAssertEqual(changes().last?.body as? [String: String],
                       ["organizationId": libraryID, "memberDid": "did:plc:fictionalsteward", "role": "member"])
        XCTAssertEqual(model.notice, OrganizationsNotice(area: .members, message: "organizations.roleUpdated"))
        XCTAssertTrue(requests().dropFirst(before).contains("GET /api/organizations/members"))

        answers["DELETE /api/organizations/members"] = (200, #"{"removed":"did:plc:fictionalmember"}"#)
        await model.remove(try member("member", in: model))
        XCTAssertEqual(changes().last?.body as? [String: String],
                       ["organizationId": libraryID, "memberDid": "did:plc:fictionalmember"])
        XCTAssertEqual(model.notice, OrganizationsNotice(area: .members, message: "organizations.memberRemoved"))

        // The owner cannot be managed, so no request is made.
        let sent = changes().count
        await model.remove(try member("owner", in: model))
        XCTAssertEqual(changes().count, sent)
    }

    func testOfflineKeepsTheListButAnEndedSessionClearsEverything() async {
        let model = await openedLibrary()
        answers["GET /api/organizations/mine"] = nil
        await model.reload()
        XCTAssertEqual(model.roster?.members.count, 4)
        XCTAssertEqual(model.loadFailure, "member.offline")

        model.token = inviteCode
        model.name = "Fictional"
        token = nil
        await model.reload()
        XCTAssertNil(model.organizations)
        XCTAssertNil(model.roster)
        XCTAssertNil(model.openID)
        XCTAssertEqual(model.token, "")
        XCTAssertEqual(model.name, "")
        XCTAssertEqual(model.notice?.message, "auth.expired")
    }

    func testAnswersThatArriveAfterSignOutShowNothing() async throws {
        meanwhile["GET /api/organizations/mine"] = { self.token = nil }
        let reading = model()
        await reading.reload()
        XCTAssertNil(reading.organizations)

        token = "session"
        meanwhile = [:]
        let inviting = await openedLibrary()
        await readyToInvite(inviting)
        answers["POST /api/organizations/invitations"] = (201, try StubServer.fixture("organization-invitation"))
        meanwhile["POST /api/organizations/invitations"] = { self.token = nil }
        await inviting.invite()
        XCTAssertNil(inviting.code)
        XCTAssertNil(inviting.organizations)
        XCTAssertNil(inviting.roster)
    }

    func testLateAnswersForAScreenThatClosedAreIgnored() async throws {
        let model = await openedLibrary()
        meanwhile["GET /api/identity/resolve"] = { model.edit(invitee: "someone-else.example.test") }
        await readyToInvite(model)
        XCTAssertNil(model.found)

        meanwhile = [:]
        await readyToInvite(model)
        answers["POST /api/organizations/invitations"] = (201, try StubServer.fixture("organization-invitation"))
        meanwhile["POST /api/organizations/invitations"] = { model.close() }
        await model.invite()
        XCTAssertNil(model.code)
    }
}
