import XCTest
@testable import PatchworkCore

private struct Contract: Decodable {
    struct Line: Decodable {
        let path, screen: String
        let id: String?
    }
    let links, notifications: [Line]
    let browser: [String]
}

@MainActor
final class LinksTests: XCTestCase {
    private let site = URL(string: "https://patchwork.example")!
    private let me = "did:plc:fictional-member"
    private let notification = "7d1f3c52-0000-4000-8000-000000000101"

    private func contract() throws -> Contract {
        try JSONDecoder().decode(Contract.self, from: Data(StubServer.fixture("app-links").utf8))
    }

    /// The screen and ID that the shared table names.
    private func described(_ target: LinkTarget?) -> [String?] {
        switch target {
        case .listing(let uri)?: ["listing", String(uri.dropFirst(ResourceListing.catalog.count))]
        case .request(let uri)?: ["request", uri]
        case .group(let id)?: ["group", id]
        case .inbox(let id)?: ["inbox", id]
        case .scheduling(let id)?: ["scheduling", id]
        case .chat(let id)?: ["chat", id]
        case .groups?: ["groups", nil]
        case .verification?: ["verification", nil]
        case .organizations?: ["organizations", nil]
        case .moderation?: ["moderation", nil]
        case .notifications?: ["notifications", nil]
        case .settings?: ["settings", nil]
        case nil: ["none", nil]
        }
    }

    func testEveryLineOfTheSharedTable() throws {
        let contract = try contract()
        XCTAssertFalse(contract.links.isEmpty || contract.notifications.isEmpty || contract.browser.isEmpty)
        for line in contract.links {
            XCTAssertEqual(described(AppLinks.publicTarget(line.path)), [line.screen, line.id], line.path)
            XCTAssertEqual(described(AppLinks.notificationTarget(line.path)), [line.screen, line.id], line.path)
        }
        for line in contract.notifications {
            XCTAssertEqual(described(AppLinks.notificationTarget(line.path)), [line.screen, line.id], line.path)
            XCTAssertNil(AppLinks.publicTarget(line.path), line.path)
        }
        for path in contract.browser { XCTAssertNil(AppLinks.publicTarget(path), path) }
    }

    func testUnclearPathsOpenNothing() {
        let id = "7d1f3c52-0000-4000-8000-000000000001"
        for path in ["", "groups?group=\(id)", "//evil.example/groups?group=\(id)", "https://evil.example/groups?group=\(id)",
                     "/groups?group=\(id)&group=\(id)", "/groups?group=\(id)%0A", "/groups?group=\(id) ", "/Groups?group=\(id)",
                     "/chat", "/chat?conversation=x", "/inbox?connection=", "/scheduling", "/places/a\n",
                     "/places/" + String(repeating: "a", count: 101), "/requests/view?uri=at://did:plc:a/app.patchwork.other/b"] {
            XCTAssertNil(AppLinks.notificationTarget(path), path)
        }
    }

    func testOnlyTheAppsOwnWebsiteIsRead() {
        func path(_ url: String) -> String? { AppLinks.path(of: URL(string: url)!, on: site) }
        XCTAssertEqual(path("https://patchwork.example/places/a?x=1#y"), "/places/a?x=1")
        XCTAssertEqual(path("https://PATCHWORK.example:443/places/a"), "/places/a")
        for url in ["http://patchwork.example/places/a", "https://patchwork.example:8443/places/a", "https://patchwork.example.evil.example/places/a",
                    "https://me@patchwork.example/places/a", "patchwork://patchwork.example/places/a"] { XCTAssertNil(path(url), url) }
        XCTAssertEqual(AppLinks.page("/settings", on: site)?.absoluteString, "https://patchwork.example/settings")
        for path in ["//evil.example", "https://evil.example", ".evil.example", "@evil.example"] {
            XCTAssertNil(AppLinks.page(path, on: site), path)
        }
    }

    func testAnOpenedAddressBecomesOneArrivalOrGoesToTheBrowser() throws {
        let arrivals = Arrivals()
        for line in try contract().links {
            XCTAssertNil(arrivals.opened(URL(string: "https://patchwork.example" + line.path)!, on: site, member: me))
            let arrival = try XCTUnwrap(arrivals.take())
            XCTAssertEqual(described(AppLinks.publicTarget(line.path)).first, line.screen)
            XCTAssertEqual(arrival.did, me)
            XCTAssertNil(arrivals.take())
        }
        for path in try contract().browser {
            let url = URL(string: "https://patchwork.example" + path)!
            XCTAssertEqual(arrivals.opened(url, on: site, member: me), url)
            XCTAssertNil(arrivals.next)
        }
        XCTAssertNil(arrivals.opened(URL(string: "https://evil.example/places/a")!, on: site, member: nil))
        XCTAssertNil(arrivals.next)
    }

    func testATapCarriesOnlyTheNotificationID() {
        let arrivals = Arrivals()
        arrivals.tapped(["notificationId": notification.uppercased(), "actionUrl": "/account/delete", "link": "https://evil.example",
                         "aps": ["alert": "Fictional canary"]], owner: me)
        XCTAssertEqual(arrivals.take(), Arrival(what: .notification(notification), did: me))
        for message in [[:], ["notificationId": "x"], ["notificationId": 7], ["actionUrl": "/inbox"]] as [[AnyHashable: Any]] {
            arrivals.tapped(message, owner: me)
            XCTAssertNil(arrivals.next)
        }
    }

    func testAnArrivalWaitsOnlyForThePersonItWasFor() {
        let group = Arrival(what: .link(.group("a")), did: me), anyone = Arrival(what: .link(.group("a")), did: nil)
        XCTAssertTrue(group.isFor(me) && anyone.isFor("did:plc:other"))
        XCTAssertFalse(group.isFor("did:plc:other"))
        XCTAssertNil(group.publicTarget)
        let listing = Arrival(what: .link(.listing("a")), did: me)
        XCTAssertTrue(listing.isFor("did:plc:other"))
        XCTAssertEqual(listing.publicTarget, .listing("a"))
        // Its list says itself that it was for another account.
        XCTAssertTrue(Arrival(what: .notification(notification), did: me).isFor("did:plc:other"))
    }

    func testAgreementCountsForOneArrival() {
        let arrivals = Arrivals()
        arrivals.tapped(["notificationId": notification], owner: me)
        arrivals.agree()
        XCTAssertTrue(arrivals.agreed)
        _ = arrivals.take()
        XCTAssertFalse(arrivals.agreed)
    }
}
