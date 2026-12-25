import XCTest
@testable import PatchworkCore

/// Editing the services of a listing against the shared fixtures.
@MainActor
final class ServiceEditorTests: XCTestCase {
    private let uri = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
    /// The fixtures' own time, which is what a save of them is stamped with.
    private let stamp = "2026-11-16T12:00:00Z"
    private let later = "2026-12-16T12:00:00Z"
    private var listing = ""
    private var saved: (Int, String) = (200, "")
    private var afterSave: String?

    override func setUp() async throws {
        StubServer.calls = []
        listing = try StubServer.fixture("listing-detail-full-services")
        saved = (200, try StubServer.fixture("listing-edit-saved"))
        afterSave = nil
        StubServer.answer = { try await self.answer($0) }
    }

    private func answer(_ call: StubServer.Call) throws -> (Int, String) {
        if call.method == "GET", call.path.hasPrefix("/api/query/directory-resource?") { return (200, listing) }
        if call.method == "PUT", call.path == "/api/organizations/public-resource" {
            if saved.0 == 200, let afterSave { listing = afterSave }
            return saved
        }
        throw URLError(.notConnectedToInternet)
    }

    private func value(_ text: String) throws -> PublishedValue {
        try JSONDecoder().decode(PublishedValue.self, from: Data(text.utf8))
    }

    /// The fixture listing with its service details changed, and its time when `updatedAt` is given.
    private func changed(updatedAt: String? = nil, profile change: (inout [String: PublishedValue]) -> Void) throws
        -> String {
        var root = try XCTUnwrap(value(try StubServer.fixture("listing-detail-full-services")).object)
        var row = try XCTUnwrap(root["results"]?.list?.first?.object)
        var profile = try XCTUnwrap(row["serviceProfile"]?.object)
        change(&profile)
        row["serviceProfile"] = .object(profile)
        if let updatedAt { row["updatedAt"] = .text(updatedAt) }
        root["results"] = .list([.object(row)])
        return String(decoding: try JSONEncoder().encode(PublishedValue.object(root)), as: UTF8.self)
    }

    private func changeService(_ profile: inout [String: PublishedValue], _ index: Int,
                               _ change: (inout [String: PublishedValue]) -> Void) {
        var services = profile["services"]!.list!
        var service = services[index].object!
        change(&service)
        services[index] = .object(service)
        profile["services"] = .list(services)
    }

    private func publishedAfterTheEdits() throws -> PublishedValue {
        try value(try StubServer.fixture("listing-edit-services-published")
            .replacingOccurrences(of: "NOW+30d", with: later).replacingOccurrences(of: "NOW", with: stamp))
    }

