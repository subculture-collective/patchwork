import XCTest

/// Groups as a signed-in member, against the shared group fixtures served in place of the API.
final class GroupsJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var groups: GroupFixtures!

    override func setUpWithError() throws {
        continueAfterFailure = false
        groups = GroupFixtures()
        server = FixtureServer()
        server.feature = { [groups] in groups?.answer($0, $1, $2) }
        server.skipConsent()
        try server.start()
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        openAccount(app)
        if app.descendants(matching: .any)["auth.logout"].firstMatch.waitForExistence(timeout: 10) {
            app.tap("auth.logout", toSee: "auth.start")
        }
        server.stop()
    }

    func testAnApplicationIsSentAndWithdrawn() {
        let app = openGroups()
        let link = app.reach("groups.link")
        link.tap()
        link.typeText("https://patchwork.example.test/groups?group=33333333-3333-4333-8333-333333333333\n")
        XCTAssertEqual(app.reach("groups.found").label, "Fictional garden")
        let introduction = app.reach("groups.introduction")
        introduction.tap()
        introduction.typeText("I can help on Saturdays.")
        app.tap("groups.apply", toSee: "groups.pending")

        let application = "groups.application.77777777-7777-4777-8777-777777777777"
        XCTAssertTrue(find(application, in: app).label.contains("Awaiting a moderator"))
        // Another applicant's request in the same answer is not shown.
        XCTAssertFalse(app.descendants(matching: .any)["groups.application.99999999-9999-4999-8999-999999999999"].exists)
        app.tap("groups.withdraw.77777777-7777-4777-8777-777777777777", toSee: "groups.notice.applications")
        XCTAssertTrue(find(application, in: app).label.contains("Withdrawn."))
        XCTAssertFalse(app.buttons["groups.withdraw.77777777-7777-4777-8777-777777777777"].exists)
        XCTAssertEqual(server.violations, [])
    }

    func testAnInvitationIsAccepted() {
        let app = openGroups()
        let field = app.reach("groups.token")
        field.tap()
        field.typeText("fictional-group-invitation-token-000000000000\n")
        app.tap("groups.accept", toSee: "groups.notice.invitation")
        let joined = find("groups.group.44444444-4444-4444-8444-444444444444", in: app)
        XCTAssertTrue(joined.label.contains("Fictional tool library"), joined.label)
        XCTAssertFalse(app.descendants(matching: .any)["groups.invitation.66666666-6666-4666-8666-666666666666"].exists)
        XCTAssertEqual(server.violations, [])
    }

    func testAGroupThatIsNotAvailableInSpanish() {
        groups.hidesDetails = true
        let app = openGroups(language: "es", region: "es_US")
        let link = app.reach("groups.link")
        link.tap()
        link.typeText("00000000-0000-4000-8000-000000000000\n")
        XCTAssertEqual(app.reach("groups.notice.link").label, "Este grupo no está disponible.")
        XCTAssertFalse(app.descendants(matching: .any)["groups.found"].exists)
        XCTAssertEqual(server.violations, [])
    }

    private func openAccount(_ app: XCUIApplication) {
        let account = app.tabBars.buttons.element(boundBy: 1)
        XCTAssertTrue(account.waitForExistence(timeout: 30))
        account.tap()
    }

    private func openGroups(language: String = "en", region: String = "en_US") -> XCUIApplication {
        let app = XCUIApplication.launched(language: language, region: region, options: ["-appLanguage", "system"])
        openAccount(app)
        let handle = app.textFields["auth.handle"]
        XCTAssertTrue(handle.waitForExistence(timeout: 30), app.debugDescription)
        handle.tap()
        handle.typeText("member.example.test")
        // A tap can be lost while the keyboard is moving. The button is disabled, or gone, once sign-in starts.
        let start = app.descendants(matching: .any)["auth.start"].firstMatch
        var started = false
        for _ in 0..<3 where !started {
            app.reach("auth.start").tap()
            let deadline = Date().addingTimeInterval(5)
            while !started && Date() < deadline { started = (try? start.snapshot())?.isEnabled != true }
        }
        XCTAssertTrue(app.descendants(matching: .any)["groups.open"].firstMatch.waitForExistence(timeout: 60),
                      app.debugDescription)
        app.tap("groups.open", toSee: "groups.refresh")
        return app
    }

    /// Like `reach`, for a row that may be above what is on screen.
    private func find(_ identifier: String, in app: XCUIApplication) -> XCUIElement {
        let element = app.descendants(matching: .any)[identifier].firstMatch
        for _ in 0..<6 where !(element.exists && element.isHittable) { app.swipeDown(velocity: .slow) }
        return app.reach(identifier)
    }
}

/// The fictional groups behind the server. It is only used on the server's own queue.
private final class GroupFixtures {
    private var application: [String: Any]?
    private var accepted = false
    /// Answers for any group as for one that this person may not see.
    var hidesDetails = false

    func answer(_ method: String, _ path: String, _ body: [String: Any]) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/groups"):
            var mine = fixture("group-mine")
            if accepted, var group = (mine["groups"] as? [[String: Any]])?.first,
               let invitation = (mine["invitations"] as? [[String: Any]])?.first {
                group["id"] = invitation["groupId"]
                group["name"] = invitation["groupName"]
                mine["groups"] = [group]
                mine["invitations"] = [[String: Any]]()
            }
            return (200, mine)
        case ("GET", "/groups/join-requests"):
            // The second request is someone else's, which a moderator would see.
            var requests = fixture("group-join-requests")["requests"] as? [[String: Any]] ?? []
            if let application { requests[0] = application } else { requests.removeFirst() }
            return (200, ["requests": requests])
        case ("GET", "/groups/details"):
            return hidesDetails ? (404, fixture("group-unavailable")) : (200, fixture("group-details"))
        case ("POST", "/groups/join-requests"):
            application = (fixture("group-join-requests")["requests"] as? [[String: Any]])?.first
            return (201, [:])
        case ("POST", "/groups/join-decisions") where body["action"] as? String == "withdraw":
            application?["status"] = "withdrawn"
            return (200, fixture("group-join-withdrawn"))
        case ("POST", "/groups/invitation-responses") where body["action"] as? String == "accept":
            accepted = true
            return (200, [:])
        default:
            return nil
        }
    }

    /// Read from the checkout: the simulator shares this machine's files. The server signs in another account.
    private func fixture(_ name: String) -> [String: Any] {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../../packages/mobile-contracts/fixtures/\(name).json").standardizedFileURL
        let text = ((try? String(contentsOf: file, encoding: .utf8)) ?? "")
            .replacingOccurrences(of: "did:plc:alice", with: "did:plc:fixture")
        return (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] ?? [:]
    }
}
