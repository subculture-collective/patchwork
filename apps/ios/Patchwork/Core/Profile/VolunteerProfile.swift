import Foundation

/// The public volunteer record, with only the fields a person may set. It has no role, verification or trust.
struct VolunteerRecord: Codable, Equatable {
    struct Area: Codable, Equatable {
        var areaLabel: String
        var noPermanentAddress: Bool
        /// A public ZIP or county point. It never comes from the phone's position.
        var latitude, longitude, precisionKm: Double?
    }

    var displayName: String
    var bio: String?
    var capabilities: [String]
    var availability: String
    var contactPreference: String
    var skills, languages: [String]?
    var serviceArea: Area?
}

/// What only its owner reads.
struct VolunteerPrivate: Codable, Equatable {
    struct Matching: Codable, Equatable {
        var preferredCategories, preferredUrgencies: [String]
        var maxDistanceKm: Double
        var acceptsLateNight: Bool
    }

    var contactEmail, contactPhone: String?
    var availabilityWindows: [String]
    var matchingPreferences: Matching

    /// The server wants both contact keys, so an empty one is sent as null.
    func encode(to encoder: Encoder) throws {
        var values = encoder.container(keyedBy: CodingKeys.self)
        try values.encode(contactEmail, forKey: .contactEmail)
        try values.encode(contactPhone, forKey: .contactPhone)
        try values.encode(availabilityWindows, forKey: .availabilityWindows)
        try values.encode(matchingPreferences, forKey: .matchingPreferences)
    }
}

/// A published profile as the server last returned it.
struct SavedVolunteerProfile: Decodable, Equatable {
    let uri, cid: String
    let record: VolunteerRecord
    let privateProfile: VolunteerPrivate?

    private enum CodingKeys: String, CodingKey { case uri, cid, record, privateProfile }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        uri = try values.decode(String.self, forKey: .uri)
        cid = try values.decode(String.self, forKey: .cid)
        record = try values.decode(VolunteerRecord.self, forKey: .record)
        // A missing private part must not read as "none", or the next save would replace it with blanks.
        privateProfile = try values.decode(VolunteerPrivate?.self, forKey: .privateProfile)
    }
}

/// The body that publishes a profile, or updates the revision named by `uri` and `expectedCid`.
struct VolunteerRequest: Encodable {
    let profile: VolunteerRecord
    let privateProfile: VolunteerPrivate
    let uri, expectedCid: String?
}

enum VolunteerField: CaseIterable {
    case name, availability, bio, capabilities, skills, languages, area, precision, email, windows

    /// The fields that hold a value. The precision is part of the area.
    static let values = allCases.filter { $0 != .precision }
}

/// The editing form. What the web takes as comma-separated text stays text.
struct VolunteerForm: Equatable {
    /// The label, its point and its precision belong together.
    struct Area: Equatable {
        struct Point: Equatable { let latitude, longitude: Double }

        var label = ""
        var point: Point?
        var precision = ""
        var noPermanentAddress = false
    }

    static let capabilityValues = ["transport", "food-delivery", "translation", "first-aid", "childcare", "other"]
    static let availabilityValues = ["immediate", "within-24h", "scheduled", "unavailable"]

    var displayName = ""
    var bio = ""
    var capabilities: [String] = []
    var availability = "within-24h"
    var skills = ""
    var languages = "en"
    var area = Area()
    var contactEmail = ""
    var windows = ""

    init() {}

    init(_ saved: SavedVolunteerProfile) {
        let record = saved.record
        displayName = record.displayName
        bio = record.bio ?? ""
        capabilities = record.capabilities
        availability = record.availability
        skills = (record.skills ?? []).joined(separator: ", ")
        languages = (record.languages ?? []).joined(separator: ", ")
        if let place = record.serviceArea {
            area.label = place.areaLabel
            area.noPermanentAddress = place.noPermanentAddress
            if let latitude = place.latitude, let longitude = place.longitude {
                area.point = Area.Point(latitude: latitude, longitude: longitude)
            }
            area.precision = place.precisionKm.map { Int(exactly: $0).map(String.init) ?? String($0) } ?? ""
        }
        contactEmail = saved.privateProfile?.contactEmail ?? ""
        windows = (saved.privateProfile?.availabilityWindows ?? []).joined(separator: ", ")
    }

