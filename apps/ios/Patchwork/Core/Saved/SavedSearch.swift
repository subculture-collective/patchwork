import Foundation

/// What is stored of a search for public resources, in the web app's fields. It holds a ZIP, or a point
/// rounded to about 1 km, and never an exact position.
struct SavedSearchInput: Encodable, Equatable {
    struct Center: Encodable, Equatable, CustomStringConvertible, CustomReflectable {
        let lat, lng: Double
        var description: String { "Center" }
        var customMirror: Mirror { Mirror(self, children: [:]) }
    }

    var nearbyIntent = "resources"
    var postalCode: String?
    var center: Center?
    var radiusMeters: Int?
    var text, resourceCategory, resourceService, resourceProgram: String?
    var includeLibraries: Bool?
}

/// The body of a request to save: one public resource, or a search.
struct SaveInput: Encodable, Equatable {
    let kind: String
    var resourceUri: String?
    var search: SavedSearchInput?

    static func resource(_ uri: String) -> SaveInput { SaveInput(kind: "resource", resourceUri: uri) }
    static func search(_ search: SavedSearchInput) -> SaveInput { SaveInput(kind: "search", search: search) }
}

enum SaveRefusal: Error, Equatable {
    /// The server would keep these words and then refuse to search for them.
    case textTooLong
    case invalid
}

extension DiscoveryQuery {
    /// What is kept of this search for public resources. The area is a ZIP, or a point rounded to
    /// about 1 km: the county's, a saved one, the middle of an area of the map, or, as on the web, the
    /// approximate position the person searched near.
    func savedSearch(position: GeoPoint?, _ geography: () throws -> PublicGeography) throws -> SavedSearchInput {
        guard kind == .resources else { throw SaveRefusal.invalid }
        func words(_ value: String) -> String? {
            let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
            return trimmed.isEmpty ? nil : trimmed
        }
        var saved = SavedSearchInput()
        saved.text = words(search)
        guard (saved.text?.utf16.count ?? 0) <= Self.searchLimit else { throw SaveRefusal.textTooLong }

        var meters = (radiusKm > 0 ? radiusKm : Self.defaultDistanceKm) * 1000
        var center: GeoPoint?
        if let postalCode = words(postalCode) {
            saved.postalCode = postalCode
        } else if let county = words(county) {
            guard let point = try geography().countyPoint(county) else { throw SaveRefusal.invalid }
            center = .coarse(latitude: point.latitude, longitude: point.longitude)
            meters = Int((point.countyRadiusKm * 1000).rounded())
        } else if let circle = mapCircle {
            center = circle.center
            meters = circle.radiusKm * 1000
        } else if let point = savedCenter ?? position {
            center = .coarse(latitude: point.latitude, longitude: point.longitude)
        }
        saved.center = center.map { .init(lat: $0.latitude, lng: $0.longitude) }
        if center != nil || saved.postalCode != nil { saved.radiusMeters = meters }

        saved.resourceCategory = words(category)
        saved.resourceService = words(service)
        saved.resourceProgram = words(program)
        if includeLibraries { saved.includeLibraries = true }
        return saved
    }
}

/// A part of a saved search that this app could not use.
struct LeftOut: Equatable, Hashable {
    /// The field's name, as the server sends it.
    let field: String
    /// Its value, when the app knows the field but not the value.
    var value = ""
}

/// A saved search as this app runs it.
struct OpenedSearch: Equatable {
    var query: DiscoveryQuery
    /// Empty when everything saved is used. The person is told about the rest.
    var leftOut: [LeftOut] = []
    /// The distance was rounded up to a whole kilometre.
    var rounded = false
}

/// A saved search as the server sent it, from this app, the Android app or the web. Nothing this app
/// cannot read is dropped without being noted.
struct SavedSearch: Decodable, Equatable {
    var intent = "resources"
    var text, postalCode, postType, category, status: String?
    var resourceCategory, resourceService, resourceProgram: String?
    var center: GeoPoint?
    var radiusMeters, minUrgency: Int?
    var includeLibraries = false
    /// Fields this app does not know, or cannot read.
    var unread: [String] = []

    private struct Name: CodingKey {
        let stringValue: String
        var intValue: Int? { nil }
        init(stringValue: String) { self.stringValue = stringValue }
        init?(intValue: Int) { nil }
    }

