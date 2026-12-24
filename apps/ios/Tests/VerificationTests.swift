import XCTest
@testable import PatchworkCore

private let steward = "did:plc:fictionalsteward"
private let library = "33333333-3333-4333-8333-333333333333"
private let pantry = "at://did:plc:fictionalsteward/app.patchwork.directory.resource/fictional-pantry"
private let denied = "00000000-0000-4000-8000-000000000003"
private let approved = "00000000-0000-4000-8000-000000000002"
private let checked = "00000008-1111-4111-8111-111111111111"
private let quarantined = "00000007-1111-4111-8111-111111111111"
private let applying = "POST /api/verification/applications"
private let appealing = "POST /api/verification/appeals"
private let asking = "POST /api/verification/exact-address/requests"

/// Verification against the shared fixtures.
@MainActor
final class VerificationTests: XCTestCase {
    /// What the server answers, by method and path. A request without an answer fails as offline.
    private var answers: [String: (Int, String)] = [:]
    private var token: String? = "session"
    /// The evidence files the server lists.
    private var files: [[String: Any]] = []

    override func setUp() async throws {
        StubServer.calls = []
        token = "session"
        answers = [:]
        for (path, name) in ["verification/mine": "verification-mine", "organizations/mine": "organization-mine",
                             "organizations/resources": "stewardship-resources"] {
            answers["GET /api/\(path)"] = (200, try StubServer.fixture(name))
        }
        answers[applying] = (201, try StubServer.fixture("verification-application-submitted"))
        answers[appealing] = (201, try StubServer.fixture("verification-appeal-submitted"))
        answers[asking] = (201, try StubServer.fixture("verification-address-requested"))
        let listed = try XCTUnwrap(JSONSerialization.jsonObject(
            with: Data(StubServer.fixture("attachment-list").utf8)) as? [String: Any])
        files = try XCTUnwrap(listed["attachments"] as? [[String: Any]])
        // One that passed the scan, and one of each kind that did not.
        for (id, status) in [(quarantined, "quarantined"), ("00000004-1111-4111-8111-111111111111", "scanning")] {
            var file = try XCTUnwrap(files.first { $0["id"] as? String == id })
            file["purpose"] = "verification-evidence"
            file["subjectRef"] = NSNull()
            file["status"] = status
            files.removeAll { $0["id"] as? String == id }
            files.append(file)
        }
        StubServer.answer = { [unowned self] call in
            let route = route(call)
            if route == "GET /api/attachments" {
                let body = try JSONSerialization.data(withJSONObject: ["attachments": files])
                return (200, String(decoding: body, as: UTF8.self))
            }
            guard let answer = answers[route] else { throw URLError(.notConnectedToInternet) }
            return answer
        }
    }

    // MARK: Helpers

    private func api() -> MemberAPI {
        MemberAPI(http: StubServer.http(), token: { self.token }, refused: { self.token = nil })
    }

    private func screen() async -> VerificationModel {
        let model = VerificationModel(member: Member(did: steward, api: api()))
        await model.reload()
        return model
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
            from: Data(try StubServer.fixture("verification-refusals").utf8))
        let found = try XCTUnwrap(all[name])
        return (found.status, #"{"error":{"code":"\#(found.code)","message":"Fictional"}}"#)
    }

    private func application(_ model: VerificationModel, _ id: String) throws -> VerificationApplication {
        try XCTUnwrap(model.record?.applications.first { $0.id == id })
    }

    // MARK: Reading and states

    func testReadsTheServersRecordAndNeverTheAddressInIt() async throws {
        let model = await screen()
        let record = try XCTUnwrap(model.record)
        XCTAssertEqual(record.applications.map(\.status), ["pending", "approved", "denied"])
        XCTAssertEqual(record.addresses.map(\.status), ["quarantined", "rejected"])
        XCTAssertFalse(String(describing: record).contains("Fictional Way"))
        XCTAssertEqual(record.appeals.first?.resolutionNote, "The fictional card is still missing.")
        XCTAssertEqual(model.listingName(pantry, in: library), "Fictional Pantry")

        XCTAssertEqual(record.applications.map(record.canAppeal), [false, false, true])
        XCTAssertEqual(record.applications.map(model.canRenew), [false, true, false])
        for status in ["pending", "under-review", "approved", "denied", "revoked", "expired", "upheld",
                       "rejected", "quarantined"] {
            XCTAssertNotEqual(VerificationCopy.status(status), "verification.statusUnknown", status)
        }
        XCTAssertEqual(VerificationCopy.status("a-new-state"), "verification.statusUnknown")
    }

