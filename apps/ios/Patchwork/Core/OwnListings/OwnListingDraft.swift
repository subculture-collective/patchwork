import Foundation

/// The fields of the web's directory form, in its order.
enum OwnField: String, CaseIterable, Identifiable {
    case name, category, area, website, phone, latitude, longitude, precision, hours, eligibility, status

    var id: String { rawValue }

    /// The server's limit on length, in UTF-16 units.
    var limit: Int? {
        switch self {
        case .name, .area: 120
        case .phone: 32
        case .hours: 200
        case .eligibility: 500
        default: nil
        }
    }
}

enum OwnProblem: Equatable { case missing, tooLong, notALink, noContact, phoneLength, latitude, longitude, precision }

/// The text of each field. A category or a status is the server's word for it.
typealias OwnDraft = [OwnField: String]

/// The form's rules. The server answers bad input without naming a field, so they are checked here.
enum OwnListingForm {
    static var categories: [String] { DiscoveryKind.resources.categories }
    static let statuses = ["open", "limited", "closed", "unknown"]
    static let phoneLength = 7...32

    /// A new form, with the web's choices already made. There is no position until someone gives one.
    static var blank: OwnDraft {
        var draft = OwnDraft(uniqueKeysWithValues: OwnField.allCases.map { ($0, "") })
        draft[.category] = "food-bank"
        draft[.precision] = "1"
        draft[.status] = "open"
        return draft
    }

    static func number(_ value: String) -> Double? {
        Double(ListingField.trimmed(value).replacingOccurrences(of: ",", with: ".")).flatMap { $0.isFinite ? $0 : nil }
    }

    /// Two decimals are about 1 km, the finest a public position may be. Phone positions are rounded the same way.
    static func approximate(_ coordinate: Double) -> Double { (coordinate * 100).rounded() / 100 }

    /// A number as a field shows it, without trailing zeros.
    static func text(_ value: Double) -> String {
        if value == 0 { return "0" }
        let text = String(value)
        return text.hasSuffix(".0") ? String(text.dropLast(2)) : text
    }

    /// The middle of the ZIP or county that was searched, never where the phone is. Nil without one.
    static func start(postalCode: String, county: String, in geography: PublicGeography) -> OwnDraft? {
        let found = postalCode.isEmpty ? geography.countyPoint(county) : geography.postalPoint(postalCode)
        return found.map {
            [.latitude: text(approximate($0.latitude)), .longitude: text(approximate($0.longitude))]
        }
    }

    /// What stops the form being sent.
    static func problems(_ draft: OwnDraft) -> [OwnField: OwnProblem] {
        func value(_ field: OwnField) -> String { ListingField.trimmed(draft[field] ?? "") }
        let noContact = value(.website).isEmpty && value(.phone).isEmpty
        func outside(_ text: String, _ range: ClosedRange<Double>, _ problem: OwnProblem) -> OwnProblem? {
            if text.isEmpty { return .missing }
            return number(text).map(range.contains) == true ? nil : problem
        }
        var problems: [OwnField: OwnProblem] = [:]
        for field in OwnField.allCases {
            let text = value(field)
            let tooLong: OwnProblem? = text.utf16.count > (field.limit ?? .max) ? .tooLong : nil
            problems[field] = switch field {
            case .category, .status: nil
            case .name, .area: text.isEmpty ? .missing : tooLong
            case .hours, .eligibility: tooLong
            case .website:
                if text.isEmpty { noContact ? .noContact : nil } else { isLink(text) ? nil : .notALink }
            case .phone:
                if text.isEmpty { noContact ? .noContact : nil }
                else { phoneLength.contains(text.utf16.count) ? nil : .phoneLength }
            case .latitude: outside(text, -90...90, .latitude)
            case .longitude: outside(text, -180...180, .longitude)
            case .precision: outside(text, 1...50, .precision)
            }
        }
        return problems
    }

