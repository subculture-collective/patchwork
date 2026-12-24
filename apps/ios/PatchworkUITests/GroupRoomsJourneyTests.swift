import XCTest

/// Making and closing groups and rooms, against the shared group fixtures served in place of the API.
final class GroupRoomsJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var groups: RoomFixtures!

    private let pantry = "22222222-2222-4222-8222-222222222222"

    override func setUpWithError() throws {
        continueAfterFailure = false
        groups = RoomFixtures()
        server = FixtureServer()
        server.feature = { [groups] in groups?.answer($0, $1, $2) }
        server.skipConsent()
        try server.start()
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    func testARoomForARequestIsMadeAndClosedAfterAsking() {
        let app = openGroups()
        app.tap("groups.group.\(pantry)", toSee: "groups.members.\(pantry)")
        app.tap("groups.members.\(pantry)", toSee: "groups.admin.refresh")
        app.tap("groups.newRoom", toSee: "groups.roomName")
        app.type("Fictional planning\n", into: "groups.roomName")
        app.reach("groups.linkedRequest").tap()
        let request = app.buttons["Fictional grocery run · your request"]
        XCTAssertTrue(request.waitForExistence(timeout: 10), app.debugDescription)
        request.tap()

        let room = "groups.room.88888888-8888-4888-8888-888888888888"
        app.tap("groups.addRoom", toSee: room)
        XCTAssertTrue(app.reach(room).label.contains("Linked request"))

        let close = "groups.closeRoom.88888888-8888-4888-8888-888888888888"
        app.reach(close).tap()
        XCTAssertTrue(app.alerts["Close Fictional planning?"].waitForExistence(timeout: 10))
        app.alerts.buttons["Close room"].tap()
        XCTAssertEqual(app.reachAbove("groups.notice.closeRoom").label, "Group updated.")
        XCTAssertTrue(app.reach(room).label.contains("Closed"))
        XCTAssertFalse(app.buttons[close].exists)
        XCTAssertEqual(server.violations, [])
    }

    func testAGroupIsMadeAndAnotherClosedInSpanish() {
        let app = openGroups(language: "es", region: "es_US")
        app.tap("groups.new", toSee: "groups.name")
        app.type("Fictional seed swap\n", into: "groups.name")
        app.type("Share seeds.", into: "groups.purpose")
        app.tap("groups.create", toSee: "groups.notice.newGroup")
        XCTAssertEqual(app.reach("groups.notice.newGroup").label, "Grupo creado.")

        let close = "groups.close.\(pantry)"
        _ = app.reachAbove("groups.group.\(pantry)")
        app.tap("groups.group.\(pantry)", toSee: close)
        app.reach(close).tap()
        XCTAssertTrue(app.alerts["¿Cerrar Fictional pantry crew?"].waitForExistence(timeout: 10))
        app.alerts.buttons["Cancelar"].tap()
        XCTAssertEqual(groups.changes, ["/groups"])
        app.reach(close).tap()
        app.alerts.buttons["Cerrar grupo"].tap()
        XCTAssertTrue(app.reachAbove("groups.notice.closeGroup").waitForExistence(timeout: 10))
        XCTAssertTrue(app.reach("groups.group.\(pantry)").label.contains("Cerrado"))
        XCTAssertFalse(app.buttons[close].exists)
        XCTAssertEqual(server.violations, [])
    }

    private func openGroups(language: String = "en", region: String = "en_US") -> XCUIApplication {
        let app = XCUIApplication.launched(language: language, region: region, options: ["-appLanguage", "system"])
        app.signInAfresh(toSee: "groups.open")
        app.tap("groups.open", toSee: "groups.refresh")
        return app
    }
}

/// One fictional group behind the server, owned by the signed-in account.
private final class RoomFixtures {
    /// The server answers on its own queue and the test reads on the main one.
    private let lock = NSLock()
    private var posted: [String] = []
    private var made: [String: Any]?
    private var room: [String: Any]?

    /// The paths of the changes that were asked for.
    var changes: [String] { lock.withLock { posted } }

    func answer(_ method: String, _ path: String, _ body: [String: Any]) -> (Int, [String: Any])? {
        lock.withLock { () -> (Int, [String: Any])? in
            if method == "POST" { posted.append(path) }
            switch (method, path) {
            case ("GET", "/groups"):
                return (200, mine())
            case ("GET", "/groups/join-requests"):
                return (200, ["requests": [[String: Any]]()])
            case ("GET", "/groups/linkable-requests"):
                return (200, fixture("group-linkable-requests"))
            case ("GET", "/identity/handles"):
                let names = ["bob", "carol", "erin"]
                let handles = Dictionary(uniqueKeysWithValues: names.map { ("did:plc:\($0)", "\($0).example.test") })
                return (200, ["handles": handles])
            case ("POST", "/groups"):
                var group = first(fixture("group-admin-mine"))
                group["id"] = "77777777-7777-4777-8777-777777777777"
                group["name"] = body["name"]
                made = group
                return (201, [:])
            case ("POST", "/groups/rooms"):
                var new = (first(fixture("group-admin-mine"))["rooms"] as? [[String: Any]])?.first ?? [:]
                new["id"] = "88888888-8888-4888-8888-888888888888"
                new["name"] = body["name"]
                new["linkedRequestUri"] = body["linkedRequestUri"]
                room = new
                return (201, [:])
            case ("POST", "/groups/room-closures"):
                room?["status"] = "closed"
                return (200, [:])
            case ("POST", "/groups/closures"):
                return (200, [:])
            default:
                return nil
            }
        }
    }

    /// The groups as they are after the changes so far.
    private func mine() -> [String: Any] {
        var mine = fixture("group-admin-mine")
        var group = first(mine)
        if let room { group["rooms"] = (group["rooms"] as? [[String: Any]] ?? []) + [room] }
        if posted.contains("/groups/closures") { group["status"] = "closed" }
        mine["groups"] = [group] + (made.map { [$0] } ?? [])
        return mine
    }

    private func first(_ mine: [String: Any]) -> [String: Any] {
        (mine["groups"] as? [[String: Any]])?.first ?? [:]
    }

    /// The server signs in another account.
    private func fixture(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: ["did:plc:alice": "did:plc:fixture"])
    }
}
