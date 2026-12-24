import Foundation
import XCTest
@testable import PatchworkCore

@MainActor
final class PreferencesTests: XCTestCase {
    /// The server's copy, from the shared fixtures.
    private var preferences: [String: Any] = [:]
    private var refusal: (status: Int, body: String)?
    private var offline = false
    private var token: String?
    private var applied: [String] = []

    override func setUp() async throws {
        StubServer.calls = []
        preferences = try fixture("account-preferences-en")
        refusal = nil
        offline = false
        token = "session"
        applied = []
        StubServer.answer = { [unowned self] call in
            if call.method == "PUT" {
                if offline { throw URLError(.networkConnectionLost) }
                if let refusal { return refusal }
                preferences = call.body["preferences"] as? [String: Any] ?? [:]
            }
            let data = try JSONSerialization.data(withJSONObject: ["preferences": preferences])
            return (200, String(decoding: data, as: UTF8.self))
        }
    }

    private func fixture(_ name: String) throws -> [String: Any] {
        let object = try JSONSerialization.jsonObject(with: Data(StubServer.fixture(name).utf8))
        return try XCTUnwrap((object as? [String: Any])?["preferences"] as? [String: Any])
    }

    private func loaded() async -> PreferencesModel {
        let api = MemberAPI(http: StubServer.http(), token: { self.token }, refused: {})
        let model = PreferencesModel(api: api) { self.applied.append($0) }
        await model.load()
        return model
    }

    private var changes: [StubServer.Call] { StubServer.calls.filter { $0.method == "PUT" } }

    private func edit(_ model: PreferencesModel, _ change: (inout AccountPreferences) -> Void) throws {
        var values = try XCTUnwrap(model.shown)
        change(&values)
        model.edit(values)
    }

    func testChoosingALanguageSavesOnlyItAndThenChangesTheApp() async throws {
        let model = await loaded()
        try edit(model) { $0.audience = "hidden" }
        // Changed elsewhere after this screen read it.
        preferences["location"] = ["sharing": "hidden", "noPermanentAddress": false]
        await model.choose(language: "es")

        var expected = try fixture("account-preferences-es")
        expected["location"] = preferences["location"]
        XCTAssertEqual(changes.first?.body["preferences"] as? NSDictionary, expected as NSDictionary)
        XCTAssertEqual(applied, ["es"])
        XCTAssertTrue(model.saved)
        // The edit that was not part of this change is still there.
        XCTAssertEqual(model.shown?.audience, "hidden")
        XCTAssertEqual(model.shown?.location.sharing, "hidden")
        XCTAssertTrue(model.unsaved)
    }

    func testSavingSendsOnlyWhatWasEditedOverWhatTheServerHasNow() async throws {
        let model = await loaded()
        try edit(model) { $0.location.noPermanentAddress = true }
        preferences["audience"] = "public"
        await model.save()
        let sent = try XCTUnwrap(changes.first?.body["preferences"] as? [String: Any])
        XCTAssertEqual(sent["audience"] as? String, "public")
        XCTAssertEqual(sent["location"] as? NSDictionary, ["sharing": "approximate", "noPermanentAddress": true])
        XCTAssertEqual(model.shown?.audience, "public")
        XCTAssertFalse(model.unsaved)
        // The interface language was not chosen here.
        XCTAssertEqual(applied, [])
    }

    func testARefusedLanguageChangesNothing() async throws {
        let model = await loaded()
        refusal = (400, #"{"error":{"code":"INVALID_ACCOUNT_PREFERENCES","message":""}}"#)
        await model.choose(language: "es")
        XCTAssertEqual(model.failureMessage, "preferences.refused")
        XCTAssertEqual(model.shown?.language, "en")
        XCTAssertEqual(applied, [])
    }

    func testALostAnswerKeepsTheEditsAndRepeatsTheKey() async throws {
        let model = await loaded()
        try edit(model) { $0.audience = "hidden" }
        offline = true
        await model.save()
        XCTAssertEqual(model.failureMessage, "member.offline")
        XCTAssertEqual(model.shown?.audience, "hidden")
        offline = false
        await model.save()
        XCTAssertEqual(changes.count, 2)
        XCTAssertEqual(changes[0].headers["Idempotency-Key"], changes[1].headers["Idempotency-Key"])
        XCTAssertFalse(model.unsaved)
    }

    func testALanguageThisVersionDoesNotKnowStaysUntilOneIsChosen() async throws {
        preferences = try fixture("account-preferences-unsupported")
        let model = await loaded()
        XCTAssertEqual(model.shown?.language, "fr")
        try edit(model) { $0.audience = "hidden" }
        await model.save()
        XCTAssertEqual((changes.first?.body["preferences"] as? [String: Any])?["language"] as? String, "fr")
        XCTAssertEqual(applied, [])
    }

    func testAnAnswerAfterSignOutDoesNotChangeTheLanguage() async throws {
        let model = await loaded()
        let serve = StubServer.answer
        StubServer.answer = { [unowned self] call in
            if call.method == "PUT" { token = nil }
            return try await serve(call)
        }
        await model.choose(language: "es")
        XCTAssertEqual(changes.count, 1)
        XCTAssertEqual(applied, [])
        XCTAssertFalse(model.saved)
    }
}
