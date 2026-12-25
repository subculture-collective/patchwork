import Foundation

/// Requests about the signed-in member's own directory records. They throw `RequestFailure`. Each change
/// takes the key that the server applies once.
struct OwnListingsAPI {
    let api: MemberAPI
    let did: String

    private static let path = "/at/directory-resources"

    /// A save or a delete, which names the version it changes.
    private struct Change: Encodable {
        let uri, expectedCid: String
        var record: OwnRecord?
    }

    /// Whether the record is in this account. The server refuses a change to any other.
    static func owns(_ uri: String, by did: String) -> Bool {
        !did.isEmpty && uri.hasPrefix("at://\(did)/app.patchwork.directory.resource/")
    }

    func read(_ uri: String) async throws -> OwnListing {
        let listing: OwnListing = try await api.get(Self.path, query: [URLQueryItem(name: "uri", value: uri)])
        try confirm(listing.uri == uri && !listing.cid.isEmpty)
        return listing
    }

    /// The server names the new record after the key.
    func publish(_ record: OwnRecord, key: String) async throws {
        let listing: OwnListing = try await api.send("POST", Self.path, body: record, idempotencyKey: key)
        try confirm(Self.owns(listing.uri, by: did) && !listing.cid.isEmpty)
    }

    func save(_ current: OwnListing, _ record: OwnRecord, key: String) async throws {
        let body = Change(uri: current.uri, expectedCid: current.cid, record: record)
        let listing: OwnListing = try await api.send("PUT", Self.path, body: body, idempotencyKey: key)
        try confirm(listing.uri == current.uri)
    }

    func delete(_ current: OwnListing, key: String) async throws {
        let body = Change(uri: current.uri, expectedCid: current.cid)
        let _: NoAnswer = try await api.send("DELETE", Self.path, body: body, idempotencyKey: key)
    }

    /// An answer about something else than what was asked proves nothing.
    private func confirm(_ matches: Bool) throws {
        if !matches { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
    }
}