    func testAnotherPersonsRecordsAreLeftOut() async throws {
        let model = VerificationModel(member: Member(did: "did:plc:fictionalmoderator", api: api()))
        await model.reload()
        XCTAssertEqual(model.record?.applications, [])
        XCTAssertEqual(model.record?.addresses, [])
    }

    func testOffersOnlyWhatTheRoleAllows() async throws {
        var model = await screen()
        XCTAssertEqual(model.subjects, [.volunteer, .organization, .resource])
        XCTAssertEqual(model.organizations(for: .organization).map(\.id), [library])
        model.draft.subject = .resource
        model.draft.organizationID = library
        await model.scopeChanged()
        // A listing whose stewardship is due, expired or missing is not offered.
        XCTAssertEqual(model.listings(in: library)?.map(\.uri), [pantry])

        let mine = try StubServer.fixture("organization-mine")
        answers["GET /api/organizations/mine"] =
            (200, mine.replacingOccurrences(of: #""role": "owner""#, with: #""role": "member""#))
        model = await screen()
        XCTAssertEqual(model.subjects, [.volunteer])
        XCTAssertNil(model.listings(in: library))

        answers["GET /api/organizations/mine"] =
            (200, mine.replacingOccurrences(of: #""role": "owner""#, with: #""role": "steward""#))
        model = await screen()
        XCTAssertEqual(model.subjects, [.volunteer, .resource])
    }

    // MARK: Applying

    func testALostAnswerKeepsTheKeyAndARefusedApplicationDoesNotLookSent() async throws {
        let model = await screen()
        model.draft.label = "  Fictional membership card "
        answers[applying] = nil
        await model.apply()
        XCTAssertEqual(model.notice?.area, .form)
        XCTAssertNotEqual(model.notice?.message, "verification.submitted")
        await model.apply()
        XCTAssertEqual(keys().count, 2)
        XCTAssertEqual(keys().first, keys().last)

        answers[applying] = try refusal("applicationOpen")
        await model.apply()
        XCTAssertEqual(model.notice?.message, "verification.applicationOpen")
        XCTAssertEqual(model.draft.label, "  Fictional membership card ")
        await model.apply()
        XCTAssertEqual(keys()[2], keys()[0])
        XCTAssertNotEqual(keys()[3], keys()[2], "A refusal is settled")

        answers[applying] = (201, try StubServer.fixture("verification-application-submitted"))
        await model.apply()
        XCTAssertEqual(model.notice?.message, "verification.submitted")
        XCTAssertEqual(model.draft.label, "")

        let body = try XCTUnwrap(changes().last).body as NSDictionary
        XCTAssertEqual(body, ["subjectType": "volunteer", "evidence": [[
            "kind": "identity", "label": "Fictional membership card", "issuer": NSNull(), "issuedAt": NSNull(),
            "attachmentId": NSNull(), "privateNotes": NSNull()]]])
    }

    func testOnlyAFileThatPassedTheScanGoesWithAnApplication() async throws {
        let model = await screen()
        XCTAssertEqual(model.readyFiles.map(\.id), [checked])
        XCTAssertTrue(model.hasUncheckedFiles)
        model.draft.label = "Fictional membership card"
        model.draft.attachmentID = quarantined
        XCTAssertFalse(model.canApply)
        model.draft.attachmentID = checked
        XCTAssertTrue(model.canApply)

        files.removeAll { $0["id"] as? String == checked }
        await model.reload()
        XCTAssertEqual(model.draft.attachmentID, "")
        XCTAssertEqual(model.notice?.message, "verification.fileGone")
    }

    func testAnEvidenceFileIsSentForNoPost() async throws {
        answers["POST /api/attachments/uploads"] = (201, try StubServer.fixture("attachment-authorized"))
        let model = PrivateFiles(api: AttachmentsAPI(api: api()), purpose: .evidence)
        model.reload()
        await model.working?.value
        XCTAssertEqual(model.list?.count, 3)
        model.choose { PickedFile(name: "fictional-card.png", kind: .png, content: Data([1, 2, 3])) }
        await model.working?.value
        model.send()
        await model.working?.value
        let asked = try XCTUnwrap(changes().first { route($0) == "POST /api/attachments/uploads" })
        XCTAssertEqual(asked.body as NSDictionary, [
            "filename": "fictional-card.png", "declaredMime": "image/png", "byteSize": 3,
            "purpose": "verification-evidence", "subjectRef": NSNull()])
    }

    // MARK: Renewing, appealing and the address

    func testARenewalIsANewApplicationForTheSameListing() async throws {
        let model = await screen()
        await model.renew(try application(model, approved))
        XCTAssertTrue(model.isRenewal)
        XCTAssertEqual(model.draft.subject, .resource)
        model.draft.label = "Fictional authorization letter"
        await model.apply()
        let body = try XCTUnwrap(changes().last).body
        XCTAssertEqual(body["organizationId"] as? String, library)
        XCTAssertEqual(body["resourceUri"] as? String, pantry)
        XCTAssertFalse(model.isRenewal)
    }

    func testAnAppealNamesTheDecisionAndTheReason() async throws {
        let model = await screen()
        model.startAppeal(try application(model, denied))
        XCTAssertFalse(model.canSendAppeal)
        model.appealReason = " The fictional record is now complete. "
        await model.sendAppeal()
        XCTAssertEqual(try XCTUnwrap(changes().last).body as NSDictionary,
                       ["applicationId": denied, "reason": "The fictional record is now complete."])
        XCTAssertEqual(model.notice, .init(area: .appeal(denied), message: "verification.appealSubmitted"))
        XCTAssertEqual(model.appealReason, "")
    }

    func testAnAddressLeavesTheScreenOnceSentAndAQuarantineIsSaid() async throws {
        let model = await screen()
        model.address.organizationID = library
        model.address.resourceURI = pantry
        model.address.street = "1 Fictional Way"
        model.address.latitude = "91"
        model.address.longitude = "-87,5"
        model.address.confidential = true
        XCTAssertFalse(model.canRequestAddress)
        model.address.latitude = "41.5"

        answers[asking] = try refusal("addressOpen")
        await model.requestAddress()
        XCTAssertEqual(model.notice?.message, "verification.addressOpen")
        XCTAssertEqual(model.address.street, "1 Fictional Way", "Nothing was sent, so the person can correct it")

        answers[asking] = (201, try StubServer.fixture("verification-address-requested"))
        await model.requestAddress()
        XCTAssertEqual(try XCTUnwrap(changes().last).body as NSDictionary, [
            "organizationId": library, "resourceUri": pantry, "streetAddress": "1 Fictional Way",
            "latitude": 41.5, "longitude": -87.5, "confidentialFacility": true])
        XCTAssertEqual(model.address, .init())
        XCTAssertEqual(model.notice?.message, "verification.addressQuarantined")

        model.address.street = "2 Fictional Way"
        model.forgetAddress()
        XCTAssertEqual(model.address, .init())
    }

    func testNothingStaysAfterTheSessionEnds() async throws {
        let model = await screen()
        model.draft.label = "Fictional membership card"
        model.draft.notes = "Fictional private note"
        answers[applying] = (401, #"{"error":{"code":"SESSION_EXPIRED","message":"Fictional"}}"#)
        await model.apply()
        XCTAssertNil(model.record)
        XCTAssertEqual(model.draft, .init())
        XCTAssertEqual(model.organizations, [])
        XCTAssertNil(model.files)
        XCTAssertEqual(model.notice, .init(area: .top, message: "auth.expired"))
    }
}

final class CameraNoteTests: XCTestCase {
    func testOnlyAPhotoThatWentWithTheAppIsReportedLost() throws {
        let suite = "CameraNoteTests." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let note = CameraNote(defaults: defaults)

        note.opened()
        note.closed()
        note.launched()
        XCTAssertFalse(note.takeLost())

        note.opened()
        note.launched()
        XCTAssertTrue(note.takeLost())
        XCTAssertFalse(note.takeLost())
    }
}
