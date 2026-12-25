import Foundation

/// What a public source says about one listing. `now` is the listing's source data when Patchwork compared them and
/// `proposed` is what the source says, by the server's field names. A new listing has no `now`, and one that left
/// the source may have neither.
struct SourceReview: Decodable, Hashable, Unprinted {
    enum Kind: String, ModerationWord {
        case contact = "contact-automation-candidate", review, new = "new-listing-review", missing = "missing-review",
             unknown

        var words: String {
            switch self {
            case .contact: "sourceReview.kindContact"
            case .review: "sourceReview.kindReview"
            case .new: "sourceReview.kindNew"
            case .missing: "sourceReview.kindMissing"
            case .unknown: "moderation.unknown"
            }
        }
    }

    enum Status: String, ModerationWord {
        case pending, applied, dismissed, superseded, unknown

        var words: String {
            switch self {
            case .pending: "sourceReview.pending"
            case .applied: "sourceReview.applied"
            case .dismissed: "sourceReview.dismissed"
            case .superseded: "sourceReview.superseded"
            case .unknown: "moderation.unknown"
            }
        }
    }

    typealias Values = [String: PublishedValue]

    static let phone = "phone", website = "website"

    let id, listing: String
    let kind: Kind
    /// As the server named it, for a kind that this version of the app does not know.
    let kindSent: String
    let status: Status
    let changedFields, reasons: [String]
    let now, proposed: Values?
    let sourceName: String
    let sourceURL: String?
    let sha256, readAt, createdAt, version: String
    let services: [ServiceReview]
    let decisionReason: String?

    private enum CodingKeys: String, CodingKey {
        case candidateId, resourceUri, disposition, status, changedFields, reasons, before, after, evidence, sourceId,
             rawSha256, retrievedAt, createdAt, updatedAt, services, decisionDetails
    }
    private struct Service: Decodable { let id, name: String }

    init(from decoder: Decoder) throws {
        let row = try decoder.container(keyedBy: CodingKeys.self)
        func values(_ key: CodingKeys) throws -> Values? {
            try row.decodeIfPresent(PublishedValue.self, forKey: key)?.object?.filter { $0.value != .null }
        }
        id = try row.decode(String.self, forKey: .candidateId)
        listing = try row.decode(String.self, forKey: .resourceUri)
        kind = try row.decode(Kind.self, forKey: .disposition)
        kindSent = try row.decode(String.self, forKey: .disposition)
        status = try row.decode(Status.self, forKey: .status)
        changedFields = try row.decode([String].self, forKey: .changedFields)
        reasons = try row.decode([String].self, forKey: .reasons)
        (now, proposed) = try (values(.before), values(.after))
        let evidence = try values(.evidence), source = try row.decode(String.self, forKey: .sourceId)
        (sourceName, sourceURL) = (evidence?["name"]?.text ?? source, evidence?["url"]?.text)
        sha256 = try row.decode(String.self, forKey: .rawSha256)
        readAt = try row.decode(String.self, forKey: .retrievedAt)
        createdAt = try row.decode(String.self, forKey: .createdAt)
        version = try row.decode(String.self, forKey: .updatedAt)
        decisionReason = try values(.decisionDetails)?["reason"]?.text
        let page = ServiceReview.Listing(resourceUri: listing, name: (proposed ?? now)?["name"]?.text)
        services = try row.decode([Service].self, forKey: .services).map {
            ServiceReview(id: $0.id, name: $0.name, expiresAt: nil, organizationName: nil, listing: page)
        }
    }

    var name: String {
        (proposed ?? now)?["name"]?.text ?? listing.split(separator: "/").last.map(String.init) ?? listing
    }

    private var differing: [String] {
        guard let proposed else { return [] }
        return Set(proposed.keys).union((now ?? [:]).keys).filter { now?[$0] != proposed[$0] }.sorted()
    }

    /// Every field to compare: those the server names, and any other that is not the same.
    var fields: [String] { changedFields + differing.filter { !changedFields.contains($0) } }

    /// What the source and the listing agree on, for whoever has to recognize the place.
    var rest: [String] {
        let same = (proposed ?? [:]).keys.filter { !fields.contains($0) }, known = Self.fieldWords.map { $0.key }
        return known.filter(same.contains) + same.filter { !known.contains($0) }.sorted()
    }

    /// The fields that the server would change on the public listing. It writes the phone number and website of
    /// `proposed` and nothing else. Empty when it would refuse, or when the app cannot show every value.
    var contact: [String] {
        let fields = differing
        guard kind == .contact, reasons.isEmpty, let now, let proposed, Set(fields) == Set(changedFields),
              fields.allSatisfy({ field in
                  let new = proposed[field]?.text ?? ""
                  return [Self.phone, Self.website].contains(field) && (now[field] == nil || now[field]?.text != nil)
                      && !ListingField.trimmed(new).isEmpty
              }) else { return [] }
        return fields
    }

    /// The order of the server's list. Everything that one reading of a source found has the same time.
    func comes(after other: SourceReview) -> Bool { (createdAt, id) > (other.createdAt, other.id) }

    /// The catalog keys of the fields that this version of the app knows, in the order in which they are shown.
    static let fieldWords: KeyValuePairs = [
        "name": "corrections.fieldName", "category": "sourceReview.fieldCategory",
        "services": "sourceReview.fieldServices", phone: "corrections.fieldPhone", website: "corrections.fieldUrl",
        "usualHours": "sourceReview.fieldHours", "publicAccess": "sourceReview.fieldAccess",
        "streetAddress": "sourceReview.fieldStreet", "city": "sourceReview.fieldCity",
        "state": "sourceReview.fieldState", "postalCode": "sourceReview.fieldZip",
        "countyId": "sourceReview.fieldCounty", "latitude": "sourceReview.fieldLatitude",
        "longitude": "sourceReview.fieldLongitude", "coordinateBasis": "sourceReview.fieldBasis",
        "claimStatus": "sourceReview.fieldClaim", "id": "sourceReview.fieldId", "sourceId": "sourceReview.fieldSource",
    ]

    /// The catalog keys that say why the server left a change to a reviewer.
    static let reasonWords = [
        "source-date-outside-valid-window": "sourceReview.whyDateWindow", "new-listing": "sourceReview.whyNew",
        "record-origin-conflict": "sourceReview.whyOrigin", "invalid-imported-snapshot": "sourceReview.whySnapshot",
        "source-identity-conflict": "sourceReview.whyIdentity", "source-url-changed": "sourceReview.whyUrl",
        "source-date-regressed": "sourceReview.whyOlder", "changed-source-not-newer": "sourceReview.whyNotNewer",
        "provider-or-reviewed-profile": "sourceReview.whyProvider", "listing-withdrawn": "sourceReview.whyWithdrawn",
        "pending-correction": "sourceReview.whyCorrection", "contact-diverged-from-import": "sourceReview.whyContact",
        "non-contact-change": "sourceReview.whyOther", "contact-removed": "sourceReview.whyRemoved",
        "website-requires-review": "sourceReview.whyWebsite", "phone-requires-review": "sourceReview.whyPhone",
        "absent-from-candidate-feed": "sourceReview.whyAbsent",
    ]
}

extension PublishedValue {
    /// The value as it came: text and numbers alone, anything else as JSON.
    var plain: String {
        switch self {
        case .text(let text): return text
        case .number(let number): return Int(exactly: number).map { String($0) } ?? String(number)
        default:
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
            return (try? encoder.encode(self)).map { String(decoding: $0, as: UTF8.self) } ?? ""
        }
    }
}
