import Foundation

/// A supported ZIP's county. A small one covers so little land that the ZIP may give away where someone is.
struct PostalArea: Equatable {
    let countyId, county, state: String
    let isSmall: Bool
}

/// The public ZIP and county points packaged with the app, from `packages/at-lexicons`.
/// Searching by them needs no location permission.
/// Nothing in it changes after `init`, so it can be read in the background and handed over.
struct PublicGeography: @unchecked Sendable {
    struct Point: Equatable {
        let latitude, longitude, radiusKm: Double
        /// How far a search for a county reaches: at least across the county.
        var countyRadiusKm: Double { max(25, radiusKm) }
    }

    private let postal, counties: [String: [Any]]
    private let names: [String: String]

    init(directory: URL) throws {
        func read<Value>(_ name: String) throws -> [String: Value] {
            let data = try Data(contentsOf: directory.appendingPathComponent(name))
            guard let object = try JSONSerialization.jsonObject(with: data) as? [String: Value] else {
                throw DiscoveryFailure.failed
            }
            return object
        }
        postal = try read("postal-index.json")
        counties = try read("county-index.json")
        names = try read("geography-names.json")
    }

    /// The point of a supported five-digit ZIP.
    func postalPoint(_ code: String) -> Point? {
        guard Self.isFiveDigits(code), let values = postal[code] else { return nil }
        return point(values, areaAt: 4)
    }

    /// The county of a supported five-digit ZIP.
    func postalArea(_ code: String) -> PostalArea? {
        guard Self.isFiveDigits(code), let values = postal[code], values.count > 4,
              let countyId = values[2] as? String, let state = values[3] as? String,
              let county = names[countyId], let stateName = names[state],
              let squareMetres = values[4] as? Double else { return nil }
        // The same threshold as SMALL_POSTAL_AREA_SQUARE_METRES in packages/at-lexicons.
        return PostalArea(countyId: countyId, county: county, state: stateName, isSmall: squareMetres < 1_000_000)
    }

    /// The point of a county, named by its five-digit code or as "Cook County, Illinois".
    func countyPoint(_ county: String) -> Point? {
        guard let id = countyID(county), let values = counties[id] else { return nil }
        return point(values, areaAt: 3)
    }

    /// The public name, such as "Cook County, Illinois", and the point of a five-digit ZIP or a named county.
    func area(_ value: String) -> (label: String, point: Point)? {
        let zip = Self.isFiveDigits(value)
        guard let point = zip ? postalPoint(value) : countyPoint(value),
              let county = zip ? postal[value]?[2] as? String : countyID(value),
              let label = countyLabel(county) else { return nil }
        return (label, point)
    }

    var countyIDs: [String] { Array(counties.keys) }

    /// The name of a state's two-digit code or a county's five-digit one.
    func name(_ id: String) -> String? { names[id] }

    /// "Cook County, Illinois" for a five-digit code.
    func countyLabel(_ id: String) -> String? {
        guard let name = names[id], let state = counties[id]?[2] as? String, let stateName = names[state] else { return nil }
        return "\(name), \(stateName)"
    }

    /// The one county that a saved search for a county would keep as this point and distance, written
    /// as the county field takes it.
    func county(savedAs center: GeoPoint, meters: Int) -> String? {
        let matches = counties.filter { _, values in
            guard let area = point(values, areaAt: 3) else { return false }
            return GeoPoint.coarse(latitude: area.latitude, longitude: area.longitude) == center
                && Int((area.countyRadiusKm * 1000).rounded()) == meters
        }
        guard matches.count == 1, let id = matches.first?.key, let label = countyLabel(id) else { return nil }
        return countyID(label) == id ? label : id
    }

    func countyID(_ county: String) -> String? {
        if Self.isFiveDigits(county) { return county }
        let matches = counties.keys.filter { countyLabel($0)?.caseInsensitiveCompare(county) == .orderedSame }
        return matches.count == 1 ? matches[0] : nil
    }

    private func point(_ values: [Any], areaAt: Int) -> Point? {
        guard values.count > areaAt, let latitude = values[0] as? Double, let longitude = values[1] as? Double,
              let squareMetres = values[areaAt] as? Double else { return nil }
        return Point(latitude: latitude, longitude: longitude,
                     radiusKm: min(250, max(1, (squareMetres / .pi).squareRoot() / 1000)))
    }

    private static func isFiveDigits(_ value: String) -> Bool {
        value.utf8.count == 5 && value.utf8.allSatisfy { (48...57).contains($0) }
    }
}
