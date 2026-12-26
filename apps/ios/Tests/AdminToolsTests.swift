import XCTest
@testable import PatchworkCore

/// Invitations, provider links and donations, with the answers that the server's contract test is bound to.
@MainActor
final class AdminToolsTests: XCTestCase {
    private final class Lock: DeviceLock {
        var secure = true
        var unlocks = true
        var asked = 0
        /// Runs while the phone's prompt is open.
        var during: () -> Void = {}

        func unlock(reason: String) async -> Bool {
            asked += 1
            during()
            return unlocks
        }
        func cancel() {}
    }

    private typealias Object = [String: Any]

    private let lock = Lock()
    private var time = ContinuousClock.now
    /// The server's next answers, in order. Without one it cannot be reached.
    private var answers: [(Int, Object)?] = []
    private let first = "00000000-0000-4000-8000-000000000001"

    override func setUp() async throws {
        StubServer.calls = []
        StubServer.answer = { [unowned self] _ in
            guard !answers.isEmpty, let (status, body) = answers.removeFirst() else {
                throw URLError(.networkConnectionLost)
            }
            return (status, String(decoding: try JSONSerialization.data(withJSONObject: body), as: UTF8.self))
        }
    }

    // MARK: Steps

    private func fixture(_ name: String) throws -> Object {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(StubServer.fixture("admin-tools-" + name).utf8)) as? Object)
    }

    private func part(_ name: String, of file: String) throws -> Object { try XCTUnwrap(fixture(file)[name] as? Object) }

    private func ok(_ body: Object) -> (Int, Object)? { (200, body) }

    private func refusal(_ name: String) throws -> (Int, Object)? {
        let refusal = try part(name, of: "refusals")
        return (try XCTUnwrap(refusal["status"] as? Int), ["error": ["code": refusal["code"], "message": "private canary"]])
    }

    /// A list of the shared fixtures with one entry changed, or left out when `changes` is nil.
    private func list(_ file: String, _ key: String, _ index: Int, _ changes: Object?) throws -> Object {
        var entries = try XCTUnwrap(fixture(file)[key] as? [Object])
        if let changes { entries[index].merge(changes) { $1 } } else { entries.remove(at: index) }
        return [key: entries]
    }

    private func invitations(first changes: Object?) throws -> Object {
        try list("invitations", "invitations", 0, changes)
    }

    private func recipients(_ index: Int, _ changes: Object) throws -> Object {
        try list("payment-recipients", "recipients", index, changes)
    }

    private func tool<Item: AdminItem>(_ list: @escaping (AdminToolsAPI) async throws -> [Item]) -> AdminToolModel<Item> {
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: {})
        return AdminToolModel(member: Member(did: "did:plc:fixture", api: api), web: web,
                              gate: UnlockGate(lock: lock, now: { self.time }), list: list)
    }

    private let web = URL(string: "https://patchwork.example")!

    private var api: AdminToolsAPI {
        AdminToolsAPI(api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}), web: web)
    }

    private func invites(_ list: Object? = nil) async throws -> AdminToolModel<InvitationLink> {
        answers = [ok(try list ?? fixture("invitations"))]
        let model = tool { try await $0.invitations() }
        await model.start()
        StubServer.calls = []
        return model
    }

    private func donations() async throws -> AdminToolModel<DonationRecipient> {
        answers = [ok(try fixture("payment-recipients"))]
        let model = tool { try await $0.recipients() }
        await model.start()
        StubServer.calls = []
        return model
    }

    private func go<Item>(_ model: AdminToolModel<Item>, _ act: AdminAct, _ next: (Int, Object)?...) async {
        answers = next
        model.ask(act)
        await model.confirm(unlock: "Fictional reason")
    }

    private func entry<Item>(_ model: AdminToolModel<Item>, _ index: Int) throws -> Item {
        try XCTUnwrap(model.items)[index]
    }

    /// Opens the decision about the recipient at `index`, which reads the list again, and writes a reason.
    private func decide(_ model: AdminToolModel<DonationRecipient>, _ index: Int, _ reason: String,
                        reading list: Object? = nil) async throws -> AdminAct {
        answers = [ok(try list ?? fixture("payment-recipients"))]
        await model.choose(try entry(model, index))
        model.edit { $0.reason = " \(reason) " }
        StubServer.calls = []
        return try XCTUnwrap(model.form.decision)
    }

    private func assertEmpty<Item>(_ model: AdminToolModel<Item>, line: UInt = #line) {
        XCTAssertNil(model.items, line: line)
        XCTAssertNil(model.secret, line: line)
        XCTAssertNil(model.asking, line: line)
        XCTAssertNil(model.lost, line: line)
        XCTAssertNil(model.notice, line: line)
        XCTAssertEqual(model.form, AdminForm(), line: line)
    }

    // MARK: On the wire

    func testEveryRequestIsTheOneTheServerWasTestedWith() async throws {
        func sent(_ path: String, _ request: String, line: UInt = #line) throws {
            let call = try XCTUnwrap(StubServer.calls.last, line: line)
            XCTAssertEqual("\(call.method) \(call.path)", "POST /api" + path, line: line)
            XCTAssertEqual(call.body as NSDictionary, try part(request, of: "requests") as NSDictionary, line: line)
        }
        let requests = try fixture("requests")
        func text(_ request: String, _ field: String) throws -> String {
            try XCTUnwrap((requests[request] as? Object)?[field] as? String)
        }
        answers = [ok(try fixture("invitations")), ok(try fixture("provider-links")),
                   ok(try fixture("payment-recipients"))]
        let invitation = try await api.invitations()[0]
        let link = try await api.links(text("createLink", "resourceUri"))[0]
        let recipients = try await api.recipients()

        let created = try fixture("invitation-created")
        answers = [(201, created)]
        var answer = try await api.perform(.createInvitation(hours: 24))
        XCTAssertEqual(answer, .made(OneTimeAddress(id: first, url: try XCTUnwrap(created["url"] as? String))))
        try sent("/admin/signup-invitations", "createInvitation")

        answers = [ok(try fixture("provider-link-created"))]
        answer = try await api.perform(.createLink(listing: text("createLink", "resourceUri"),
                                                   recipient: text("createLink", "recipient"),
                                                   page: text("createLink", "recipientUrl")))
        let address = "https://patchwork.example/confirm-listing#token=" + String(repeating: "0", count: 64)
        XCTAssertEqual(answer, .made(OneTimeAddress(id: first, url: address)))
        try sent("/resource-corrections/links", "createLink")

        let decisions: [(AdminAct, String, String, String)] = [
            (.revokeInvitation(invitation), "invitationRevoked", "/admin/signup-invitations/revoke", "revokeInvitation"),
            (.revokeLink(link), "linkRevoked", "/resource-corrections/links/revoke", "revokeLink"),
            (.suspend(recipients[1], reason: try text("suspend", "reason")), "suspended",
             "/moderation/payment-recipients/suspend", "suspend"),
            (.restore(recipients[0], reason: try text("restore", "reason")), "restored",
             "/moderation/payment-recipients/restore", "restore")
        ]
        for (act, decided, path, request) in decisions {
            answers = [ok(try part(decided, of: "decided"))]
            answer = try await api.perform(act)
            XCTAssertEqual(answer, .done, request)
            try sent(path, request)
        }
    }

    func testListsAreReadAsTheServerSendsThem() async throws {
        answers = [ok(try fixture("invitations")), ok(try fixture("provider-links")),
                   ok(try recipients(1, ["status": "from-a-newer-server"]))]
        let invitations = try await api.invitations()
        XCTAssertEqual(invitations.map(\.status), [.active, .active, .revoked, .expired])
        XCTAssertEqual(invitations.map(\.signups), [0, 2, 1, 0])
        XCTAssertEqual(invitations.map(\.open), [true, true, false, false])

        let links = try await api.links("at://did:plc:fictional/app.patchwork.directory.resource/one")
        XCTAssertTrue(StubServer.calls[1].path.hasPrefix("/api/resource-corrections/links?resourceUri=at"))
        XCTAssertEqual(links.map(\.status), ProviderLink.Status.allCases.filter { $0 != .unknown })
        XCTAssertEqual(links.map(\.open), [true, true, false, false, false])

        let recipients = try await api.recipients()
        XCTAssertEqual(recipients[0].reason, "A fictional report needs review.")
        XCTAssertEqual(recipients[0].monthlyGifts, 1)
        XCTAssertEqual(recipients[1].status, .unknown)
        XCTAssertNil(recipients[1].decision("Fictional"))
    }

    func testOnlyAdministratorsSeeInvitations() async throws {
        for (role, administers) in [("user", false), ("moderator", false), ("admin", true), ("super_admin", true)] {
            let body = try StubServer.fixture("native-auth-current")
                .replacingOccurrences(of: #""user""#, with: "\"\(role)\"")
            StubServer.answer = { _ in (200, body) }
            let identity = try await AuthAPI(http: StubServer.http()).identity(token: "session", refresh: false)
            XCTAssertEqual(identity.administers, administers, role)
        }
    }

    // MARK: An address that is shown once

    func testANewAddressIsKeptOnlyWhileItWorksAndTheScreenIsOpen() async throws {
        let model = try await invites(invitations(first: nil))
        model.ask(.createInvitation(hours: 24))
        XCTAssertEqual(StubServer.calls.count, 0, "Nothing leaves before it is confirmed")
        model.cancel()
        let made: (Int, Object)? = (201, try fixture("invitation-created"))
        await go(model, .createInvitation(hours: 24), made, ok(try fixture("invitations")))
        XCTAssertEqual(model.notice, .done)
        let secret = try XCTUnwrap(model.secret)
        XCTAssertEqual(lock.asked, 1)
        var dumped = "\(secret) \(String(reflecting: model)) \(try entry(model, 0)) \(AdminAnswer.made(secret))"
        dump(model, to: &dumped)
        XCTAssertFalse(dumped.contains("fictional"))

        // Taking it back makes the address worthless, even when the list cannot be read. The last unlock still counts.
        time += UnlockGate.window
        let revoked = ok(try part("invitationRevoked", of: "decided"))
        await go(model, .revokeInvitation(try entry(model, 0)), revoked, nil)
        XCTAssertNil(model.secret)
        XCTAssertEqual(lock.asked, 1)

        // Someone else took it back.
        answers = [ok(try fixture("invitations"))]
        await model.refresh()
        time += .seconds(1)
        await go(model, .createInvitation(hours: 1), made, ok(try fixture("invitations")))
        XCTAssertEqual(lock.asked, 2)
        XCTAssertNotNil(model.secret)
        answers = [ok(try invitations(first: ["status": "revoked"]))]
        await model.refresh()
        XCTAssertNil(model.secret)

        await go(model, .createInvitation(hours: 1), made, ok(try fixture("invitations")))
        XCTAssertNotNil(model.secret)
        model.leave()
        assertEmpty(model)
    }

    func testALostAnswerToACreateIsNeverRepeatedOrGuessed() async throws {
        let model = try await invites(invitations(first: nil))
        // The list cannot be read either.
        await go(model, .createInvitation(hours: 24), nil, nil)
        XCTAssertEqual(model.notice, .unanswered)
        XCTAssertEqual(model.failure?.code, "OFFLINE")
        XCTAssertEqual(StubServer.calls.map(\.method), ["POST", "GET"])
        model.ask(.createInvitation(hours: 24))
        XCTAssertNil(model.asking)

        answers = [ok(try fixture("invitations"))]
        await model.refresh()
        XCTAssertEqual(StubServer.calls.map(\.method), ["POST", "GET", "GET"])
        XCTAssertEqual(model.notice, .maybeMade)
        XCTAssertEqual(model.fresh, [first])
        XCTAssertNil(model.secret)
        XCTAssertTrue(model.ready)
    }

    /// The server made it, but this app cannot read the address.
    func testAnUnreadableAnswerCountsAsLost() async throws {
        let model = try await invites()
        await go(model, .createInvitation(hours: 24), (201, try fixture("invitation-created")),
                 ok(try fixture("invitations")))
        XCTAssertNotNil(model.secret)
        await go(model, .createInvitation(hours: 24), (201, [:]), ok(try fixture("invitations")))
        XCTAssertEqual(model.notice, .maybeMade)
        XCTAssertNil(model.secret, "The earlier address must not look like the lost one")
        XCTAssertEqual(model.fresh, [])
    }

    func testALostRevocationIsSettledByTheList() async throws {
        for (list, notice) in [(try fixture("invitations"), AdminNotice.notYet),
                               (try invitations(first: nil), .unsure),
                               (try invitations(first: ["status": "expired"]), .unsure),
                               (try invitations(first: ["status": "revoked"]), .done)] {
            let model = try await invites()
            await go(model, .revokeInvitation(try entry(model, 0)), nil, ok(list))
            XCTAssertEqual(model.notice, notice)
        }
    }

    func testARefusedLinkKeepsWhatWasTyped() async throws {
        let links = ok(try fixture("provider-links"))
        answers = [links]
        let model = tool { try await $0.links("at://fictional") }
        await model.start()
        model.edit { ($0.recipient, $0.page) = ("ab", "pantry.example") }
        XCTAssertFalse(model.form.recipientValid || model.form.pageValid)
        model.edit { ($0.recipient, $0.page) = (" office@pantry.example ", "https://pantry.example/contact") }
        XCTAssertTrue(model.form.recipientValid && model.form.pageValid)
        for name in ["listingClaimed", "listingNotFound", "invalidLink"] {
            await go(model, model.form.link(for: "at://fictional"), try refusal(name), links)
            XCTAssertEqual(model.notice, .refused)
            XCTAssertEqual(model.refusal?.code, try part(name, of: "refusals")["code"] as? String)
        }
        XCTAssertEqual(StubServer.calls.last { $0.method == "POST" }?.body["recipient"] as? String, "office@pantry.example")
        XCTAssertEqual(model.form.recipient, " office@pantry.example ")
        XCTAssertNil(model.secret)
    }

    // MARK: Donations

    func testASuspensionNeedsAReasonAndAConfirmation() async throws {
        let model = try await donations()
        answers = [ok(try recipients(1, ["activeMonthlyGifts": 3]))]
        await model.choose(try entry(model, 1))
        XCTAssertFalse(model.form.reasonValid)
        model.edit { $0.reason = String(repeating: "a", count: 2001) }
        XCTAssertFalse(model.form.reasonValid)
        model.edit { $0.reason = "Fictional reason" }
        let act = try XCTUnwrap(model.form.decision)
        guard case .suspend(let recipient, _) = act else { return XCTFail("Not a suspension") }
        XCTAssertEqual(recipient.monthlyGifts, 3, "The number is the one read when the decision was opened")

        lock.unlocks = false
        await go(model, act)
        XCTAssertEqual(model.notice, .notUnlocked)
        XCTAssertEqual(StubServer.calls.count, 1, "Only the list was read")
        XCTAssertEqual(model.form.reason, "Fictional reason")

        lock.unlocks = true
        var decided = try part("suspended", of: "decided")
        decided["recipient"] = (decided["recipient"] as? Object)?.merging(["suspensionReason": "Fictional reason"]) { $1 }
        await go(model, act, ok(decided), ok(try fixture("payment-recipients")))
        XCTAssertEqual(model.notice, .done)
        XCTAssertEqual(model.form, AdminForm())
    }

    /// The server answers a second suspension like the first, but keeps the first reason.
    func testAnEarlierSuspensionIsNotTakenForThisOne() async throws {
        let model = try await donations()
        let act = try await decide(model, 1, "Fictional reason")
        await go(model, act, ok(try part("alreadySuspended", of: "decided")), ok(try fixture("payment-recipients")))
        XCTAssertEqual(model.notice, .alreadySuspended)
        XCTAssertEqual(model.form, AdminForm())
    }

    /// What was written for a suspension must not go out with a restoration.
    func testADecisionIsClearedWhenItsOppositeBecamePossible() async throws {
        let model = try await donations()
        answers = [ok(try recipients(1, ["status": "suspended", "suspensionReason": "Another fictional reason."]))]
        await model.choose(try entry(model, 1))
        XCTAssertNil(model.form.target)
        XCTAssertEqual(model.notice, .changed)

        let act = try await decide(model, 0, "Resolved.")
        await go(model, act, try refusal("notSuspended"), ok(try recipients(0, ["status": "active"])))
        XCTAssertEqual(model.refusal?.code, "PAYMENT_RECIPIENT_NOT_SUSPENDED")
        XCTAssertEqual(model.notice, .refused)
        XCTAssertEqual(model.form, AdminForm())
    }

    func testALostDecisionIsSettledOnlyAsFarAsTheListTells() async throws {
        let mine = "Fictional reason", later = "2026-11-03T12:00:00.000Z"
        let cases: [(Int, Object, AdminNotice)] = [
            (1, ["status": "suspended", "suspensionReason": mine, "updatedAt": later], .done),
            (1, ["status": "suspended", "suspensionReason": "Another.", "updatedAt": later], .alreadySuspended),
            (1, ["updatedAt": later], .unsure),
            (1, [:], .notYet),
            (0, ["status": "active", "updatedAt": later], .unsure),
            (0, [:], .notYet)
        ]
        for (index, changes, notice) in cases {
            let model = try await donations()
            let act = try await decide(model, index, mine)
            await go(model, act, nil, ok(try recipients(index, changes)))
            XCTAssertEqual(model.notice, notice, "\(index) \(changes)")
            if notice == .notYet { XCTAssertEqual(model.form.reason, " \(mine) ") }
        }
    }

    // MARK: When it is not possible

    func testAServerWithoutPaymentsIsNotAnEmptyList() async throws {
        answers = [try refusal("paymentsOff")]
        let model = tool { try await $0.recipients() }
        await model.start()
        XCTAssertEqual(model.failure?.code, "PAYMENTS_UNAVAILABLE")
        XCTAssertNil(model.items)
        XCTAssertFalse(model.ready)

        // Switched off between the list and the decision: nothing was changed, so nothing is in doubt.
        answers = [ok(try fixture("payment-recipients"))]
        await model.refresh()
        let act = try await decide(model, 1, "Fictional reason")
        await go(model, act, try refusal("paymentsOff"), try refusal("paymentsOff"))
        XCTAssertEqual(model.notice, .refused)
        XCTAssertNil(model.lost)
        XCTAssertNil(model.items)
    }

    func testARefusedRoleClearsEverything() async throws {
        for name in ["notAnAdmin", "notAReviewer", "notAModerator"] {
            let model = try await invites()
            await go(model, .createInvitation(hours: 24), (201, try fixture("invitation-created")),
                     ok(try fixture("invitations")))
            XCTAssertNotNil(model.secret)
            await go(model, .createInvitation(hours: 24), try refusal(name))
            XCTAssertTrue(model.denied, name)
            assertEmpty(model)
        }
    }

    func testNothingIsSentWithoutAPasscodeOrAfterLeaving() async throws {
        let model = try await invites()
        lock.secure = false
        await go(model, .createInvitation(hours: 24))
        XCTAssertEqual(model.notice, .noPasscode)
        lock.secure = true
        lock.during = { model.leave() }
        await go(model, .createInvitation(hours: 24))
        XCTAssertEqual(lock.asked, 1)
        XCTAssertEqual(StubServer.calls.count, 0)
        assertEmpty(model)
    }
}
