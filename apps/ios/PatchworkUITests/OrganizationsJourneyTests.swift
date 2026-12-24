import XCTest

/// Organizations as a signed-in member, against the shared organization fixtures served in place of the API.
final class OrganizationsJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var organizations: OrganizationFixtures!

    private let row = "organizations.row.33333333-3333-4333-8333-333333333333"

    override func setUpWithError() throws {
        continueAfterFailure = false
        organizations = OrganizationFixtures()
        server = FixtureServer()
        server.feature = { [organizations] method, path, _ in organizations?.answer(method, path) }
        server.skipConsent()
        try server.start()
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.descendants(matching: .any)["auth.logout"].firstMatch.waitForExistence(timeout: 10) {
            app.tap("auth.logout", toSee: "auth.start")
        }
        server.stop()
    }

    func testAnOrganizationIsCreatedAndAPersonInvited() {
        organizations.created = false
        let app = openOrganizations()
        let name = app.reach("organizations.name")
        name.tap()
        name.typeText("Fictional Tool Library\n")
        app.tap("organizations.create", toSee: "organizations.role")
        XCTAssertEqual(app.reach("organizations.role").label, "Your role: Owner")

        let invitee = app.reach("organizations.invitee")
        invitee.tap()
        invitee.typeText("invitee.example.test\n")
        let found = NSPredicate(format: "label CONTAINS %@", "@invitee.example.test")
        wait(for: [XCTNSPredicateExpectation(predicate: found, object: app.reach("organizations.lookup"))], timeout: 30)
        app.tap("organizations.invite", toSee: "organizations.notice.invite")
        XCTAssertEqual(app.reach("organizations.code").label, "fictionalInvitationTokenForTestsOnly0000000")
        XCTAssertEqual(server.violations, [])
    }

    func testARoleTakenAwayElsewhereIsExplainedAndNoLongerOffered() {
        organizations.startAsAdmin()
        let app = openOrganizations()
        app.tap(row, toSee: "organizations.role")
        XCTAssertEqual(app.reach("organizations.role").label, "Your role: Admin")
        app.reach("organizations.remove.did:plc:fictionalsteward").tap()
        // Asked a second time, naming the person and the organization.
        let question = app.alerts["Remove @steward.example.test from Fictional Tool Library?"]
        XCTAssertTrue(question.waitForExistence(timeout: 10), app.debugDescription)
        question.buttons["Remove @steward.example.test"].tap()

        XCTAssertEqual(app.reachAbove("organizations.notice.members").label, "Your role does not allow that change.")
        // The explanation shows before the screen has read the server again.
        let lost = NSPredicate(format: "label == %@", "Your role: Member")
        let role = app.reachAbove("organizations.role")
        wait(for: [XCTNSPredicateExpectation(predicate: lost, object: role)], timeout: 30)
        // The row after the steward's, so the steward's actions would be on screen.
        _ = app.reach("organizations.member.did:plc:fictionalmember")
        XCTAssertFalse(app.descendants(matching: .any)["organizations.remove.did:plc:fictionalsteward"].exists)
        XCTAssertFalse(app.descendants(matching: .any)["organizations.invitee"].exists)
        XCTAssertEqual(server.violations, [])
    }

    private func openOrganizations() -> XCUIApplication {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh(toSee: "organizations.open")
        app.tap("organizations.open", toSee: "organizations.refresh")
        return app
    }
}

/// The fictional organization behind the server. It is only used on the server's own queue once a test
/// has set where it starts.
private final class OrganizationFixtures {
    var created = true
    /// The server signs in another account: this one of the fixtures' people.
    private var person = "did:plc:fictionalowner"
    private var role = "owner"

    /// The role is lost the first time the account tries to remove someone, as when another person
    /// changed it since the screen was read.
    func startAsAdmin() {
        person = "did:plc:fictionaladmin"
        role = "admin"
    }

    func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/organizations/mine"):
            var library = list("organization-mine", "organizations").last ?? [:]
            var membership = library["membership"] as? [String: Any] ?? [:]
            membership["role"] = role
            library["membership"] = membership
            return (200, ["organizations": created ? [library] : []])
        case ("POST", "/organizations"):
            created = true
            return (201, fixture("organization-created"))
        case ("GET", "/organizations/members"):
            let members = list("organization-members", "members").map { member in
                var member = member
                if member["memberDid"] as? String == "did:plc:fixture" { member["role"] = role }
                return member
            }
            return (200, ["members": members])
        case ("GET", "/identity/handles"):
            return (200, fixture("identity-handles"))
        case ("GET", "/identity/resolve"):
            return (200, fixture("identity-resolve"))
        case ("POST", "/organizations/invitations"):
            return (201, fixture("organization-invitation"))
        case ("DELETE", "/organizations/members"):
            role = "member"
            return (403, ["error": ["code": "ORGANIZATION_CAPABILITY_REQUIRED", "message": "Fixture"]])
        default:
            return nil
        }
    }

    private func list(_ name: String, _ key: String) -> [[String: Any]] {
        fixture(name)[key] as? [[String: Any]] ?? []
    }

    private func fixture(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: [person: "did:plc:fixture"])
    }
}
