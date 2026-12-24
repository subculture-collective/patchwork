import CryptoKit
import Foundation

/// The public record, as the server takes and sends it. It has no field for accessibility tags, a time
/// window or a position.
struct AidPostRecord: Codable, Equatable {
    struct Location: Codable, Equatable {
        var countryCode: String?
        var postalCode: String?
        var countyId: String?
        /// The server adds this to what it sends back. The app never sends it.
        var areaLabel: String?
    }

    var type = "app.patchwork.aid.post"
    var version: String
    var postType: String?
    var title, description, category, urgency, status: String
    var location: Location
    var createdAt: String
    var updatedAt: String?

    private enum CodingKeys: String, CodingKey {
        case type = "$type"
        case version, postType, title, description, category, urgency, status, location, createdAt, updatedAt
    }
}

/// What a draft publishes: the form's public fields, trimmed as the web form does before sending.
struct NormalizedPost: Equatable {
    let kind: PostKind
    let title, details: String
    let category: AidCategory
    /// One of the record's four levels.
    let urgency: String
    /// The ZIP to publish, or nil when the county is shown instead.
    let postalCode: String?
    let countyId: String

    /// The record, over `current` when it changes a published post. The area is a ZIP or a county,
    /// never a position.
    func record(at time: String, over current: AidPostRecord? = nil) -> AidPostRecord {
        AidPostRecord(
            version: postalCode == nil ? "3.0.0" : "2.0.0",
            postType: current == nil ? (kind == .offer ? "offer" : nil) : current?.postType,
            title: title, description: details, category: category.rawValue, urgency: urgency,
            status: current?.status ?? "open",
            location: .init(countryCode: "US", postalCode: postalCode, countyId: postalCode == nil ? countyId : nil),
            createdAt: current?.createdAt ?? time, updatedAt: time)
    }

    /// Two posts with the same digest publish the same thing.
    var digest: String {
        let parts = [kind.rawValue, title, details, category.rawValue, urgency, postalCode ?? "",
                     postalCode == nil ? countyId : ""]
        return SHA256.hash(data: Data(parts.joined(separator: "\0").utf8)).map { String(format: "%02x", $0) }.joined()
    }
}

/// Times as the server reads them, for example `2026-12-24T09:00:00.123Z`.
enum ServerTime {
    static func now() -> String { Date().formatted(Date.ISO8601FormatStyle(includingFractionalSeconds: true)) }
}

/// One try at publishing. The server applies `key` once, and only for the same content and time, so a
/// retry repeats both. `digest` says which content it was, and holds no text of its own.
struct PublishAttempt: Codable, Equatable {
    let key, at, digest: String

    var isValid: Bool {
        key.wholeMatch(of: #/[a-z0-9-]{1,64}/#) != nil && digest.wholeMatch(of: #/[0-9a-f]{64}/#) != nil
    }
}

extension PublishAttempt {
    init(_ post: NormalizedPost) {
        self.init(key: UUID().uuidString.lowercased(), at: ServerTime.now(), digest: post.digest)
    }
}

/// Why the server refused what was written, or why nothing was sent.
enum PostRefusal: Equatable {
    case area, privateDetails, emergency, tooLong, review, invalid, safetyUnavailable
    /// The draft could not be saved first.
    case unsaved
    /// Anything else, with the server's code.
    case other(String)
}

extension RequestFailure {
    private static let refusals: Set = [
        "INVALID_COMMAND", "INVALID_RECORD", "INVALID_URI", "NOT_FOUND", "POSTAL_CODE_REQUIRED",
        "POST_TYPE_FIXED", "MAINTENANCE_MODE_ACTIVE", "SUBMISSION_SAFETY_UNAVAILABLE", "REVISION_CONFLICT",
    ]

    /// The server said no and changed nothing. After any other failure the change may have gone through.
    var changedNothing: Bool { [401, 403, 404, 409, 422, 429].contains(status) || Self.refusals.contains(code) }

    /// Whether this answer settles a try at publishing. After an earlier try without an answer, only the
    /// safety review does: the server repeats its first decision for a key, so that try was refused too.
    func settlesPublishing(retry: Bool) -> Bool {
        retry ? status == 422 : changedNothing && status != 409 && code != "REVISION_CONFLICT"
    }

    var postRefusal: PostRefusal {
        switch code {
        case "US_LOCATION_REQUIRED", "APPROXIMATE_LOCATION_REQUIRED", "POSTAL_CODE_REQUIRED": .area
        case "SENSITIVE_DATA_REVIEW": .privateDetails
        case "EMERGENCY_INTENT_REVIEW": .emergency
        case "SUBMISSION_TOO_LONG": .tooLong
        case "SUBMISSION_SAFETY_UNAVAILABLE": .safetyUnavailable
        case "INVALID_COMMAND", "INVALID_RECORD": .invalid
        default: status == 422 ? .review : .other(code)
        }
    }
}
