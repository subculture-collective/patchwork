import Foundation
import XCTest
@testable import PatchworkCore

private let packages = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    .appendingPathComponent("../../../packages").standardizedFileURL
private let geographyDirectory = packages.appendingPathComponent("at-lexicons/src")
private let start = Date(timeIntervalSince1970: 1_800_000_000)

private func answer(_ name: String, status: Int = 200) -> PublicStub.Answer {
    let file = packages.appendingPathComponent("mobile-contracts/fixtures/\(name).json")
    return PublicStub.Answer(status: status, body: (try? Data(contentsOf: file)) ?? Data())
}

/// Nearby places and requests, against the shared fixtures.
final class HomeTests: XCTestCase {
    private var directory: URL!

    override func setUp() {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        PublicStub.requests = []
        listed()
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: directory)
    }

    private func listed() {
        PublicStub.answer = {
            answer($0.url?.path == "/query/directory" ? "discovery-resources-nearby" : "feed-area")
        }
    }

    @MainActor private func model() -> HomeModel {
        HomeModel(repository: DiscoveryRepository(
            baseURL: URL(string: "https://api.example.test")!, geographyDirectory: geographyDirectory,
            api: PublicStub.api(), cache: DiscoveryCache(directory: directory, now: { start })))
    }

    @MainActor private func load(_ model: HomeModel) async {
        model.refresh()
        await model.loading?.value
    }

    private func sent(_ path: String) -> [String: String] {
        let url = PublicStub.requests.last { $0.url?.path == path }?.url
        let items = url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false)?.queryItems } ?? []
        return Dictionary(uniqueKeysWithValues: items.map { ($0.name, $0.value ?? "") })
    }

    private func listings(_ phase: HomeModel.Phase) throws -> NearbyListings {
        guard case .loaded(let listings) = phase else { throw DiscoveryFailure.failed }
        return listings
    }

    @MainActor func testThePreviewAreaIsDowntownChicagoAndItsCopyIsKept() async throws {
        let model = model()
        await load(model)
        var found = try listings(model.phase)
        XCTAssertEqual(found.places.map(\.title), ["Fictional Community Kitchen"])
        XCTAssertEqual(found.requests?.map(\.title), ["Share spare groceries"])
        XCTAssertEqual(found.requests?.first?.updatedAt, "2026-11-15T12:00:00.000Z")
        XCTAssertNotNil(found.places.first?.distanceKm)
        XCTAssertNil(found.savedBecause)
        for path in ["/query/directory", "/query/feed"] {
            XCTAssertEqual(sent(path)["latitude"], "41.885")
            XCTAssertEqual(sent(path)["longitude"], "-87.623")
            XCTAssertNil(sent(path)["postalCode"])
        }
        XCTAssertEqual(sent("/query/feed")["status"], "open")
        XCTAssertEqual(sent("/query/feed")["postType"], "request")

        PublicStub.answer = { _ in PublicStub.Answer(status: 500) }
        await load(model)
        found = try listings(model.phase)
        XCTAssertEqual(found.savedBecause, .failed)
        XCTAssertEqual(found.places.count, 1)
    }

    @MainActor func testAnUnknownZIPChangesNothingAndSendsNothing() async throws {
        let model = model()
        await load(model)
        let before = PublicStub.requests.count

        for entry in ["00000", "6060", "Chicago", ""] {
            await model.find(entry)
            XCTAssertTrue(model.unknownZIP, entry)
        }
        XCTAssertEqual(model.zip, "")
        XCTAssertEqual(PublicStub.requests.count, before)
        XCTAssertNoThrow(try listings(model.phase))
        model.editZIP()
        XCTAssertFalse(model.unknownZIP)

        await model.find(" 60601 ")
        XCTAssertEqual(model.zip, "60601")
        await model.loading?.value
        XCTAssertEqual(sent("/query/feed")["postalCode"], "60601")
        // Places have no ZIP of their own, so the ZIP's public point is searched.
        XCTAssertNotEqual(sent("/query/directory")["latitude"], "41.885")
        XCTAssertNotNil(sent("/query/directory")["latitude"])
    }

    @MainActor func testFailedEmptyAndMissingRequestsAreDistinct() async throws {
        let model = model()
        PublicStub.answer = { _ in PublicStub.Answer(status: 500) }
        await load(model)
        XCTAssertEqual(model.phase, .failed(.failed))

        PublicStub.answer = { _ in answer("error-maintenance", status: 503) }
        await load(model)
        XCTAssertEqual(model.phase, .failed(.maintenance))

        PublicStub.answer = {
            $0.url?.path == "/query/directory" ? answer("discovery-resources-nearby") : PublicStub.Answer(status: 500)
        }
        await load(model)
        XCTAssertNil(try listings(model.phase).requests)
        XCTAssertEqual(try listings(model.phase).places.count, 1)

        PublicStub.answer = { _ in answer("feed-empty") }
        await model.find("60601")
        await model.loading?.value
        XCTAssertEqual(try listings(model.phase).places, [])
        XCTAssertEqual(try listings(model.phase).requests, [])
    }

    func testTheLinksNeedNoRequest() {
        XCTAssertEqual(HomeLinks.crisisNumbers.map(HomeLinks.call), ["tel:911", "tel:988", "tel:211"])
        let origin = URL(string: "https://web.example.test")!
        XCTAssertEqual(HomeLinks.LegalPage.allCases.map { HomeLinks.legal($0, on: origin).absoluteString }, [
            "https://web.example.test/legal/terms", "https://web.example.test/legal/privacy",
            "https://web.example.test/legal/community-guidelines"
        ])
        XCTAssertEqual(HomeLinks.support, "mailto:info@subcult.tv")
    }

    @MainActor func testTheDirectoryShowsASearchBegunOnTheHomeScreen() async throws {
        let repository = DiscoveryRepository(
            baseURL: URL(string: "https://api.example.test")!, geographyDirectory: geographyDirectory,
            api: PublicStub.api(), cache: DiscoveryCache(directory: directory, now: { start }))
        let browser = DiscoveryBrowser(repository: repository, location: StandInLocation())
        browser.show(HomeModel.places("60601"))
        await browser.loading?.value
        XCTAssertEqual(browser.draft.kind, .resources)
        XCTAssertEqual(browser.draft.postalCode, "60601")
        XCTAssertEqual(browser.applied, HomeModel.places("60601"))
        // Appearing afterwards does not replace it with the first search.
        browser.start()
        XCTAssertEqual(browser.applied, HomeModel.places("60601"))
    }
}
