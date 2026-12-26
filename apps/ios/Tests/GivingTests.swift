import Foundation
import XCTest
@testable import PatchworkCore

/// A member's own gifts and whether the server takes gifts, against the shared fixtures.
@MainActor
final class GivingTests: XCTestCase {
    private var answered = (200, "{}")
    private var offline = false

    override func setUp() async throws {
        StubServer.calls = []
        StubServer.answer = { _ in try await self.answer() }
    }

    private func answer() async throws -> (Int, String) {
        if offline { throw URLError(.networkConnectionLost) }
        return answered
    }

    private func serve(_ name: String) throws { answered = (200, try StubServer.fixture(name)) }

    private func refuse(_ status: Int, _ code: String) {
        answered = (status, #"{"error":{"code":"\#(code)","message":"fictional"}}"#)
    }

    private func api() -> GivingAPI {
        GivingAPI(api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}))
    }

    /// The fixture with one change.
    private func changed(_ name: String, _ change: (inout [String: Any]) -> Void) throws -> (Int, String) {
        var body = try XCTUnwrap(JSONSerialization.jsonObject(
            with: Data(try StubServer.fixture(name).utf8)) as? [String: Any])
        change(&body)
        return (200, String(decoding: try JSONSerialization.data(withJSONObject: body), as: UTF8.self))
    }

    private func monthly(_ status: String, end: String? = "2099-01-15T16:00:00.000Z") -> GiftHistory.Monthly {
        GiftHistory.Monthly(subscriptionId: "one", recipientName: "Fictional", currency: "usd", status: status,
                            amountMinor: 300, currentPeriodEnd: end, cancelAtPeriodEnd: false)
    }

    func testReadsOnlyTheMembersOwnGifts() async throws {
        try serve("account-support")
        let history = try await api().history()
        XCTAssertEqual(history.donations.map(\.amountMinor), [2500, 1050, 500])
        XCTAssertEqual(history.donations.map(\.status), ["succeeded", "refunded", "pending"])
        XCTAssertEqual(history.donations[1].recipientName, "Fictional Tool Library")
        XCTAssertEqual(history.donations[0].createdAt, "2026-11-20T16:00:00.000Z")
        XCTAssertEqual(history.subscriptions.map(\.amountMinor), [300, 1000, 300])
        XCTAssertEqual(history.subscriptions.map { GiftsModel.period(of: $0) }, [
            .renews("2099-01-15T16:00:00.000Z"), .ends("2099-02-20T16:00:00.000Z"), nil
        ])
        XCTAssertTrue(history.canManage)
        XCTAssertEqual(StubServer.calls.map { "\($0.method) \($0.path)" }, ["GET /api/account/support"])
        XCTAssertEqual(StubServer.calls.first?.headers["Authorization"], "Bearer session")

        try serve("account-support-empty")
        let none = try await api().history()
        XCTAssertTrue(none.donations.isEmpty && none.subscriptions.isEmpty)
        XCTAssertFalse(none.canManage)
    }

    func testAStatusThisVersionDoesNotKnowIsShownAsUnknownWithoutAPeriod() {
        XCTAssertEqual(GiftsModel.giftStatus("partially_refunded"), "giving.statusUnknown")
        // A monthly status is not a status of a single gift, nor the other way round.
        XCTAssertEqual(GiftsModel.giftStatus("active"), "giving.statusUnknown")
        XCTAssertEqual(GiftsModel.monthlyStatus("succeeded"), "giving.statusUnknown")
        for status in ["on_hold", "canceled", "incomplete_expired"] {
            XCTAssertNil(GiftsModel.period(of: monthly(status)), status)
        }
        XCTAssertNil(GiftsModel.period(of: monthly("active", end: nil)))
    }

    func testAmountsAreDollarsFromCents() {
        let english = Locale(identifier: "en_US")
        XCTAssertEqual(GiftsModel.dollars(2500, locale: english), "$25.00")
        XCTAssertEqual(GiftsModel.dollars(1050, locale: english), "$10.50")
        XCTAssertEqual(GiftsModel.dollars(5, locale: english), "$0.05")
    }

    func testAnotherCurrencyOrAMissingFieldIsNotShown() async throws {
        let foreign = try changed("account-support") { body in
            var gifts = body["subscriptions"] as! [[String: Any]]
            gifts[0]["currency"] = "eur"
            body["subscriptions"] = gifts
        }
        let partial = try changed("account-support") { $0["manageable"] = nil }
        for body in [foreign, partial] {
            answered = body
            let model = GiftsModel(api: api())
            await model.load()
            XCTAssertNil(model.history)
            XCTAssertEqual(model.failure, "giving.loadFailed")
        }
    }

    func testAFailedReadClearsTheGiftsAndSaysWhy() async throws {
        try serve("account-support")
        let model = GiftsModel(api: api())
        await model.load()
        XCTAssertEqual(model.history?.donations.count, 3)
        XCTAssertFalse(model.busy)

        offline = true
        await model.load()
        XCTAssertNil(model.history)
        XCTAssertEqual(model.failure, "member.offline")
        offline = false
        refuse(503, "PAYMENTS_UNAVAILABLE")
        await model.load()
        XCTAssertEqual(model.failure, "giving.unavailable")
        refuse(500, "INTERNAL_ERROR")
        await model.load()
        XCTAssertEqual(model.failure, "giving.loadFailed")

        try serve("account-support-empty")
        await model.load()
        XCTAssertNil(model.failure)
        XCTAssertEqual(model.history?.donations, [])
        XCTAssertFalse(model.busy)
    }

    private func check(_ home: HomeModel) async {
        home.refresh()
        await home.checkingGiving?.value
        await home.loading?.value
    }

    func testTheHomeLinkGoesOnlyWhileTheServerSaysGivingIsOff() async throws {
        PublicStub.answer = { _ in PublicStub.Answer(status: 500) }
        let cache = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: cache) }
        let geography = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../../packages/at-lexicons/src").standardizedFileURL
        let http = StubServer.http()
        let home = HomeModel(repository: DiscoveryRepository(
            baseURL: URL(string: "https://api.example.test")!, geographyDirectory: geography,
            api: PublicStub.api(), cache: DiscoveryCache(directory: cache)),
            givingEnabled: { try await GivingAPI.enabled(over: http) })
        XCTAssertFalse(home.givingOff)

        try serve("support-tiers-off")
        await check(home)
        XCTAssertTrue(home.givingOff)
        XCTAssertEqual(StubServer.calls.map { "\($0.method) \($0.path)" }, ["GET /api/support/tiers"])
        XCTAssertNil(StubServer.calls.first?.headers["Authorization"])
        try serve("support-tiers")
        await check(home)
        XCTAssertFalse(home.givingOff)

        // A check that fails, whatever the reason, keeps the link, also after an "off" answer.
        for failure in [(503, "{}"), (200, "{}")] {
            try serve("support-tiers-off")
            await check(home)
            answered = failure
            await check(home)
            XCTAssertFalse(home.givingOff, "\(failure.0)")
        }
        XCTAssertEqual(GivingPages.give(on: URL(string: "https://web.example.test")!).absoluteString,
                       "https://web.example.test/support")
        XCTAssertEqual(GivingPages.manage(on: URL(string: "https://web.example.test")!).absoluteString,
                       "https://web.example.test/settings")
    }
}