    /// What the server would refuse, so that the person hears about it before anything is sent.
    /// The server counts UTF-16 units.
    var problems: Set<VolunteerField> {
        var found: Set<VolunteerField> = []
        func tooMany(_ text: String) -> Bool {
            let entries = Self.list(text)
            return entries.count > 50 || entries.contains { $0.utf16.count > 64 }
        }
        let tags = Self.list(languages)
        if !(1...80).contains(Self.trimmed(displayName).utf16.count) { found.insert(.name) }
        if bio.utf16.count > 500 { found.insert(.bio) }
        if capabilities.isEmpty { found.insert(.capabilities) }
        if tooMany(skills) { found.insert(.skills) }
        if tags.count > 20 || tags.contains(where: {
            $0.utf16.count > 35 || $0.wholeMatch(of: #/[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*/#) == nil
        }) { found.insert(.languages) }
        let label = Self.trimmed(area.label)
        if label.utf16.count > 120 || (label.isEmpty && area.noPermanentAddress) { found.insert(.area) }
        if !label.isEmpty, area.point != nil, !(precisionKm.map { (1...50).contains($0) } ?? false) {
            found.insert(.precision)
        }
        let email = Self.trimmed(contactEmail)
        if !email.isEmpty, email.utf16.count > 254 || email.wholeMatch(of: #/[^@\s]+@[^@\s]+\.[^@\s]+/#) == nil {
            found.insert(.email)
        }
        if tooMany(windows) { found.insert(.windows) }
        return found
    }

    /// The change to send. What the form does not show goes back as it was loaded.
    func request(over current: SavedVolunteerProfile?) -> VolunteerRequest {
        // The server refuses empty lists, so an empty one is left out.
        func optional(_ text: String) -> [String]? {
            let entries = Self.list(text)
            return entries.isEmpty ? nil : entries
        }
        var profile = VolunteerRecord(
            displayName: Self.trimmed(displayName), bio: Self.trimmed(bio).isEmpty ? nil : bio,
            capabilities: capabilities, availability: availability,
            contactPreference: current?.record.contactPreference ?? "chat-only",
            skills: optional(skills), languages: optional(languages))
        let label = Self.trimmed(area.label)
        if !label.isEmpty {
            profile.serviceArea = VolunteerRecord.Area(
                areaLabel: label, noPermanentAddress: area.noPermanentAddress, latitude: area.point?.latitude,
                longitude: area.point?.longitude, precisionKm: area.point == nil ? nil : precisionKm)
        }
        var hidden = current?.privateProfile ?? VolunteerPrivate(
            availabilityWindows: [],
            matchingPreferences: .init(preferredCategories: ["other"], preferredUrgencies: ["medium"],
                                       maxDistanceKm: 10, acceptsLateNight: false))
        let email = Self.trimmed(contactEmail)
        hidden.contactEmail = email.isEmpty ? nil : email
        hidden.availabilityWindows = Self.list(windows)
        return VolunteerRequest(profile: profile, privateProfile: hidden, uri: current?.uri, expectedCid: current?.cid)
    }

    func matches(_ other: VolunteerForm, in field: VolunteerField) -> Bool {
        var copy = self
        copy.take(field, from: other)
        return copy == self
    }

    mutating func take(_ field: VolunteerField, from other: VolunteerForm) {
        switch field {
        case .name: displayName = other.displayName
        case .availability: availability = other.availability
        case .bio: bio = other.bio
        case .capabilities: capabilities = other.capabilities
        case .skills: skills = other.skills
        case .languages: languages = other.languages
        case .area, .precision: area = other.area
        case .email: contactEmail = other.contactEmail
        case .windows: windows = other.windows
        }
    }

    private var precisionKm: Double? {
        Double(Self.trimmed(area.precision).replacingOccurrences(of: ",", with: "."))
    }

    private static func trimmed(_ text: String) -> String {
        text.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func list(_ text: String) -> [String] {
        text.split(separator: ",").map { trimmed(String($0)) }.filter { !$0.isEmpty }
    }
}
