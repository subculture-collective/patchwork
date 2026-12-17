import XCTest
@testable import PatchworkTransport

final class ReadbackTests: XCTestCase {
    private func fixture(_ name: String) throws -> Data {
        let directory = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        return try Data(contentsOf: directory.appendingPathComponent(
            "../../../packages/mobile-contracts/fixtures/\(name).json"))
    }

    func testPublication() throws {
        let cases: [(String, PublicationPage.Request.State)] = [
            ("projected", .projected), ("indexing", .indexing), ("sync-pending", .syncPending),
            ("conflict", .conflict), ("failed", .failed)
        ]
        for (name, state) in cases {
            let page = try Readback.decode(PublicationPage.self, from: fixture("publication-\(name)"))
            let request = try XCTUnwrap(page.requests.first)
            XCTAssertEqual(request.publicationState, state, name)
            XCTAssertEqual(request.publication, state == .projected ? .projected : .pending, name)
        }
        let deleted = try Readback.decode(PublicationPage.self, from: fixture("publication-deleted"))
        XCTAssertTrue(deleted.requests.isEmpty)
    }

    func testConnectionsAndNullableFields() throws {
        let mine = try Readback.decode(ConnectionPage.self, from: fixture("connection-mine"))
        let active = try XCTUnwrap(mine.connections.first)
        XCTAssertEqual(active.status, .active)
        XCTAssertNil(active.completedAt)
        let closed = try Readback.decode(ConnectionPage.self, from: fixture("connection-closed"))
        XCTAssertEqual(closed.connections.first?.status, .completed)
        XCTAssertNotNil(closed.connections.first?.completedAt)
        let page = try Readback.decode(MessagePage.self, from: fixture("connection-messages"))
        let message = try XCTUnwrap(page.messages.first)
        XCTAssertNil(message.deliveryState)
        XCTAssertNil(message.redactedAt)
        XCTAssertEqual(page.nextCursor, 2)
    }

    func testAuthorizationFailures() throws {
        let auth = try Readback.decode(ErrorResponse.self, from: fixture("error-auth"))
        XCTAssertEqual(auth.error.code, "AUTHENTICATION_REQUIRED")
        let blocked = try Readback.decode(ErrorResponse.self, from: fixture("connection-inaccessible"))
        XCTAssertEqual(blocked.error.code, "CHAT_PARTICIPANTS_BLOCKED")
    }

    func testUnknownStates() throws {
        let mine = String(decoding: try fixture("connection-mine"), as: UTF8.self)
            .replacingOccurrences(of: "\"active\"", with: "\"future\"")
        let connections = try Readback.decode(ConnectionPage.self, from: Data(mine.utf8))
        XCTAssertEqual(connections.connections.first?.status, .unknown)
        let projected = String(decoding: try fixture("publication-projected"), as: UTF8.self)
            .replacingOccurrences(of: "\"projected\"", with: "\"future\"")
        let page = try Readback.decode(PublicationPage.self, from: Data(projected.utf8))
        XCTAssertEqual(page.requests.first?.publicationState, .unknown)
        XCTAssertEqual(page.requests.first?.publication, .unknown)
    }

    func testMissingRequiredFieldReturnsOnlyGenericError() throws {
        let invalid = String(decoding: try fixture("connection-mine"), as: UTF8.self)
            .replacingOccurrences(of: "\"counterpartDid\"", with: "\"removed\"")
        do {
            _ = try Readback.decode(ConnectionPage.self, from: Data(invalid.utf8))
            XCTFail("Accepted a connection without counterpartDid")
        } catch TransportError.invalidResponse {
            return
        } catch {
            XCTFail("Unexpected decoder error")
        }
    }
}