    private static func isLink(_ text: String) -> Bool {
        let start = text.lowercased()
        return (start.hasPrefix("http://") || start.hasPrefix("https://")) && ResourceListing.webLink(text) != nil
    }
}

/// The public record that is sent. Empty optional fields are left out.
struct OwnRecord: Encodable, Equatable {
    struct Contact: Encodable, Equatable { var url, phone: String? }
    struct Location: Encodable, Equatable {
        let latitude, longitude, precisionKm: Double
        let areaLabel: String
    }

    let type = "app.patchwork.directory.resource"
    let version = "1.1.0"
    let name, category, serviceArea: String
    let contact: Contact
    let verificationStatus: String
    let location: Location
    let openHours, eligibilityNotes: String?
    let operationalStatus, createdAt: String
    let updatedAt: String?

    private enum CodingKeys: String, CodingKey {
        case type = "$type"
        case version, name, category, serviceArea, contact, verificationStatus, location, openHours
        case eligibilityNotes, operationalStatus, createdAt, updatedAt
    }

    /// The record for a draft without problems. A new one, with no `existing` record, is unverified. A change
    /// keeps the date and the verification that the record has. Nil when a number cannot be read.
    init?(_ draft: OwnDraft, at time: String, over existing: OwnStoredRecord?) {
        func value(_ field: OwnField) -> String { ListingField.trimmed(draft[field] ?? "") }
        func optional(_ field: OwnField) -> String? { value(field).isEmpty ? nil : value(field) }
        func kept(_ text: String?) -> String? { text?.isEmpty == false ? text : nil }
        guard let latitude = OwnListingForm.number(value(.latitude)),
              let longitude = OwnListingForm.number(value(.longitude)),
              let precision = OwnListingForm.number(value(.precision)) else { return nil }
        name = value(.name)
        category = value(.category)
        serviceArea = value(.area)
        contact = Contact(url: optional(.website), phone: optional(.phone))
        verificationStatus = kept(existing?.verificationStatus) ?? "unverified"
        location = Location(latitude: OwnListingForm.approximate(latitude),
                            longitude: OwnListingForm.approximate(longitude),
                            precisionKm: precision, areaLabel: value(.area))
        openHours = optional(.hours)
        eligibilityNotes = optional(.eligibility)
        operationalStatus = value(.status)
        createdAt = kept(existing?.createdAt) ?? time
        updatedAt = existing == nil ? nil : time
    }
}

/// The record as the member's account server holds it.
struct OwnStoredRecord: Decodable, Equatable {
    struct Contact: Decodable, Equatable { let url, phone: String? }
    struct Location: Decodable, Equatable { let latitude, longitude, precisionKm: Double? }

    let name, category, serviceArea, openHours, eligibilityNotes: String?
    let operationalStatus, verificationStatus, createdAt: String?
    let contact: Contact?
    let location: Location?
}

/// The member's listing as it is now. A change names `cid`, so it cannot overwrite a version nobody saw.
struct OwnListing: Decodable, Equatable {
    let uri, cid: String
    let record: OwnStoredRecord

    /// The record as a form, or nil when it holds something this version of the app does not know.
    var draft: OwnDraft? {
        let status = record.operationalStatus.flatMap { $0.isEmpty ? nil : $0 } ?? "unknown"
        guard let category = record.category, OwnListingForm.categories.contains(category),
              OwnListingForm.statuses.contains(status) else { return nil }
        func coordinate(_ value: Double?) -> String {
            value.map { OwnListingForm.text(OwnListingForm.approximate($0)) } ?? ""
        }
        return [
            .name: record.name ?? "", .category: category, .area: record.serviceArea ?? "",
            .website: record.contact?.url ?? "", .phone: record.contact?.phone ?? "",
            .latitude: coordinate(record.location?.latitude), .longitude: coordinate(record.location?.longitude),
            .precision: record.location?.precisionKm.map(OwnListingForm.text) ?? "1",
            .hours: record.openHours ?? "", .eligibility: record.eligibilityNotes ?? "", .status: status,
        ]
    }
}
