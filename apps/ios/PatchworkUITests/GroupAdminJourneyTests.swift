import XCTest

/// A group's owner deciding who belongs to it, against the shared group fixtures served in place of the API.
final class GroupAdminJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var groups: AdminFixtures!

    private let pantry = "22222222-2222-4222-8222-222222222222"

    override func setUpWithError() throws {
        continueAfterFailure = false
        groups = AdminFixtures()
        server = FixtureServer()
        server.feature = { [groups] method, path, _ in groups?.answer(method, path) }
        server.skipConsent()
        try server.start()
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        openAccountTab(app)
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    func testAJoinRequestIsApprovedAndAnInvitationMadeAndRevoked() {
        let app = openPantry()
        app.tap("groups.approve.99999999-9999-4999-8999-999999999999", toSee: "groups.noRequests")

        app.type("invitee.example.test\n", into: "groups.invitee")
        let lookup = app.reach("groups.lookup")
        wait(for: "label == 'Found invitee.example.test.'", on: lookup)
        app.tap("groups.invite", toSee: "groups.notice.invite")
        XCTAssertEqual(app.reach("groups.code").label, "fictional-group-invitation-token-000000000000")
        XCTAssertTrue(app.reach("groups.share").exists)

        let revoke = "groups.revoke.bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        app.reach(revoke).tap()
        XCTAssertTrue(app.alerts["Revoke the invitation for erin.example.test?"].waitForExistence(timeout: 10))
        app.alerts.buttons["Revoke invitation"].tap()
        XCTAssertTrue(app.element("groups.noOutgoing").waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertEqual(groups.changes, ["/groups/join-decisions", "/groups/invitations", "/groups/invitation-revocations"])
        XCTAssertEqual(server.violations, [])
    }

    func testRemovingAMemberAndHandingOverOwnershipAskFirst() {
        let app = openPantry()
        app.tap("groups.person.did:plc:carol", toSee: "groups.remove.did:plc:carol")
        app.reach("groups.remove.did:plc:carol").tap()
        XCTAssertTrue(app.alerts["Remove carol.example.test?"].waitForExistence(timeout: 10))
        app.alerts.buttons["Cancel"].tap()
        XCTAssertEqual(groups.changes, [])
        app.reach("groups.remove.did:plc:carol").tap()
        XCTAssertTrue(app.alerts.buttons["Remove member"].waitForExistence(timeout: 10))
        app.alerts.buttons["Remove member"].tap()
        wait(for: "exists == false", on: app.element("groups.person.did:plc:carol"))

        app.tap("groups.person.did:plc:bob", toSee: "groups.transfer.did:plc:bob")
        app.reach("groups.transfer.did:plc:bob").tap()
        let question = app.alerts["Make bob.example.test the owner?"]
        XCTAssertTrue(question.waitForExistence(timeout: 10))
        let loses = NSPredicate(format: "label CONTAINS 'You will become a moderator.'")
        XCTAssertTrue(question.staticTexts.matching(loses).firstMatch.exists, app.debugDescription)
        app.alerts.buttons["Transfer ownership"].tap()
        // As a moderator there is nothing left to do about the new owner.
        wait(for: "exists == false", on: app.element("groups.transfer.did:plc:bob"))
        XCTAssertEqual(groups.changes, ["/groups/member-removals", "/groups/ownership-transfers"])
        XCTAssertEqual(server.violations, [])
    }

    func testARefusalAfterTheRoleChangedClosesTheActionsInSpanish() {
        groups.losesRole = true
        let app = openPantry(language: "es", region: "es_US")
        app.tap("groups.person.did:plc:carol", toSee: "groups.remove.did:plc:carol")
        app.reach("groups.remove.did:plc:carol").tap()
        XCTAssertTrue(app.alerts["¿Eliminar a carol.example.test?"].waitForExistence(timeout: 10))
        app.alerts.buttons["Eliminar miembro"].tap()

        let notice = app.element("groups.notice.members")
        XCTAssertTrue(notice.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertEqual(notice.label,
                       "Solo la persona propietaria o un moderador puede hacer eso. Puede que tu rol haya cambiado.")
        wait(for: "exists == false", on: app.element("groups.remove.did:plc:carol"))
        XCTAssertFalse(app.element("groups.approve.99999999-9999-4999-8999-999999999999").exists)
        XCTAssertFalse(app.element("groups.invitee").exists)
        XCTAssertEqual(server.violations, [])
    }

    private func wait(for condition: String, on element: XCUIElement, file: StaticString = #filePath,
                      line: UInt = #line) {
        let met = XCTNSPredicateExpectation(predicate: NSPredicate(format: condition), object: element)
        XCTAssertEqual(XCTWaiter().wait(for: [met], timeout: 10), .completed, condition, file: file, line: line)
    }

    /// By position, because its title follows the language.
    private func openAccountTab(_ app: XCUIApplication) {
        let account = app.tabBars.buttons.element(boundBy: 1)
        XCTAssertTrue(account.waitForExistence(timeout: 30))
        account.tap()
    }

    private func openPantry(language: String = "en", region: String = "en_US") -> XCUIApplication {
        let app = XCUIApplication.launched(language: language, region: region, options: ["-appLanguage", "system"])
        openAccountTab(app)
        // An earlier test that failed can leave a session in the Keychain.
        if !app.element("auth.start").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        app.signIn()
        app.tap("groups.open", toSee: "groups.refresh")
        app.tap("groups.group.\(pantry)", toSee: "groups.members.\(pantry)")
        app.tap("groups.members.\(pantry)", toSee: "groups.admin.refresh")
        return app
    }
}

/// One fictional group behind the server, owned by the signed-in account.
private final class AdminFixtures {
    /// The server answers on its own queue and the test reads on the main one.
    private let lock = NSLock()
    private var posted: [String] = []
    private var losing = false

    /// The paths of the changes that were asked for.
    var changes: [String] { lock.withLock { posted } }
    /// This person stops being the owner before their change arrives, so it is refused.
    var losesRole: Bool {
        get { lock.withLock { losing } }
        set { lock.withLock { losing = newValue } }
    }

    func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        lock.withLock { () -> (Int, [String: Any])? in
            if method == "POST" { posted.append(path) }
            switch (method, path) {
            case ("GET", "/groups"):
                return (200, mine())
            case ("GET", "/groups/join-requests"):
                // The second request is another group's in the fixture, so it is moved to this one.
                var requests = Self.fixture("group-join-requests")["requests"] as? [[String: Any]] ?? []
                requests[1]["groupId"] = "22222222-2222-4222-8222-222222222222"
                if posted.contains("/groups/join-decisions") { requests.removeLast() }
                return (200, ["requests": requests])
            case ("GET", "/identity/handles"):
                let names = ["bob", "carol", "dana", "erin"]
                let handles = Dictionary(uniqueKeysWithValues: names.map { ("did:plc:\($0)", "\($0).example.test") })
                return (200, ["handles": handles])
            case ("GET", "/identity/resolve"):
                return (200, Self.fixture("identity-resolve"))
            case ("POST", "/groups/invitations"):
                return (201, Self.fixture("group-invitation-created"))
            case ("POST", "/groups/member-removals") where losing:
                return (403, ["error": ["code": "GROUP_MODERATOR_REQUIRED", "message": "Fictional"]])
            case ("POST", "/groups/join-decisions"), ("POST", "/groups/invitation-revocations"),
                 ("POST", "/groups/member-removals"), ("POST", "/groups/ownership-transfers"):
                return (200, [:])
            default:
                return nil
            }
        }
    }

    /// The group as it is after the changes so far.
    private func mine() -> [String: Any] {
        var mine = Self.fixture("group-admin-mine")
        guard var group = (mine["groups"] as? [[String: Any]])?.first,
              var members = group["members"] as? [[String: Any]] else { return mine }
        if posted.contains("/groups/invitation-revocations") { mine["outgoingInvitations"] = [[String: Any]]() }
        if posted.contains("/groups/member-removals") {
            if losing {
                group["actorRole"] = "member"
            } else {
                members.removeAll { $0["did"] as? String == "did:plc:carol" }
            }
        }
        if posted.contains("/groups/ownership-transfers") {
            group["actorRole"] = "moderator"
            members[0]["role"] = "moderator"
            members[1]["role"] = "owner"
        }
        group["members"] = members
        mine["groups"] = [group]
        return mine
    }

    /// Read from the checkout: the simulator shares this machine's files. The server signs in another account.
    private static func fixture(_ name: String) -> [String: Any] {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../../packages/mobile-contracts/fixtures/\(name).json").standardizedFileURL
        let text = ((try? String(contentsOf: file, encoding: .utf8)) ?? "")
            .replacingOccurrences(of: "did:plc:alice", with: "did:plc:fixture")
        return (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] ?? [:]
    }
}
