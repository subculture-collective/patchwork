import XCTest
@testable import PatchworkCore

/// Claims and stewardship against the shared fixtures.
@MainActor
final class StewardshipTests: XCTestCase {
    /// What the server answers, by method and path. A request without an answer fails as offline.
    private var answers: [String: (Int, String)] = [:]
    /// Runs while a request is being answered, to change something before the app reads the answer.
    private var meanwhile: [String: () -> Void] = [:]
    private var token: String? = "session"

    private let libraryID = "33333333-3333-4333-8333-333333333333"
    private let catalog = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/"
    private let owner = "did:plc:fictionalowner"
    private let steward = "did:plc:fictionalsteward"
    private let evidence = "Fictional staff page naming the applicant."
    private let claiming = "POST /api/organizations/resource-claims"
    private let reconfirming = "POST /api/organizations/stewardships/reconfirm"
    private let assigning = "POST /api/organizations/stewardships"

    override func setUp() async throws {
        StubServer.calls = []
        let reads = [
            "organizations/mine": "organization-mine",
            "organizations/members": "organization-members",
            "identity/handles": "identity-handles",
            "organizations/resource-claims": "resource-claim-list",
            "organizations/stewardships": "stewardship-list",
            "organizations/resources": "stewardship-resources"
        ]
        answers = [:]
        for (path, name) in reads { answers["GET /api/\(path)"] = (200, try StubServer.fixture(name)) }
        meanwhile = [:]
        StubServer.answer = { call in
            let route = self.route(call)
            self.meanwhile[route]?()
            guard let answer = self.answers[route] else { throw URLError(.notConnectedToInternet) }
            return answer
        }
    }

    // MARK: Helpers

    private func member(_ did: String? = nil) -> Member {
        Member(did: did ?? owner,
               api: MemberAPI(http: StubServer.http(), token: { self.token }, refused: {}))
    }

    /// The method and path, without the query.
    private func route(_ call: StubServer.Call) -> String {
        "\(call.method) \(call.path.components(separatedBy: "?")[0])"
    }

    private func changes() -> [StubServer.Call] { StubServer.calls.filter { $0.method != "GET" } }

    private func keys() -> [String] { changes().compactMap { $0.headers["Idempotency-Key"] } }

