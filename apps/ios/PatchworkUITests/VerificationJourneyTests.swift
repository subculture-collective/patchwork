import XCTest

/// Applying for verification and asking for an exact address, against the shared fixtures served in
/// place of the API.
final class VerificationJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var sent: [String: [String: Any]] = [:]

    override func setUpWithError() throws {
        continueAfterFailure = false
        sent = [:]
        server = FixtureServer()
        server.skipConsent()
        server.feature = { [unowned self] method, path, body in answer(method, path, body) }
        try server.start()
    }

    override func tearDown() { server.stop() }

    func testARefusedCameraSaysWhatToDoAndAnApplicationIsShownAsPending() {
        let app = opened(options: ["-PatchworkCameraProblem", "denied"])
        app.tap("verification.files", toSee: "attachments.refresh")
        app.reach("attachments.takePhoto").tap()
        XCTAssertTrue(app.reach("attachments.cameraProblem").label.contains("may not use the camera"))
        app.navigationBars.buttons.element(boundBy: 0).tap()

        app.type("Fictional membership card", into: "verification.label")
        app.reach("verification.submit").tap()
        XCTAssertTrue(app.reach("verification.notice").label.contains("submitted privately"))
        XCTAssertTrue(app.reachAbove("verification.application").label.contains("Pending"))
        let evidence = sent["/verification/applications"]?["evidence"] as? [[String: Any]]
        XCTAssertEqual(evidence?.first?["label"] as? String, "Fictional membership card")
        XCTAssertEqual(server.violations, [])
    }

    func testAnAddressIsWarnedAboutBeforeItIsSentAndIsGoneFromTheScreenAfter() {
        let app = opened()
        XCTAssertTrue(app.reach("verification.address.warning").label.contains("anyone can see this address"))
        app.reach("verification.address.organization").tap()
        app.buttons["Fictional Tool Library"].tap()
        app.reach("verification.address.listing").tap()
        app.buttons["Fictional Pantry"].tap()
        app.type("1 Fictional Way", into: "verification.address.street")
        app.type("41.5", into: "verification.address.latitude")
        app.type("-87.5", into: "verification.address.longitude")
        app.reach("verification.address.submit").tap()

        XCTAssertTrue(app.reach("verification.notice").label.contains("separate moderator approval"))
        XCTAssertFalse(app.element("verification.address.street").exists)
        XCTAssertEqual(sent["/verification/exact-address/requests"]?["streetAddress"] as? String, "1 Fictional Way")
        XCTAssertEqual(server.violations, [])
    }

    private func opened(options: [String] = []) -> XCUIApplication {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"] + options)
        app.signInAfresh()
        app.tap("verification.open", toSee: "verification.refresh")
        return app
    }

    private func shared(_ name: String, _ replacing: [String: String] = [:]) -> [String: Any] {
        FixtureServer.fixture(name, replacing: replacing.merging(["did:plc:fictionalsteward": "did:plc:fixture"]) { $1 })
    }

    private func answer(_ method: String, _ path: String, _ body: [String: Any]) -> (Int, [String: Any])? {
        if method == "POST" { sent[path] = body }
        switch (method, path) {
        case ("GET", "/verification/mine"):
            var applications: [Any] = []
            if sent["/verification/applications"] != nil,
               let made = shared("verification-application-submitted")["application"] {
                applications = [made]
            }
            return (200, ["applications": applications, "evidence": [], "appeals": [], "exactAddressRequests": []])
        case ("GET", "/organizations/mine"):
            return (200, shared("organization-mine"))
        case ("GET", "/organizations/resources"):
            return (200, shared("stewardship-resources"))
        case ("GET", "/attachments"):
            return (200, shared("attachment-list"))
        case ("POST", "/verification/applications"):
            return (201, shared("verification-application-submitted"))
        case ("POST", "/verification/exact-address/requests"):
            return (201, shared("verification-address-requested", ["quarantined": "pending"]))
        default:
            return nil
        }
    }
}
