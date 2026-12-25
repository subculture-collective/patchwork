import Foundation

/// One private file of the member's, as the server lists it.
struct Attachment: Decodable, Equatable, Identifiable {
    let id, purpose: String
    let subjectRef: String?
    let filename: String
    let byteSize: Int
    let status, uploadExpiresAt: String

    enum State: Equatable {
        case notUploaded, expired, waiting, scanning, retry, ready, quarantined, removing, unknown

        /// The server holds the file, so it counts against the post's limit.
        var uploaded: Bool { self != .notUploaded && self != .expired }
    }

    func state(at now: Date) -> State {
        switch status {
        case "authorized":
            let expires = try? Date(uploadExpiresAt, strategy: Date.ISO8601FormatStyle(includingFractionalSeconds: true))
            return expires.map { $0 <= now } == true ? .expired : .notUploaded
        case "uploaded": return .waiting
        case "scanning": return .scanning
        case "retry": return .retry
        case "clean": return .ready
        case "quarantined": return .quarantined
        case "deletion-pending", "deleted": return .removing
        default: return .unknown
        }
    }
}

/// What a private file is for.
enum FilePurpose: Equatable {
    /// One of the member's own posts, by its address.
    case post(String)
    /// Evidence for the member's verification applications.
    case evidence

    var name: String {
        switch self {
        case .post: "aid-post"
        case .evidence: "verification-evidence"
        }
    }

    var subject: String? {
        if case .post(let uri) = self { uri } else { nil }
    }

    /// Only the apps limit a post's files. Evidence has only the server's limit for the whole account.
    var limit: Int? { self == .evidence ? nil : 5 }
}

/// Permission to send one file, for a few minutes.
struct UploadGrant: Decodable {
    struct Permit: Decodable { let token: String }
    let attachment: Attachment
    let upload: Permit
}

/// Requests about the member's own private files. They throw `RequestFailure`.
struct AttachmentsAPI {
    let api: MemberAPI

    private struct List: Decodable { let attachments: [Attachment] }
    private struct Stored: Decodable { let attachment: Attachment }
    private struct Access: Decodable {
        struct Address: Decodable { let url: String }
        let attachment: Attachment
        let access: Address
    }
    private struct Authorize: Encodable {
        let filename, declaredMime: String
        let byteSize: Int
        let purpose: String
        let subjectRef: String?

        enum CodingKeys: CodingKey { case filename, declaredMime, byteSize, purpose, subjectRef }

        // The server wants `subjectRef` named even when there is no subject.
        func encode(to encoder: Encoder) throws {
            var values = encoder.container(keyedBy: CodingKeys.self)
            try values.encode(filename, forKey: .filename)
            try values.encode(declaredMime, forKey: .declaredMime)
            try values.encode(byteSize, forKey: .byteSize)
            try values.encode(purpose, forKey: .purpose)
            try values.encode(subjectRef, forKey: .subjectRef)
        }
    }
    private struct Read: Encodable { let attachmentId: String }
    private struct Deleted: Decodable { let attachmentId: String }
    private struct Empty: Encodable {}

    func list(for purpose: FilePurpose) async throws -> [Attachment] {
        let answer: List = try await api.get("/attachments")
        try answer.attachments.forEach { try confirm(Self.isID($0.id)) }
        return answer.attachments.filter {
            $0.purpose == purpose.name && (purpose.subject == nil || $0.subjectRef == purpose.subject)
        }
    }

    func authorize(_ file: PickedFile, for purpose: FilePurpose, key: String) async throws -> UploadGrant {
        let body = Authorize(filename: file.name, declaredMime: file.kind.rawValue, byteSize: file.content.count,
                             purpose: purpose.name, subjectRef: purpose.subject)
        let grant: UploadGrant = try await api.send("POST", "/attachments/uploads", body: body, idempotencyKey: key)
        // Both go into the next request, so neither may hold anything else.
        try confirm(Self.isID(grant.attachment.id) && !grant.upload.token.isEmpty
            && grant.upload.token.allSatisfy { ("!"..."~").contains($0) })
        return grant
    }

    /// Returns only when the server confirms that it has the file.
    func upload(_ file: PickedFile, _ grant: UploadGrant) async throws {
        let stored: Stored = try await api.upload(
            "/attachments/uploads/\(grant.attachment.id)", file: file.content,
            headers: ["Content-Type": file.kind.rawValue, "x-patchwork-upload-token": grant.upload.token])
        try confirm(stored.attachment.id == grant.attachment.id && stored.attachment.status == "uploaded")
    }

    /// Asks for a short-lived address and reads the file at once. The address is kept nowhere. Only its
    /// expiry and signature are used, with this app's own server, so the session goes nowhere else.
    func read(_ id: String) async throws -> Data {
        let answer: Access = try await api.send("POST", "/attachments/access", body: Read(attachmentId: id),
                                                idempotencyKey: UUID().uuidString.lowercased())
        let path = "/attachments/content/\(id)"
        let address = URLComponents(string: answer.access.url)
        let query = (address?.queryItems ?? []).filter { ["expires", "signature"].contains($0.name) }
        try confirm(answer.attachment.id == id && answer.attachment.status == "clean"
            && address?.path.hasSuffix(path) == true && query.count == 2)
        return try await api.download(path, query: query)
    }

    func delete(_ id: String, key: String) async throws {
        let answer: Deleted = try await api.send("DELETE", "/attachments/\(id)", body: Empty(), idempotencyKey: key)
        try confirm(answer.attachmentId == id)
    }

    private static func isID(_ value: String) -> Bool {
        value.wholeMatch(of: #/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}/#) != nil
    }

    /// An answer about something else than what was asked proves nothing.
    private func confirm(_ matches: Bool) throws {
        if !matches { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
    }
}