    private func refusal(_ name: String) throws -> (Int, String) {
        struct Refusal: Decodable { let status: Int; let code: String }
        let all = try JSONDecoder().decode([String: Refusal].self,
            from: Data(try StubServer.fixture("stewardship-refusals").utf8))
        let found = try XCTUnwrap(all[name])
        return (found.status, #"{"error":{"code":"\#(found.code)","message":"Fictional"}}"#)
    }

    /// The signed-in person's list, with their role in the Tool Library changed.
    private func mine(role: String) throws -> (Int, String) {
        (200, try StubServer.fixture("organization-mine")
            .replacingOccurrences(of: #""role": "owner""#, with: #""role": "\#(role)""#))
    }

    private func organization(_ role: String) -> MyOrganization {
        MyOrganization(id: libraryID, name: "Fictional", description: "", origin: "visitor-created",
                       nonEndorsementLabel: "", provenance: nil, membership: .init(role: role))
    }

    /// A claim form on a listing with the library chosen and the evidence written.
    private func filledForm(_ listing: String = "fictional-food-shelf") async -> ClaimModel {
        let model = ClaimModel(member: member(), uri: catalog + listing)
        await model.load()
        await model.openForm()
        model.evidence = "  \(evidence) "
        return model
    }

    private func openedLibrary(role: String = "owner", as did: String? = nil) async throws -> StewardshipModel {
        answers["GET /api/organizations/mine"] = try mine(role: role)
        let model = StewardshipModel(member: member(did))
        await model.reload()
        await model.select(libraryID)
        StubServer.calls = []
        return model
    }

    // MARK: Rules and decoding

    func testReadsTheSharedResponsesAndKeepsOnlyThePersonsOwnClaims() async throws {
        let api = StewardshipAPI(api: member().api)
        // A reviewer is also sent the claims of others.
        var list = try StubServer.fixture("resource-claim-list")
        let second = try XCTUnwrap(list.range(of: "fictional-shelter"))
        let applicant = try XCTUnwrap(list.range(of: owner, range: second.upperBound..<list.endIndex))
        list.replaceSubrange(applicant, with: "did:plc:fictionalstranger")
        answers["GET /api/organizations/resource-claims"] = (200, list)
        let claims = try await api.claims(of: owner)
        XCTAssertEqual(claims.map(\.status), ["pending", "approved"])
        XCTAssertEqual(claims.map(\.reason), [nil, "The fictional staff page confirms the link."])
        XCTAssertFalse(String(describing: claims).contains("Fictional authorization"))

        let stewardships = try await api.stewardships(libraryID)
        XCTAssertEqual(stewardships.map(\.status), ["due", "expired", "active"])
        let resources = try await api.resources(libraryID)
        XCTAssertEqual(resources.map(\.hasSteward), [true, true, true, false])
        XCTAssertTrue(StubServer.calls.contains {
            $0.path == "/api/organizations/stewardships?organizationId=\(libraryID)"
        })
    }

    func testADateOrStatusDecidesWhereAStewardshipStands() throws {
        let now = try XCTUnwrap(PublicTime.date("2026-11-20T00:00:00Z"))
        func standing(_ status: String, due: String = "2027-02-14T12:00:00.000Z") -> StewardshipStanding {
            Stewardship(id: "1", organizationId: libraryID, resourceUri: "", stewardDid: steward,
                        status: status, reconfirmDueAt: due).standing(now: now)
        }
        XCTAssertEqual(standing("active"), .current)
        XCTAssertEqual(standing("active", due: "2026-11-19T12:00:00.000Z"), .due)
        XCTAssertEqual(standing("due"), .due)
        XCTAssertEqual(standing("expired"), .expired)
        XCTAssertEqual(standing("revoked"), .revoked)
        XCTAssertEqual(standing("paused"), .unknown)
        XCTAssertEqual(standing("active", due: "soon"), .unknown)
    }

    func testEachRoleAndStatusOffersOnlyWhatTheServerAllows() {
        func item(_ status: String, organizationID: String? = nil) -> Stewardship {
            Stewardship(id: "1", organizationId: organizationID ?? libraryID, resourceUri: "",
                        stewardDid: steward, status: status, reconfirmDueAt: "")
        }
        for status in ["active", "due", "expired"] {
            XCTAssertTrue(organization("owner").canReconfirm(item(status), by: owner))
            XCTAssertTrue(organization("admin").canReconfirm(item(status), by: "did:plc:fictionaladmin"))
            XCTAssertTrue(organization("steward").canReconfirm(item(status), by: steward))
            XCTAssertFalse(organization("steward").canReconfirm(item(status), by: "did:plc:fictionalhelper"))
            XCTAssertFalse(organization("member").canReconfirm(item(status), by: steward))
            XCTAssertFalse(organization("keeper").canReconfirm(item(status), by: steward))
        }
        for status in ["revoked", "paused"] {
            XCTAssertFalse(organization("owner").canReconfirm(item(status), by: owner))
        }
        XCTAssertFalse(organization("owner").canReconfirm(item("active", organizationID: "other"), by: owner))
        let roles = ["owner", "admin", "steward", "member", "keeper"]
        XCTAssertEqual(roles.map { organization($0).canListResources }, [true, true, true, false, false])
        XCTAssertEqual(roles.map { OrganizationMember(memberDid: "d", role: $0).canSteward },
                       [true, true, true, false, false])
    }

    func testEveryRefusalAndStatusHasItsOwnWords() throws {
        struct Refusal: Decodable { let code: String }
        let refusals = try JSONDecoder().decode([String: Refusal].self,
            from: Data(try StubServer.fixture("stewardship-refusals").utf8))
        XCTAssertEqual(refusals.count, 13)
        for (name, refusal) in refusals {
            let words = StewardshipCopy.failure(refusal.code, assigning: name.hasPrefix("assign"))
            XCTAssertNotEqual(words, "member.failed", name)
        }
        XCTAssertEqual(StewardshipCopy.failure("SOMETHING_NEW"), "member.failed")
        XCTAssertEqual(StewardshipCopy.loadFailure("SOMETHING_NEW"), "stewardship.loadFailed")
        let statuses = ["pending", "approved", "denied", "revoked", "disputed"]
        XCTAssertEqual(Set(statuses.map(StewardshipCopy.status)).count, statuses.count)
    }

    // MARK: Claiming

    func testAClaimNeedsAnOrganizationTheyRunAndEvidenceOfTheRightLength() async throws {
        let model = await filledForm()
        // A member of the seed bank cannot claim for it.
        XCTAssertEqual(model.choices.map(\.id), [libraryID])
        XCTAssertEqual(model.organizationID, libraryID)
        for bad in ["", String(repeating: "a", count: 19), "  \(String(repeating: "a", count: 19))  ",
                    String(repeating: "a", count: 2001)] {
            model.evidence = bad
            XCTAssertFalse(model.canSubmit)
            await model.submit()
        }
        XCTAssertEqual(changes().count, 0)

        model.evidence = "  \(evidence) "
        answers[claiming] = (200, try StubServer.fixture("resource-claim-submitted"))
        StubServer.calls = []
        await model.submit()
        XCTAssertEqual(changes().first?.body as? [String: String], [
            "resourceUri": catalog + "fictional-food-shelf", "organizationId": libraryID, "evidence": evidence
        ])
        XCTAssertEqual(model.notice, "stewardship.submitted")
        XCTAssertEqual(model.evidence, "")
        XCTAssertFalse(model.formOpen)
        // The claim is read back from the server.
        XCTAssertEqual(StubServer.calls.last.map { route($0) }, "GET /api/organizations/resource-claims")
    }

    func testALostAnswerKeepsTheTextRepeatsTheKeyAndIsNotCalledSuccess() async throws {
        let model = await filledForm()
        await model.submit()
        XCTAssertEqual(model.notice, "member.offline")
        XCTAssertEqual(model.evidence, "  \(evidence) ")
        XCTAssertTrue(model.formOpen)

        answers[claiming] = (200, try StubServer.fixture("resource-claim-submitted"))
        await model.submit()
        XCTAssertEqual(keys().count, 2)
        XCTAssertEqual(keys().first, keys().last)
        XCTAssertEqual(model.notice, "stewardship.submitted")
    }

    func testARefusedClaimSaysWhy() async throws {
        for (name, words) in [("claimByMember", "stewardship.managerRequired"),
                              ("claimPending", "stewardship.pendingRefused"),
                              ("claimNotPublic", "stewardship.notPublic")] {
            let model = await filledForm()
            answers[claiming] = try refusal(name)
            await model.submit()
            XCTAssertEqual(model.notice, words, name)
            XCTAssertTrue(model.formOpen, name)
            XCTAssertFalse(model.taken, name)
        }
        let model = await filledForm()
        answers[claiming] = try refusal("claimTaken")
        await model.submit()
        XCTAssertEqual(model.notice, "stewardship.taken")
        XCTAssertTrue(model.taken)
        XCTAssertFalse(model.formOpen)
        XCTAssertEqual(model.evidence, "")
    }

    func testAnOrganizationWithAnOpenClaimIsNotOfferedAnother() async {
        let model = await filledForm("fictional-community-kitchen")
        XCTAssertEqual(model.claims?.map(\.status), ["pending"])
        XCTAssertTrue(model.manages)
        XCTAssertTrue(model.choices.isEmpty)
        await model.submit()
        XCTAssertEqual(changes().count, 0)
    }

    func testClosingTheFormOrEndingTheSessionDropsWhatWasWritten() async throws {
        let model = await filledForm()
        model.closeForm()
        XCTAssertEqual(model.evidence, "")

        await model.openForm()
        model.evidence = evidence
        answers[claiming] = (200, try StubServer.fixture("resource-claim-submitted"))
        meanwhile[claiming] = { self.token = nil }
        await model.submit()
        XCTAssertNil(model.claims)
        XCTAssertNil(model.organizations)
        XCTAssertEqual(model.evidence, "")
        XCTAssertEqual(model.notice, "auth.expired")
    }

    // MARK: Listings and claims

    func testReadsOnlyWhatTheRoleAllows() async throws {
        let expected = ["owner": ["members", "resources", "stewardships"],
                        "steward": ["resources", "stewardships"],
                        "member": ["stewardships"],
                        "keeper": ["stewardships"]]
        for (role, reads) in expected {
            let model = try await openedLibrary(role: role)
            await model.reload()
            let read = StubServer.calls.map { route($0).components(separatedBy: "/").last ?? "" }
                .filter { ["members", "resources", "stewardships"].contains($0) }
            XCTAssertEqual(read.sorted(), reads, role)
            XCTAssertEqual(model.holdings?.stewardships.count, 3, role)
            XCTAssertEqual(model.claims?.count, 3, role)
        }
    }

    func testReconfirmingRepeatsTheKeyUntilItSucceeds() async throws {
        let model = try await openedLibrary()
        let item = try XCTUnwrap(model.holdings?.stewardships.first)
        await model.reconfirm(item)
        XCTAssertEqual(model.notice,
                       StewardshipNotice(place: .stewardship(item.id), message: "member.offline"))
        XCTAssertNotNil(model.holdings)

        answers[reconfirming] = (200, try StubServer.fixture("stewardship-saved"))
        await model.reconfirm(item)
        XCTAssertEqual(changes().last?.body as? [String: String],
                       ["organizationId": libraryID, "stewardshipId": item.id])
        XCTAssertEqual(keys()[0], keys()[1])
        XCTAssertEqual(model.notice?.message, "stewardship.reconfirmed")

        await model.reconfirm(item)
        XCTAssertNotEqual(keys()[1], keys()[2])
    }

    func testARefusedReconfirmationOrAssignmentIsNotReportedAsDone() async throws {
        for (name, words) in [("reconfirmByOtherSteward", "stewardship.reconfirmForbidden"),
                              ("reconfirmByMember", "organizations.roleForbidden"),
                              ("reconfirmRevoked", "stewardship.gone")] {
            let model = try await openedLibrary()
            answers[reconfirming] = try refusal(name)
            await model.reconfirm(try XCTUnwrap(model.holdings?.stewardships.first))
            XCTAssertEqual(model.notice?.message, words, name)
        }
        for (name, words) in [("assignBySteward", "organizations.roleForbidden"),
                              ("assignToMember", "stewardship.stewardRequired"),
                              ("assignOutsidersListing", "stewardship.membersRequired")] {
            let model = try await openedLibrary()
            model.resourceURI = try XCTUnwrap(model.holdings?.resources.last?.uri)
            model.stewardDID = steward
            answers[assigning] = try refusal(name)
            await model.assign()
            XCTAssertEqual(model.notice, StewardshipNotice(place: .assign, message: words), name)
            XCTAssertEqual(model.stewardDID, steward, name)
        }
    }

    func testOnlyAnOwnerOrAdminAssignsAndOnlyToSomeoneWhoMayLookAfterIt() async throws {
        for role in ["steward", "member", "keeper"] {
            let model = try await openedLibrary(role: role, as: "did:plc:fictionalhelper")
            await model.reconfirm(try XCTUnwrap(model.holdings?.stewardships.first))
            model.resourceURI = "\(catalog)fictional-food-shelf"
            model.stewardDID = steward
            await model.assign()
            XCTAssertEqual(changes().count, 0, role)
        }
        let model = try await openedLibrary()
        XCTAssertEqual(model.stewards.map(\.role), ["owner", "admin", "steward"])
        let listing = try XCTUnwrap(model.holdings?.resources.last?.uri)
        model.resourceURI = listing
        model.stewardDID = "did:plc:fictionalmember"
        await model.assign()
        XCTAssertEqual(changes().count, 0)

        model.stewardDID = steward
        answers[assigning] = (200, try StubServer.fixture("stewardship-saved"))
        await model.assign()
        XCTAssertEqual(changes().last?.body as? [String: String],
                       ["organizationId": libraryID, "resourceUri": listing, "stewardDid": steward])
        XCTAssertEqual(model.resourceURI, "")
        XCTAssertEqual(model.notice, StewardshipNotice(place: .assign, message: "stewardship.assigned"))
    }

    func testARefusedReadOffersNothingAndOfflineKeepsWhatWasShown() async throws {
        let model = try await openedLibrary()
        answers["GET /api/organizations/mine"] = nil
        await model.reload()
        XCTAssertNotNil(model.holdings)
        XCTAssertEqual(model.loadFailure, "member.offline")

        answers["GET /api/organizations/mine"] = try mine(role: "owner")
        answers["GET /api/organizations/stewardships"] = try refusal("outsider")
        await model.reload()
        XCTAssertNil(model.holdings)
        XCTAssertEqual(model.loadFailure, "organizations.membershipGone")
    }

    func testAnswersThatArriveAfterSignOutShowNothing() async throws {
        let model = try await openedLibrary()
        meanwhile["GET /api/organizations/resources"] = { self.token = nil }
        await model.reload()
        XCTAssertNil(model.organizations)
        XCTAssertNil(model.claims)
        XCTAssertNil(model.holdings)
        XCTAssertEqual(model.notice?.message, "auth.expired")
    }
}
