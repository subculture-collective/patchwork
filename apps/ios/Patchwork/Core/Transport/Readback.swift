import Foundation

enum TransportError: Error { case invalidResponse }

enum Readback {
    static func decode<T: Decodable>(_ type: T.Type, from data: Data) throws -> T {
        do {
            return try JSONDecoder().decode(type, from: data)
        } catch {
            // Decoder diagnostics can include private response values.
            throw TransportError.invalidResponse
        }
    }
}

protocol TransportState: RawRepresentable, Decodable where RawValue == String {
    static var unknown: Self { get }
}

extension TransportState {
    init(from decoder: Decoder) throws {
        let value = try decoder.singleValueContainer().decode(String.self)
        self = Self(rawValue: value) ?? .unknown
    }
}

struct PublicationPage: Decodable {
    struct Request: Decodable {
        enum State: String, TransportState {
            case projected, indexing, failed, conflict, unknown
            case syncPending = "sync_pending"
        }
        enum Publication: String, TransportState {
            case projected, pending, unknown
        }
        let uri, title, status, postType: String
        let sourceCid, sourceWrittenAt: String?
        let publicationState: State
        let publication: Publication
    }
    let page, pageSize, total: Int
    let hasNextPage: Bool
    let requests: [Request]
}

struct ConnectionPage: Decodable {
    struct Connection: Decodable {
        enum Status: String, TransportState {
            case active, completed, unknown
        }
        let id, offerId, requestUri, requesterDid, helperDid, counterpartDid: String
        let status: Status
        let acceptedAt, updatedAt: String
        let completedAt: String?
    }
    let connections: [Connection]
}

struct MessagePage: Decodable {
    struct Message: Decodable {
        let id, conversationId, authorDid, body, status, createdAt: String
        let sequence: Int
        let deliveryState, redactedAt: String?
    }
    let messages: [Message]
    let nextCursor: Int?
}

struct ErrorResponse: Decodable {
    struct Failure: Decodable {
        let code, message: String
        let requestId: String?
    }
    let error: Failure
}
