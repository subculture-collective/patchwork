import Foundation

/// One circle on the map: a place, or several with their number.
struct MapPin: Equatable {
    let id: String
    let latitude, longitude: Double
    let count: Int
}

struct PlaceName: Equatable {
    let uri, name: String
}

/// One cell of the server's answer: a place, several places at one address, or several addresses close together.
struct PlaceCell: Equatable, Identifiable {
    let latitude, longitude: Double
    let count: Int
    /// At most 20 of the places at one address, and none when there are several addresses.
    let members: [PlaceName]
    let box: MapBox
    /// The county nearest to several addresses. It only tells their buttons apart.
    var near = ""

    var id: String { count == 1 ? members[0].uri : "\(box.west),\(box.south),\(box.east),\(box.north)" }
}

/// The public addresses that are approved now and inside the asked view (`mapped`), out of all matches (`total`).
/// The server decides which places have one; the app draws nothing that is not in here.
struct PlaceMap: Equatable {
    static let memberLimit = 20

    let total, mapped: Int
    var cells: [PlaceCell]

    var others: Int { max(0, total - mapped) }
    var pins: [MapPin] {
        cells.map { MapPin(id: $0.id, latitude: $0.latitude, longitude: $0.longitude, count: $0.count) }
    }

    static func decode(_ data: Data) throws -> PlaceMap {
        struct Answer: Decodable {
            struct Member: Decodable { let uri, name: String }
            struct Cell: Decodable {
                let latitude, longitude, west, south, east, north: Double
                let count: Int
                let members: [Member]
            }
            let total, mapped: Int
            let cells: [Cell]
        }
        let answer = try Readback.decode(Answer.self, from: data)
        guard answer.mapped >= 0, answer.cells.allSatisfy({ cell in
            (-90...90).contains(cell.latitude) && (-180...180).contains(cell.longitude)
                && cell.count >= 1 && (cell.count > 1 || cell.members.count == 1)
        }) else { throw DiscoveryFailure.failed }
        let cells = answer.cells.map { cell in
            PlaceCell(latitude: cell.latitude, longitude: cell.longitude, count: cell.count,
                      members: cell.members.prefix(memberLimit).map { PlaceName(uri: $0.uri, name: $0.name) },
                      box: MapBox(west: cell.west, south: cell.south, east: cell.east, north: cell.north))
        }
        return PlaceMap(total: answer.total, mapped: answer.mapped, cells: cells.sorted {
            ($1.count, $0.members.first?.name ?? "") < ($0.count, $1.members.first?.name ?? "")
        })
    }
}

extension MapBox {
    private var isWorld: Bool { east - west >= 360 }

    /// The bounds and grid size for `/query/resource-map`. Its west may be greater than its east, across the date line.
    var viewport: [(String, String)] {
        [("mapZoom", String(gridZoom)),
         ("west", String(isWorld ? -180 : Self.wrapped(west))), ("east", String(isWorld ? 180 : Self.wrapped(east))),
         ("south", String(max(south, -90))), ("north", String(min(north, 90)))]
    }

    /// The web's zoom for a view this wide on a phone. The server groups addresses more finely as it grows, up to 20.
    var gridZoom: Int { Int(min(max(log2(540 / max(east - west, 1e-9)).rounded(.up), 0), 20)) }

    /// This box with room around it, so that nothing sits on the edge and one address is not a view without size.
    var roomy: MapBox {
        let (wide, high) = (max((east - west) / 4, 0.0003), max((north - south) / 4, 0.0003))
        return MapBox(west: west - wide, south: south - high, east: east + wide, north: north + high)
    }

    /// The circle that "search this area" looks in, as on the web: the middle rounded to about 1 km, and the
    /// distance to the corner. Nil for a view wider than the API searches.
    var circle: MapCircle? {
        let middle = GeoPoint.coarse(latitude: (south + north) / 2, longitude: Self.wrapped((west + east) / 2))
        let radius = middle.kilometers(to: GeoPoint(latitude: north, longitude: east)).rounded(.up)
        return radius > 250 || east - west >= 180 ? nil : MapCircle(center: middle, radiusKm: max(1, Int(radius)))
    }

    private static func wrapped(_ longitude: Double) -> Double {
        longitude - 360 * ((longitude + 180) / 360).rounded(.down)
    }
}
