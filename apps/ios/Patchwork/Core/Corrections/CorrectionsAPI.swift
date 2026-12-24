import Foundation

/// The words of a new report, or of an answer to the reviewer.
struct CorrectionText: Equatable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    static let shortest = 10
    static let longest = 2000

    var explanation = ""
    var source = ""

    var explanationValid: Bool {
        // The server counts UTF-16 units.
        (Self.shortest...Self.longest).contains(trimmed(explanation).utf16.count)
    }

    /// Empty, or a web address the server accepts.
    var sourceValid: Bool {
        let link = trimmed(source)
        guard !link.isEmpty else { return true }
        return link.utf16.count <= Self.longest && (link.hasPrefix("http://") || link.hasPrefix("https://"))
            && !link.contains(where: \.isWhitespace) && URL(string: link)?.host()?.isEmpty == false
    }

    var complete: Bool { explanationValid && sourceValid }

    var description: String { "CorrectionText(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }

    fileprivate func trimmed(_ text: String) -> String { text.trimmingCharacters(in: .whitespacesAndNewlines) }
}

/// The secret of one report. Whoever has it can read and answer that report, and the server takes it as the
/// report's idempotency key: sending it twice makes one report. It is held in memory only.
enum Receipt {
    static func new() -> String {
        (0..<32).map { _ in String(format: "%02x", UInt8.random(in: .min ... .max)) }.joined()
    }

    static func isValid(_ value: String) -> Bool { trimmed(value).wholeMatch(of: #/[a-f0-9]{64}/#) != nil }

    static func trimmed(_ value: String) -> String { value.trimmingCharacters(in: .whitespacesAndNewlines) }
}

/// A report as the server tells its writer about it.
struct Correction: Decodable, Equatable, Identifiable, CustomStringConvertible, CustomDebugStringConvertible,
                   CustomReflectable {
    /// A listing field that a provider sent, by name.
    struct Change: Equatable {
        let field, value: String
    }

    let id, resourceURI, explanation, status: String
    let revision: Int
    let response: String
    let changes: [Change]

    private struct Answer: Decodable {
        struct Patch: Decodable {
            struct Contact: Decodable {
                let url: String
                let phone: String?
            }
            let name, openHours, eligibilityNotes: String?
            let contact: Contact?
        }
        let patch: Patch?
    }

    private enum CodingKeys: String, CodingKey {
        case id, explanation, status, revision, response
        case resourceURI = "resource_uri"
        case providerAnswer = "provider_answer"
    }

    init(from decoder: Decoder) throws {
        let row = try decoder.container(keyedBy: CodingKeys.self)
        id = try row.decode(String.self, forKey: .id)
        resourceURI = try row.decode(String.self, forKey: .resourceURI)
        explanation = try row.decode(String.self, forKey: .explanation)
        status = try row.decode(String.self, forKey: .status)
        revision = try row.decode(Int.self, forKey: .revision)
        response = try row.decodeIfPresent(String.self, forKey: .response) ?? ""
        let patch = try row.decodeIfPresent(Answer.self, forKey: .providerAnswer)?.patch
        var sent = [("name", patch?.name), ("openHours", patch?.openHours), ("eligibilityNotes", patch?.eligibilityNotes)]
        if let contact = patch?.contact { sent += [("url", contact.url), ("phone", contact.phone ?? "")] }
        changes = sent.compactMap { field, value in value.map { Change(field: field, value: $0) } }
    }

    var description: String { "Correction(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

struct CorrectionPage: Decodable {
    let items: [Correction]
    let page: Int
    let hasNextPage: Bool
}

/// Correction requests. A receipt stands for itself, so requests that carry one to read or answer a report
/// never send a session, and neither does anything without a `member`.
struct CorrectionsAPI {
    private static let path = "/resource-corrections"

    /// Sends no session.
    let http: PrivateHTTP
    var member: MemberAPI?

    /// A signed-in member's report is linked to their account.
    func submit(receipt: String, resourceURI: String, category: String, text: CorrectionText) async throws {
        struct Body: Encodable {
            let receipt, resourceUri, category, explanation: String
            let sourceUrl: String?
        }
        struct Answer: Decodable { let id: String }
        let body = Body(receipt: receipt, resourceUri: resourceURI, category: category,
                        explanation: text.trimmed(text.explanation), sourceUrl: source(text))
        let _: Answer = if let member { try await change(member, Self.path, body) } else { try await post(Self.path, body) }
    }

    func status(receipt: String) async throws -> Correction {
        struct Answer: Decodable { let correction: Correction }
        let answer: Answer = try await post(Self.path + "/status", ["receipt": receipt])
        return answer.correction
    }

    /// Answers the reviewer, with the `receipt` of the report or else as the member who wrote it.
    func respond(receipt: String?, to correction: Correction, text: CorrectionText) async throws {
        struct Body: Encodable {
            let receipt, id: String?
            let revision: Int
            let explanation: String
            let sourceUrl: String?
        }
        struct Answer: Decodable { let updated: Bool }
        let body = Body(receipt: receipt, id: receipt == nil ? correction.id : nil, revision: correction.revision,
                        explanation: text.trimmed(text.explanation), sourceUrl: source(text))
        let path = Self.path + "/respond"
        let answer: Answer = if receipt != nil { try await post(path, body) }
            else { try await change(signedIn(), path, body) }
        guard answer.updated else { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
    }

    /// The member's own reports.
    func mine(page: Int) async throws -> CorrectionPage {
        try await signedIn().get(Self.path, query: [URLQueryItem(name: "page", value: String(page))])
    }

    private func signedIn() throws -> MemberAPI {
        guard let member else { throw RequestFailure(code: "AUTHENTICATION_REQUIRED", status: 401) }
        return member
    }

    private func post<Answer: Decodable>(_ path: String, _ body: some Encodable) async throws -> Answer {
        try await http.call("POST", path, body: body)
    }

    /// These routes read no `Idempotency-Key`: the receipt and the revision make a repeat safe.
    private func change<Answer: Decodable>(_ member: MemberAPI, _ path: String,
                                           _ body: some Encodable) async throws -> Answer {
        try await member.send("POST", path, body: body, idempotencyKey: UUID().uuidString)
    }

    private func source(_ text: CorrectionText) -> String? {
        let link = text.trimmed(text.source)
        return link.isEmpty ? nil : link
    }
}
