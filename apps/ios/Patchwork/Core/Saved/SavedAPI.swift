import Foundation

/// One thing a member saved.
struct SavedItem: Decodable, Equatable, Identifiable {
    enum Kind: String, TransportState {
        case resource, search, unknown
    }

    let id: String
    let kind: Kind
    var resourceUri: String?
    /// Empty once the server no longer publishes the resource.
    var name = ""
    /// Nil for a resource, or a search that cannot be read at all.
    var search: SavedSearch?
    var alertsEnabled = false

    private enum Field: String, CodingKey {
        case id, kind, resourceUri, name, search, alertsEnabled
    }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: Field.self)
        id = try values.decode(String.self, forKey: .id)
        kind = try values.decode(Kind.self, forKey: .kind)
        resourceUri = try values.decodeIfPresent(String.self, forKey: .resourceUri)
        name = try values.decodeIfPresent(String.self, forKey: .name) ?? ""
        search = try? values.decodeIfPresent(SavedSearch.self, forKey: .search)
        alertsEnabled = try values.decodeIfPresent(Bool.self, forKey: .alertsEnabled) ?? false
    }
}

/// The member's saved resources and searches.
struct SavedAPI {
    let member: MemberAPI

    private static let path = "/account/saved-discovery"

    func list() async throws -> [SavedItem] {
        struct Answer: Decodable { let items: [SavedItem] }
        let answer: Answer = try await member.get(Self.path)
        return answer.items
    }

    /// Saving the same thing again changes nothing.
    func save(_ input: SaveInput, key: String) async throws {
        struct Answer: Decodable { let id: String }
        let _: Answer = try await member.send("PUT", Self.path, body: input, idempotencyKey: key)
    }

    func remove(_ id: String, key: String) async throws {
        struct Body: Encodable { let id: String }
        let _: NoAnswer = try await member.send("DELETE", Self.path, body: Body(id: id), idempotencyKey: key)
    }

    func setAlerts(_ id: String, _ enabled: Bool, key: String) async throws {
        struct Body: Encodable {
            let id: String
            let enabled: Bool
        }
        let _: NoAnswer = try await member.send("PUT", Self.path + "/alerts", body: Body(id: id, enabled: enabled),
                                                idempotencyKey: key)
    }
}
