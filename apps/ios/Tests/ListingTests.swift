import XCTest
@testable import PatchworkCore

private let uri = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
private let now = Date(timeIntervalSince1970: 1_794_830_400) // 2026-11-16T12:00:00Z

final class ListingTests: XCTestCase {
    override func setUp() {
        StubServer.calls = []
    }

    private func fixture(_ name: String = "listing-detail") throws -> String {
        try StubServer.fixture(name)
    }

    /// The shared answer with its one row, or a part of that row, changed.
    private func changed(_ name: String = "listing-detail", part: String? = nil,
                         _ change: (inout [String: Any]) -> Void) throws -> Data {
        var body = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(fixture(name).utf8)) as? [String: Any])
        var row = try XCTUnwrap((body["results"] as? [[String: Any]])?.first)
        if let part {
            var value = try XCTUnwrap(row[part] as? [String: Any])
            change(&value)
            row[part] = value
        } else {
            change(&row)
        }
        body["results"] = [row]
        return try JSONSerialization.data(withJSONObject: body)
    }

    private func listing(_ name: String = "listing-detail") throws -> ResourceListing {
        try ResourceListing.decode(Data(fixture(name).utf8), uri: uri, now: now)
    }

    private func repository() -> DiscoveryRepository {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [StubServer.self]
        return DiscoveryRepository(
            baseURL: URL(string: "https://api.example.test/api")!,
            geographyDirectory: FileManager.default.temporaryDirectory,
            api: PublicAPI(session: PublicAPI.makeSession(configuration)))
    }

    func testEveryOpeningReadsAFreshAnswerWithoutASession() async throws {
        let answers = [try fixture(), try fixture("listing-detail-no-address")]
        StubServer.answer = { _ in (200, answers[StubServer.calls.count - 1]) }
        let repository = repository()

        let first = try await repository.listing(uri: uri, dataset: .community, now: now)
        XCTAssertEqual(first.address?.street, "100 Example Street, Example City, IL 60000")
        XCTAssertNil(first.address?.lastChecked)
        XCTAssertEqual(first.source?.providerConfirmedAt, "2026-11-12T12:00:00.000Z")
        XCTAssertEqual(first.source?.claimStatus, "unclaimed")
        XCTAssertEqual(first.hours, "Tuesdays, 10 to 2 (fictional).")
        XCTAssertTrue(first.visitNotes.hasPrefix("Bring a bag."))
        // The second answer withholds the address, so nothing from the first one remains.
        let second = try await repository.listing(uri: uri, dataset: .community, now: now)
        XCTAssertNil(second.address)

        let calls = StubServer.calls
        XCTAssertEqual(calls.count, 2)
        XCTAssertTrue(calls[0].path.hasPrefix("/api/query/directory-resource?uri=at"), calls[0].path)
        XCTAssertTrue(calls[0].path.hasSuffix("&dataset=community"), calls[0].path)
        XCTAssertNil(calls[0].headers["Authorization"])
        XCTAssertNil(calls[0].headers["Cookie"])
    }

    func testGoneUnavailableAndWrongAnswersAreFailures() async throws {
        let other = String(decoding: try changed { $0["uri"] = uri + "-other" }, as: UTF8.self)
        let cases: [(Int, String, DiscoveryFailure)] = [
            (404, try fixture("error-internal"), .notFound), (503, try fixture("error-maintenance"), .maintenance),
            (500, try fixture("error-internal"), .failed), (200, "{\"results\":[]}", .failed), (200, other, .failed)
        ]
        for (status, body, expected) in cases {
            StubServer.answer = { _ in (status, body) }
            do {
                _ = try await repository().listing(uri: uri, dataset: .all, now: now)
                XCTFail("Expected \(expected)")
            } catch {
                XCTAssertEqual(error as? DiscoveryFailure, expected, body)
            }
        }
    }

    func testAnExpiredAddressKeepsItsLastCheckAndAnUnconfirmedOneIsAbsent() throws {
        let expired = try listing("listing-detail-expired")
        XCTAssertEqual(expired.address?.street, "100 Example Street, Example City, IL 60000")
        XCTAssertEqual(expired.address?.lastChecked, "2026-05-04T00:00:00.000Z")
        XCTAssertEqual(expired.directions?.absoluteString, "https://maps.apple.com/?daddr=41.0,-87.0")

        let withheld = try listing("listing-detail-no-address")
        XCTAssertNil(withheld.address)
        // The approximate point in the answer is not somewhere to send a person.
        XCTAssertNil(withheld.directions)
    }

    func testAReviewedAddressNeedsACurrentApprovalAndBrokenOnesAreWithheld() throws {
        func address(_ change: (inout [String: Any]) -> Void) throws -> ListingAddress? {
            try ResourceListing.decode(changed(part: "exactPublicAddress", change), uri: uri, now: now).address
        }
        func reviewed(_ expires: String) throws -> ListingAddress? {
            try address { $0["kind"] = "exact-public-resource"; $0["approvalExpiresAt"] = expires }
        }
        XCTAssertNotNil(try reviewed("2027-01-01T00:00:00.000Z"))
        XCTAssertNil(try reviewed("2026-11-16T12:00:00.000Z"))
        XCTAssertNil(try reviewed("not a date"))
        XCTAssertNil(try address { $0["kind"] = "future-kind" })
        XCTAssertNil(try address { $0["streetAddress"] = " " })
        XCTAssertNil(try address { $0["latitude"] = nil })
        XCTAssertNil(try address { $0["longitude"] = 181 })
    }

    func testOnlyDigitsBecomeACallAndOnlyWebLinksWithAHostOpen() throws {
        var listing = try listing()
        XCTAssertEqual(listing.telephone?.absoluteString, "tel:+12025550100")
        listing.phone = " (202) 555.0100 "
        XCTAssertEqual(listing.telephone?.absoluteString, "tel:2025550100")
        for phone in ["", "988;ext=1", "tel:988", "*67 555", "call us", "+1-202-555-0100,,9", "((()))",
                      String(repeating: "1", count: 31), "\u{0661}\u{0662}\u{0663}"] {
            listing.phone = phone
            XCTAssertNil(listing.telephone, phone)
        }

        XCTAssertEqual(ResourceListing.webLink("https://resources.example.test/info")?.absoluteString,
                       "https://resources.example.test/info")
        XCTAssertNotNil(ResourceListing.webLink(" http://resources.example.test "))
        for url in ["", "javascript:alert(1)", "file:///private/a", "intent://x#Intent;end", "tel:988", "https://",
                    "https://someone:secret@example.test/", "//example.test", "example.test", "https:example.test",
                    "https://exa mple.test/", "https://example.test\\@other.test/", "https://example.test:99999/"] {
            XCTAssertNil(ResourceListing.webLink(url), url)
        }
    }

    func testDemoListingsOfferNoWayToActAndUnknownValuesDoNotFail() throws {
        let demo = try ResourceListing.decode(changed { $0["recordOrigin"] = "synthetic" }, uri: uri, now: now)
        XCTAssertTrue(demo.isDemo)
        XCTAssertNil(demo.telephone)
        XCTAssertNil(demo.website)
        XCTAssertNil(demo.directions)

        let future = try ResourceListing.decode(changed {
            $0["operationalStatus"] = "future"
            $0["category"] = "future"
            $0["recordOrigin"] = "future"
            $0["unexpected"] = "ignored"
        }, uri: uri, now: now)
        XCTAssertEqual(future.operationalStatus, "future")
        XCTAssertFalse(future.isDemo)
    }

    func testTheSavedSummaryNeverHasAnAddressOrDirections() throws {
        let page = try PublicDiscoveryDecoder.page(Data(fixture().utf8), for: DiscoveryQuery(.resources), fetchedAt: now)
        let saved = ResourceListing(saved: try XCTUnwrap(page.listings.first))
        XCTAssertNil(saved.address)
        XCTAssertNil(saved.directions)
        XCTAssertEqual(saved.telephone?.absoluteString, "tel:+12025550100")
        XCTAssertEqual(saved.source?.name, "Fictional source")
    }

    func testTheSharedLinkIsTheListingPageOrTheDirectoryForOneWithoutAPage() {
        let web = URL(string: "https://web.example.test/")!
        XCTAssertEqual(ResourceListing.shareURL(web: web, uri: uri).absoluteString,
                       "https://web.example.test/places/fictional-community-kitchen")
        let member = "at://did:example:member/app.patchwork.directory.resource/one"
        XCTAssertEqual(ResourceListing.shareURL(web: web, uri: member).absoluteString,
            "https://web.example.test/resources?resource=at%3A%2F%2Fdid%3Aexample%3Amember%2Fapp.patchwork.directory.resource%2Fone")
        // Not an ID the web app serves as a page.
        let other = uri.replacingOccurrences(of: "fictional-community-kitchen", with: "Not_A_Page")
        XCTAssertTrue(ResourceListing.shareURL(web: web, uri: other).absoluteString.contains("/resources?resource="))
    }

    func testDaysAreWrittenInTheChosenLanguage() {
        let english = Locale(identifier: "en_US")
        // A retrieval is recorded as a UTC day, which must not move west of Greenwich.
        XCTAssertEqual(ResourceListing.day("2026-05-04T00:00:00.000Z", utc: true, locale: english), "May 4, 2026")
        let spanish = ResourceListing.day("2026-05-04T00:00:00.000Z", utc: true, locale: Locale(identifier: "es_US"))
        XCTAssertTrue(spanish?.contains("may") == true && spanish?.contains("4") == true, spanish ?? "nil")
        XCTAssertNil(ResourceListing.day("not a date", utc: true, locale: english))
    }
}