    private struct Center: Decodable {
        let lat, lng: Double
    }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: Name.self)
        for key in values.allKeys.sorted(by: { $0.stringValue < $1.stringValue }) {
            func read<Value: Decodable>(_ type: Value.Type = Value.self) -> Value? {
                let value = try? values.decode(type, forKey: key)
                if value == nil { unread.append(key.stringValue) }
                return value
            }
            switch key.stringValue {
            case "nearbyIntent": intent = read() ?? ""
            case "text": text = read()
            case "postalCode": postalCode = read()
            case "postType": postType = read()
            case "category": category = read()
            case "status": status = read()
            case "resourceCategory": resourceCategory = read()
            case "resourceService": resourceService = read()
            case "resourceProgram": resourceProgram = read()
            case "radiusMeters": radiusMeters = read()
            case "minUrgency": minUrgency = read()
            case "includeLibraries": includeLibraries = read() ?? false
            case "center":
                guard let point: Center = read() else { break }
                if abs(point.lat) <= 90 && abs(point.lng) <= 180 {
                    center = GeoPoint(latitude: point.lat, longitude: point.lng)
                } else {
                    unread.append(key.stringValue)
                }
            // The order of the web's list, not a filter.
            case "feedTab": break
            default: unread.append(key.stringValue)
            }
        }
    }

    /// This search as the app runs it, or nil when the app cannot tell what it looks for. A filter that
    /// belongs to the other kind of search changes nothing on the web either, so it is not mentioned.
    func opened(_ geography: PublicGeography?) -> OpenedSearch? {
        var leftOut = unread.map { LeftOut(field: $0) }
        func refuse(_ field: String, _ value: String) {
            leftOut.append(LeftOut(field: field, value: String(value.prefix(60))))
        }
        func choice(_ value: String?, _ choices: [String], as field: String) -> String {
            guard let value else { return "" }
            if choices.contains(value) { return value }
            refuse(field, value)
            return ""
        }

        let kind: DiscoveryKind
        switch intent {
        case "resources": kind = .resources
        case "requests":
            switch choice(postType, ["request", "offer"], as: "postType") {
            case "request": kind = .requests
            case "offer": kind = .offers
            default: kind = .posts
            }
        default: return nil
        }
        var query = DiscoveryQuery(kind)
        // Absent means every status; a new search would start on open ones.
        query.status = ""

        if let text {
            query.search = DiscoveryQuery.clipped(text)
            if query.search != text { leftOut.append(LeftOut(field: "text")) }
        }
        if let postalCode {
            if postalCode.utf8.count == 5 && postalCode.utf8.allSatisfy({ (48...57).contains($0) }) {
                query.postalCode = postalCode
            } else {
                refuse("postalCode", postalCode)
            }
        }
        var meters = radiusMeters
        if let value = meters, !(1000...250_000).contains(value) {
            refuse("radiusMeters", String(value))
            meters = nil
        }
        // A ZIP takes the place of a point.
        var point = query.postalCode.isEmpty ? center : nil
        if let saved = point,
           let county = geography?.county(savedAs: saved, meters: meters ?? DiscoveryQuery.defaultDistanceKm * 1000) {
            query.county = county
            point = nil
        }
        query.savedCenter = point

        var rounded = false
        // A county has its own size. Requests for a ZIP are matched by the ZIP alone, as on the web.
        if let meters, point != nil || (!query.postalCode.isEmpty && kind == .resources) {
            rounded = meters % 1000 != 0
            let kilometers = (meters + 999) / 1000
            query.radiusKm = kilometers == DiscoveryQuery.defaultDistanceKm ? 0 : kilometers
        }

        if kind == .resources {
            query.category = choice(resourceCategory, kind.categories, as: "resourceCategory")
            query.service = choice(resourceService, DiscoveryQuery.services, as: "resourceService")
            query.program = choice(resourceProgram, DiscoveryQuery.programs, as: "resourceProgram")
            query.includeLibraries = includeLibraries
        } else {
            query.category = choice(category, kind.categories, as: "category")
            query.status = choice(status, kind.statuses, as: "status")
            if let minUrgency {
                if (1...5).contains(minUrgency) { query.urgency = minUrgency } else { refuse("minUrgency", String(minUrgency)) }
            }
        }
        return OpenedSearch(query: query, leftOut: leftOut, rounded: rounded)
    }
}
