import XCTest

/// Adds, opens and deletes private files of an own post. The server is a stand-in inside the test, and
/// the file is one that the app is told to take in place of the system's picker.
final class AttachmentsJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var picked: URL!
    private var files: [[String: Any]] = []
    private var uploads = 0

    private let ready = "00000006-1111-4111-8111-111111111111"
    private let quarantined = "00000007-1111-4111-8111-111111111111"
    private let pdf = """
        %PDF-1.4
        1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj
        2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj
        3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]>>endobj
        trailer<</Root 1 0 R>>
        %%EOF
        """

    override func setUpWithError() throws {
        continueAfterFailure = false
        picked = FileManager.default.temporaryDirectory.appendingPathComponent("fictional-notes.pdf")
        try Data(pdf.utf8).write(to: picked)
        let listed = shared("attachment-list")["attachments"] as? [[String: Any]] ?? []
        files = listed.filter { $0["id"] as? String == ready || $0["id"] as? String == quarantined }
        server = FixtureServer()
        server.skipConsent()
        server.feature = { [unowned self] method, path, _ in answer(method, path) }
        server.download = { [unowned self] path in path == "/attachments/content/\(ready)" ? pdf : nil }
        try server.start()
    }

    override func tearDown() {
        server.stop()
        try? FileManager.default.removeItem(at: picked)
    }

    func testAFileIsSentOnRequestOpenedOnlyWhenReadyAndDeletedAfterAsking() {
        let app = XCUIApplication.launched(
            options: ["-appLanguage", "system", "-PatchworkChosenFile", picked.path])
        app.signInAfresh()
        app.tap("account.myPosts", toSee: "posts.row")
        app.tap("posts.row", toSee: "posts.detailTitle")
        app.tap("posts.files", toSee: "attachments.refresh")

        app.reach("attachments.chooseFile").tap()
        XCTAssertTrue(shows("attachments.step", "Not sent yet", in: app))
        XCTAssertEqual(uploads, 0)
        app.reach("attachments.send").tap()
        XCTAssertTrue(shows("attachments.step", "did not confirm", in: app))
        app.reach("attachments.send").tap()
        XCTAssertTrue(shows("attachments.notice", "Uploaded", in: app))
        XCTAssertEqual(uploads, 2)

        app.reach("attachments.open").tap()
        XCTAssertTrue(app.element("attachments.close").waitForExistence(timeout: 20))
        app.element("attachments.close").tap()

        app.reach("attachments.delete").tap()
        app.alerts.buttons["Keep file"].tap()
        XCTAssertEqual(files.count, 3)
        app.reach("attachments.delete").tap()
        app.alerts.buttons["Delete file"].tap()
        XCTAssertTrue(shows("attachments.notice", "File deleted", in: app))
        XCTAssertEqual(files.count, 2)
        // Neither the quarantined file nor the one that waits for its scan can be opened.
        XCTAssertTrue(shows("attachments.file", "Quarantined", in: app))
        XCTAssertFalse(app.element("attachments.open").exists)
        XCTAssertEqual(server.violations, [])
    }

    private func shared(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: ["did:plc:alice": "did:plc:fixture"])
    }

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        let uri = "at://did:plc:fixture/app.patchwork.aid.post/3abc"
        switch (method, path) {
        case ("GET", "/account/requests"):
            let row = ["uri": uri, "title": "Fictional canary soup", "status": "open", "postType": "request",
                       "publicationState": "indexing", "publication": "pending"]
            return (200, ["page": 1, "pageSize": 20, "total": 1, "hasNextPage": false, "requests": [row]])
        case ("GET", "/at/aid-posts"):
            return (200, shared("authoring-post"))
        case ("GET", "/aid/post/lifecycle"):
            return (200, ["postUri": uri, "currentStatus": "open", "validTransitions": ["resolved"],
                          "publicSyncState": "synced"])
        case ("GET", "/attachments"):
            return (200, ["attachments": files])
        case ("POST", "/attachments/uploads"):
            return (201, shared("attachment-authorized"))
        case ("PUT", "/attachments/uploads/00000009-1111-4111-8111-111111111111"):
            uploads += 1
            if uploads == 1 { return (503, ["error": ["code": "ATTACHMENT_SERVICE_UNAVAILABLE", "message": "Fixture"]]) }
            let stored = shared("attachment-uploaded")
            files.append(stored["attachment"] as? [String: Any] ?? [:])
            return (200, stored)
        case ("POST", "/attachments/access"):
            return (200, shared("attachment-access"))
        case ("DELETE", "/attachments/\(ready)"):
            files.removeAll { $0["id"] as? String == ready }
            return (202, shared("attachment-deleted"))
        default:
            return nil
        }
    }

    private func shows(_ identifier: String, _ text: String, in app: XCUIApplication) -> Bool {
        let found = app.descendants(matching: .any).matching(identifier: identifier)
            .matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
        // The rows are made only when they are near the screen.
        for _ in 0..<4 where !found.waitForExistence(timeout: 5) { swipe(app, towards: identifier) }
        return found.exists
    }

    /// The notice is at the top of the list and the files are at its end.
    private func swipe(_ app: XCUIApplication, towards identifier: String) {
        if identifier == "attachments.notice" { app.swipeDown(velocity: .slow) } else { app.swipeUp(velocity: .slow) }
    }
}
