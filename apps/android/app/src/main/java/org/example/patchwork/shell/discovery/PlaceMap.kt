package org.example.patchwork.shell.discovery

import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log2
import org.json.JSONObject

/** One circle on the map: a place, or several with their number. */
data class MapPin(val id: String, val latitude: Double, val longitude: Double, val count: Int)

data class PlaceName(val uri: String, val name: String)

/**
 * One cell of the server's answer: a place, several places at one address, or several addresses close together.
 * [members] names at most 20 places, and nobody when there are several addresses.
 */
data class PlaceCell(val latitude: Double, val longitude: Double, val count: Int, val members: List<PlaceName>, val box: MapBox,
    /** The county nearest to several addresses. It only tells their buttons apart. */
    val near: String = "") {
    val id get() = if (count == 1) members.single().uri else "${box.west},${box.south},${box.east},${box.north}"
}

/**
 * The public addresses that are approved now and inside the asked view ([mapped]), out of all matches ([total]).
 * The server decides which places have one; the app draws nothing that is not in here.
 */
data class PlaceMap(val total: Int, val mapped: Int, val cells: List<PlaceCell>) {
    companion object {
        fun decode(json: JSONObject): PlaceMap {
            val cells = json.getJSONArray("cells")
            return PlaceMap(json.getInt("total"), json.getInt("mapped").also { require(it >= 0) }, (0 until cells.length()).map { index ->
                val cell = cells.getJSONObject(index)
                val members = cell.getJSONArray("members")
                val latitude = cell.getDouble("latitude")
                val longitude = cell.getDouble("longitude")
                require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
                PlaceCell(latitude, longitude, cell.getInt("count"), (0 until minOf(members.length(), 20)).map {
                    members.getJSONObject(it).run { PlaceName(getString("uri"), getString("name")) }
                }, MapBox(cell.getDouble("west"), cell.getDouble("south"), cell.getDouble("east"), cell.getDouble("north"))).also {
                    require(it.count >= 1 && (it.count > 1 || it.members.size == 1))
                }
            }.sortedWith(compareByDescending<PlaceCell> { it.count }.thenBy { it.members.firstOrNull()?.name }))
        }
    }
}

/** The bounds and grid size for `/query/resource-map`. Its west may be greater than its east, across the date line. */
internal fun MapBox.viewport(): Map<String, String> {
    fun wrapped(longitude: Double) = (longitude + 180).mod(360.0) - 180
    val world = east - west >= 360
    return mapOf("mapZoom" to gridZoom.toString(),
        "west" to (if (world) -180.0 else wrapped(west)).toString(), "east" to (if (world) 180.0 else wrapped(east)).toString(),
        "south" to south.coerceAtLeast(-90.0).toString(), "north" to north.coerceAtMost(90.0).toString())
}

/** The web's zoom for a view this wide on a phone. The server groups addresses more finely as it grows, up to 20. */
internal val MapBox.gridZoom get() = ceil(log2(540 / (east - west))).toInt().coerceIn(0, 20)

/** This box with room around it, so that nothing sits on the edge and one address is not a view without size. */
internal fun MapBox.roomy(): MapBox {
    val wide = maxOf((east - west) / 4, 0.0003)
    val high = maxOf((north - south) / 4, 0.0003)
    return MapBox(west - wide, south - high, east + wide, north + high)
}

private fun around(center: GeoPoint, radiusKm: Double): MapBox {
    val high = radiusKm / 111
    val wide = high / cos(Math.toRadians(center.latitude))
    return MapBox(center.longitude - wide, center.latitude - high, center.longitude + wide, center.latitude + high)
}

/** Where the list's ZIP or county search looks, or nothing for a search without one. */
internal fun PublicGeography.searched(query: DiscoveryQuery): MapBox? = selected(query.postalCode, query.countyId)?.let {
    around(GeoPoint(it.latitude, it.longitude), when {
        query.countyId.isNotEmpty() -> countyRadiusKm(it)
        query.radiusKm > 0 -> query.radiusKm.toDouble()
        else -> DEFAULT_DISTANCE_KM.toDouble()
    })
}

/**
 * [query] for the area in [view], as on the web: its middle rounded to about 1 km, and the distance to its corner.
 * Nothing for a view wider than the API searches.
 */
internal fun searchArea(query: DiscoveryQuery, view: MapBox): DiscoveryQuery? {
    val middle = GeoPoint.coarse((view.south + view.north) / 2, ((view.west + view.east) / 2 + 180).mod(360.0) - 180)
    val radius = ceil(kilometersBetween(middle, view.north, view.east)).toInt()
    if (radius > 250 || view.east - view.west >= 180) return null
    return query.copy(postalCode = "", countyId = "", savedCenter = SavedCenter(middle.latitude, middle.longitude, fromMap = true),
        radiusKm = maxOf(1, radius), page = 1)
}
