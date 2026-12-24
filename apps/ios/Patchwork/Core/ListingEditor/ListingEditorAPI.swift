import Foundation

/// The public facts of a listing that the web editor changes, with the server's limits. There is no address
/// among them.
enum ListingField: String, CaseIterable, Identifiable {
    case name, hours, requirements, website, phone

    var id: String { rawValue }
    var required: Bool { self != .phone }

    var limit: Int? {
        switch self {
        case .name: 120
        case .hours: 200
        case .requirements: 500
        case .website: nil
        case .phone: 32
        }
    }

    /// Why the server would refuse `value`. It answers bad input without saying which field, so this has to.
    func problem(_ value: String) -> ListingProblem? {
        let text = Self.trimmed(value)
        if text.isEmpty { return required ? .missing : nil }
        // The server counts UTF-16 units.
        if let limit, text.utf16.count > limit { return .tooLong }
        if self == .website,
           !(text.hasPrefix("http://") || text.hasPrefix("https://")) || ResourceListing.webLink(text) == nil {
            return .notALink
        }
        return nil
    }

    /// A value as the server reads it, trimmed the way JavaScript trims.
    static func trimmed(_ value: String) -> String {
        value.trimmingCharacters(in: .whitespacesAndNewlines.union(CharacterSet(charactersIn: "\u{FEFF}")))
    }
}

enum ListingProblem { case missing, tooLong, notALink }

typealias ListingDetails = [ListingField: String]

/// A listing's service details as published.
struct PublishedServices: Equatable {
    /// The provider's own profile, which a save replaces.
    let profile: PublishedValue?
    /// The copy a reviewer made from the provider's website, shown until the provider has its own.
    let reviewed: PublishedValue?
    let revision: Int
    let sourceURL: String?
    /// The form's starting point. Nil when this app cannot edit the profile without losing some of it.
    let draft: ServicesDraft?

    init(profile: PublishedValue? = nil, reviewed: PublishedValue? = nil, revision: Int = 0,
         sourceURL: String? = nil) {
        self.profile = profile
        self.reviewed = reviewed
        self.revision = revision
        self.sourceURL = sourceURL
        draft = ServicesDraft(published: profile)
    }
}

/// A listing as published at `updatedAt`, which a save has to quote.
struct ListingVersion: Equatable {
    let updatedAt: String
    let details: ListingDetails
    var services = PublishedServices()
}

/// What a save sends. Without service details the server keeps them as they are.
struct ListingEdit: Encodable, Equatable {
    struct Contact: Encodable, Equatable {
        let url: String
        let phone: String?
    }

    let resourceUri, expectedUpdatedAt, name, openHours, eligibilityNotes: String
    let contact: Contact
    var serviceProfile: PublishedValue?
    var serviceProfileRevision: Int?
    var reconfirmServiceIds: [String]?

    init(uri: String, updatedAt: String, details: ListingDetails) {
        func value(_ field: ListingField) -> String { ListingField.trimmed(details[field] ?? "") }
        resourceUri = uri
        expectedUpdatedAt = updatedAt
        name = value(.name)
        openHours = value(.hours)
        eligibilityNotes = value(.requirements)
        contact = Contact(url: value(.website), phone: value(.phone).isEmpty ? nil : value(.phone))
    }

    /// What the listing reads as once this is published.
    var details: ListingDetails {
        [.name: name, .hours: openHours, .requirements: eligibilityNotes, .website: contact.url,
         .phone: contact.phone ?? ""]
    }
}

/// Reading and changing a listing. Both throw `RequestFailure`.
struct ListingEditorAPI {
    let api: MemberAPI

    private struct Read: Decodable {
        struct Contact: Decodable { let url, phone: String? }
        struct Source: Decodable { let sourceUrl: String? }
        struct Row: Decodable {
            let uri, name, updatedAt: String
            let openHours, eligibilityNotes: String?
            let contact: Contact?
            let serviceProfile, reviewedServiceProfile: PublishedValue?
            let serviceProfileRevision: Int?
            let publicListing: Source?
        }
        let results: [Row]
    }

    /// What anyone is shown, so it is asked for without the session.
    func read(_ uri: String) async throws -> ListingVersion {
        let answer: Read = try await api.http.call("GET", "/query/directory-resource", query: [
            URLQueryItem(name: "uri", value: uri), URLQueryItem(name: "dataset", value: "all")])
        guard answer.results.count == 1, let row = answer.results.first, row.uri == uri else {
            throw RequestFailure(code: "INVALID_RESPONSE", status: 200)
        }
        return ListingVersion(updatedAt: row.updatedAt, details: [
            .name: row.name, .hours: row.openHours ?? "", .requirements: row.eligibilityNotes ?? "",
            .website: row.contact?.url ?? "", .phone: row.contact?.phone ?? ""],
            services: PublishedServices(
                profile: row.serviceProfile, reviewed: row.reviewedServiceProfile,
                revision: row.serviceProfileRevision ?? 0, sourceURL: row.publicListing?.sourceUrl))
    }

    func save(_ edit: ListingEdit, key: String) async throws {
        struct Saved: Decodable { let updated: Bool }
        let saved: Saved = try await api.send("PUT", "/organizations/public-resource", body: edit, idempotencyKey: key)
        if !saved.updated { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
    }
}