    private func opened() async -> ListingEditorModel {
        let member = Member(did: "did:plc:fictionalowner",
                            api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}))
        let model = ListingEditorModel(member: member, uri: uri, decimalSeparator: ".")
        await model.load()
        return model
    }

    private func saves() -> [StubServer.Call] { StubServer.calls.filter { $0.method == "PUT" } }

    /// What the shared request changes.
    private func makeTheEdits(_ model: ListingEditorModel) {
        model.editService("pantry") { service in
            service.values[.cost] = "A suggested fictional donation"
            service.hours?.weekly.append(WeeklyDraft(id: 9, day: 1, start: "18:00", end: "2000"))
            service.hours?.dates.append(DateDraft(id: 9, date: "20261225"))
        }
        model.editService("hot-meals") { $0.reconfirm = true }
        model.editServices { draft in
            var service = ServiceDraft(id: "fictional-delivery")
            service.name = "Fictional delivery"
            service.values[.documents] = "Proof of address\n\n Fictional card "
            service.rules = [RuleEntry(id: 0, draft: RuleDraft(value: "60", description: "Age 60 or older"))]
            draft.services.append(service)
        }
    }

    func testSendsTheSharedRequestAndShowsBeforehandWhatIsPublished() async throws {
        let published = try publishedAfterTheEdits()
        afterSave = try changed { $0 = published.object! }
        let model = await opened()
        XCTAssertFalse(model.dirty)
        makeTheEdits(model)
        XCTAssertEqual(model.problems, [])

        let now = try XCTUnwrap(PublicTime.date(stamp))
        XCTAssertEqual(model.preview(now: now), ServiceProfile.read(own: published, reviewed: nil))

        await model.save()
        let sent = try XCTUnwrap(saves().first)
        let expected = try JSONSerialization.jsonObject(
            with: Data(try StubServer.fixture("listing-edit-services-request").utf8))
        // As a whole: the listing's own fields go with the services, so neither drops the other.
        XCTAssertEqual(sent.body as NSDictionary, expected as? NSDictionary)
        XCTAssertEqual(model.notice, "listingEditor.updated")
        XCTAssertFalse(model.dirty)
    }

    func testWhatTheAppCannotReadSurvivesASave() async throws {
        let odd = try value(#"{"value":"by-drone","evidence":{"sourceName":"Fictional"}}"#)
        listing = try changed { profile in
            profile["network"] = .text("Fictional network")
            changeService(&profile, 0) { service in
                service["delivery"] = odd
                service["capacity"] = .number(12)
                var rules = service["eligibility"]!.list!
                rules.append(.object(["question": .text("shoeSize"), "description": .text("Fictional rule")]))
                service["eligibility"] = .list(rules)
            }
        }
        let model = await opened()
        let pantry = try XCTUnwrap(model.services?.services.first)
        XCTAssertEqual(pantry.locked, [.delivery])
        XCTAssertTrue(pantry.partlyUnread)
        XCTAssertNil(pantry.rules.last?.draft)

        model.editService("pantry") { $0.name = "Fictional pantry two"; $0.reconfirm = true }
        await model.save()
        let body = try value(String(decoding: try JSONSerialization.data(withJSONObject: saves()[0].body),
                                    as: UTF8.self))
        let profile = try XCTUnwrap(body.object?["serviceProfile"]?.object)
        XCTAssertEqual(profile["network"], .text("Fictional network"))
        let service = try XCTUnwrap(profile["services"]?.list?.first?.object)
        XCTAssertEqual(service["delivery"], odd)
        XCTAssertEqual(service["capacity"], .number(12))
        XCTAssertEqual(service["eligibility"]?.list?.last?.object?["question"], .text("shoeSize"))
        // Not all of it was shown, so it is not said to be checked.
        XCTAssertEqual(body.object?["reconfirmServiceIds"], .list([]))
    }

    func testAProfileThatCannotBeEditedIsLeftAloneWhileTheRestIsSaved() async throws {
        listing = try changed { $0["version"] = .number(2) }
        let model = await opened()
        XCTAssertNil(model.services)
        XCTAssertFalse(model.dirty)
        model.edit(.hours, "Wednesdays (fictional).")
        await model.save()
        XCTAssertNil(saves().first?.body["serviceProfile"])
        XCTAssertNil(saves().first?.body["reconfirmServiceIds"])
    }

    func testEachProblemNamesItsEntryAndStopsTheSave() async throws {
        let model = await opened()
        model.editServices { $0.organization = String(repeating: "a", count: 201) }
        model.editService("pantry") { service in
            service.values[.languages] = String(repeating: "a", count: 81)
            service.values[.application] = "resources.example.test"
            service.hours?.zone = "Mars/Olympus"
            service.hours?.weekly[0].start = "25:00"
            let opening = service.hours?.weekly[1].start ?? ""
            service.hours?.weekly[1].end = opening
            service.hours?.dates[0].date = "2026-02-30"
            service.hours?.dates[1].intervals[0] = IntervalDraft(id: 0, start: "14:00", end: "13:00")
            service.rules[0].draft?.value = "old"
            service.rules[1].draft?.description = " "
        }
        model.editService("hot-meals") { $0.name = " " }
        XCTAssertEqual(model.problems.map { "\($0.service ?? "")/\($0.field)" }, [
            "/organization", "pantry/languages", "pantry/applicationUrl", "pantry/zone", "pantry/weekly.0.start",
            "pantry/weekly.1.end", "pantry/date.0.date", "pantry/date.1.0.end", "pantry/rule.0.value",
            "pantry/rule.1.description", "hot-meals/name"])
        XCTAssertFalse(model.canSave)
        await model.save()
        XCTAssertEqual(saves().count, 0)
    }

    func testTimesAndDatesAreReadTheServersWay() {
        XCTAssertEqual(ServiceDraft.minutes("9:30"), 570)
        XCTAssertEqual(ServiceDraft.minutes("0930"), 570)
        XCTAssertEqual(ServiceDraft.minutes("24:00"), 1440)
        XCTAssertNil(ServiceDraft.minutes("24:01"))
        XCTAssertNil(ServiceDraft.minutes("12:60"))
        XCTAssertEqual(ServiceDraft.closingMinutes("00:00"), 1440)
        XCTAssertEqual(ServiceDraft.isoDate("20261123"), "2026-11-23")
        XCTAssertNil(ServiceDraft.isoDate("2026-13-01"))
        XCTAssertEqual(RuleDraft(value: "2,5").answer(decimalSeparator: ","), .number(2.5))
        XCTAssertEqual(RuleDraft(value: "2.5").answer(decimalSeparator: ","), .number(2.5))
        XCTAssertNil(RuleDraft(value: "1,000").answer(decimalSeparator: "."))
    }

    func testAConflictKeepsTheTextAndAsksAboutEachServiceBothChanged() async throws {
        let model = await opened()
        model.editService("pantry") { $0.values[.cost] = "Mine (fictional)" }
        listing = try changed(updatedAt: "2026-11-17T09:00:00.000Z") { profile in
            changeService(&profile, 0) { $0["name"] = .text("Their pantry") }
            changeService(&profile, 1) { $0["name"] = .text("Their meals") }
        }.replacingOccurrences(of: #""serviceProfileRevision":3"#, with: #""serviceProfileRevision":4"#)
        let all = try XCTUnwrap(value(try StubServer.fixture("listing-edit-refusals")).object)
        let code = try XCTUnwrap(all["editServicesChanged"]?.object?["code"]?.text)
        saved = (409, #"{"error":{"code":"\#(code)","message":"Fictional"}}"#)
        await model.save()

        XCTAssertTrue(model.conflict)
        XCTAssertEqual(model.services?.services[0].values[.cost], "Mine (fictional)")
        XCTAssertEqual(model.clashes.map(\.id), ["pantry"])
        XCTAssertFalse(model.canKeep)
        model.keepChanges()
        XCTAssertTrue(model.conflict)

        model.choose("pantry", keepMine: true)
        model.keepChanges()
        XCTAssertFalse(model.conflict)
        XCTAssertEqual(model.services?.services.map(\.name), ["Fictional pantry", "Their meals"])
        XCTAssertEqual(model.services?.services[0].values[.cost], "Mine (fictional)")
        XCTAssertEqual(saves().count, 1)

        saved = (200, try StubServer.fixture("listing-edit-saved"))
        await model.save()
        XCTAssertEqual(saves().last?.body["serviceProfileRevision"] as? Int, 4)
    }

    func testALostAnswerSendsTheSameServicesAgain() async throws {
        saved = (503, "")
        let model = await opened()
        makeTheEdits(model)
        await model.save()
        XCTAssertEqual(model.notice, "listingEditor.unconfirmed")
        await model.save()
        XCTAssertEqual(saves().count, 2)
        XCTAssertEqual(saves()[0].body as NSDictionary, saves()[1].body as NSDictionary)
        XCTAssertEqual(Set(saves().compactMap { $0.headers["Idempotency-Key"] }).count, 1)
    }

    func testARefusedReconfirmationSaysToReload() {
        XCTAssertEqual(ListingEditorModel.refusal("INVALID_RECONFIRMATION"), "serviceEditor.reloadServices")
    }
}
