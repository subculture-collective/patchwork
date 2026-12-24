package org.example.patchwork.shell.discovery

import kotlin.math.cos
import org.json.JSONObject

/**
 * What the map shows at a zoom. MapLibre counts zoom in 512-pixel tiles, so each number is one lower than
 * on the web. [zoom] is where the level's button goes; the level itself starts at [from].
 */
enum class MapLevel(val from: Double, val zoom: Double) {
    STATES(0.0, 4.0), COUNTIES(6.0, 7.0), ZIPS(9.0, 10.0);

    /** Far enough past [from] that rounding does not drop the map back a level. */
    val inside get() = from + 0.1

    companion object { fun at(zoom: Double) = entries.last { zoom >= it.from } }
}

/** Degrees. A box across the date line has a west below -180. */
data class MapBox(val west: Double, val south: Double, val east: Double, val north: Double) {
    fun meets(other: MapBox) = south <= other.north && north >= other.south &&
        listOf(-360.0, 0.0, 360.0).any { west + it <= other.east && east + it >= other.west }
}

data class MapCamera(val latitude: Double, val longitude: Double, val zoom: Double)

/** The server's counts. Each cell is one published ZIP or county, never a person's place. */
data class MapCounts(val total: Int, val located: Int, val truncated: Boolean, val cells: List<Cell>) {
    data class Cell(val count: Int, val countyId: String, val postalCode: String)

    companion object {
        fun decode(json: JSONObject): MapCounts {
            val aggregates = json.getJSONObject("aggregates")
            val total = aggregates.getInt("requestCount")
            val located = aggregates.getInt("locatedRequestCount")
            require(located in 0..total)
            val cells = aggregates.getJSONArray("cells")
            return MapCounts(total, located, aggregates.optBoolean("truncated"), (0 until cells.length()).map {
                val cell = cells.getJSONObject(it)
                Cell(cell.getInt("count").also { count -> require(count >= 0) },
                    if (cell.isNull("countyId")) "" else cell.getString("countyId"),
                    if (cell.isNull("postalCode")) "" else cell.getString("postalCode"))
            })
        }
    }
}

/** A state, county or ZIP with its count, at its published reference point. */
data class MapArea(val id: String, val level: MapLevel, val label: String, val latitude: Double, val longitude: Double,
    val box: MapBox, val stateId: String, val countyId: String = "", val count: Int = 0)

/** The counted areas of each level, largest count first. */
data class MapAreas(val byLevel: Map<MapLevel, List<MapArea>>, val total: Int, val located: Int, val truncated: Boolean) {
    /** Matches that name a county and no ZIP, so no ZIP area shows them. */
    val countyOnly = byLevel.getValue(MapLevel.COUNTIES).sumOf { it.count } - byLevel.getValue(MapLevel.ZIPS).sumOf { it.count }

    /** What the list beside the map offers: everything in the chosen area, or everything on screen. */
    fun listed(level: MapLevel, focus: MapArea?, view: MapBox?): List<MapArea> = byLevel.getValue(level).filter {
        when {
            level == MapLevel.STATES -> true
            focus?.level == MapLevel.COUNTIES && level == MapLevel.ZIPS -> it.countyId == focus.id
            focus != null -> it.stateId == focus.stateId
            else -> view == null || view.meets(it.box)
        }
    }
}

/** Turns IDs into places, from the same published files the web app and the server use. */
class MapPlaces(private val geography: PublicGeography, private val stateBounds: Map<String, MapBox>) {
    private val states: Map<String, MapArea> by lazy {
        geography.countyIds().mapNotNull(::county).groupBy { it.stateId }.mapNotNull { (id, counties) ->
            val box = stateBounds[id] ?: return@mapNotNull null
            // The middle of its counties, which unlike the middle of the box is on land.
            id to MapArea(id, MapLevel.STATES, geography.name(id), counties.sumOf { it.latitude } / counties.size,
                counties.sumOf { if (it.longitude > box.east) it.longitude - 360 else it.longitude } / counties.size, box, id)
        }.toMap()
    }

    fun state(id: String): MapArea? = states[id]

    fun county(id: String): MapArea? = runCatching { geography.selected("", id) }.getOrNull()?.let {
        MapArea(id, MapLevel.COUNTIES, it.label, it.latitude, it.longitude, it.box(), id.take(2), id)
    }

    fun zip(id: String): MapArea? = runCatching { geography.selected(id, "") }.getOrNull()?.let {
        val county = geography.postalArea(id)!!.countyId
        MapArea(id, MapLevel.ZIPS, "$id, ${it.label}", it.latitude, it.longitude, it.box(), county.take(2), county)
    }

    fun area(level: MapLevel, id: String) = when (level) {
        MapLevel.STATES -> state(id); MapLevel.COUNTIES -> county(id); MapLevel.ZIPS -> zip(id)
    }

    /** The states whose boundary files [view] needs. */
    fun visibleStates(view: MapBox): Set<String> = stateBounds.filterValues(view::meets).keys

    fun areas(counts: MapCounts): MapAreas {
        val sums = MapLevel.entries.associateWith { mutableMapOf<String, Int>() }
        fun add(level: MapLevel, id: String, count: Int) = sums.getValue(level).merge(id, count, Int::plus)
        counts.cells.forEach { cell ->
            // An ID this app does not know stays in the list and off the map.
            val county = if (cell.countyId.isNotEmpty()) cell.countyId.takeIf { geography.name(it).isNotEmpty() }
                else geography.postalArea(cell.postalCode)?.countyId
            if (county == null) return@forEach
            add(MapLevel.STATES, county.take(2), cell.count)
            add(MapLevel.COUNTIES, county, cell.count)
            if (cell.countyId.isEmpty()) add(MapLevel.ZIPS, cell.postalCode, cell.count)
        }
        return MapAreas(sums.mapValues { (level, byId) ->
            byId.filterValues { it > 0 }.mapNotNull { (id, count) -> area(level, id)?.copy(count = count) }
                .sortedWith(compareByDescending<MapArea> { it.count }.thenBy { it.label })
        }, counts.total, counts.located, counts.truncated)
    }

    companion object {
        fun bounds(json: JSONObject): Map<String, MapBox> = json.keys().asSequence().associateWith { id ->
            json.getJSONArray(id).let { MapBox(it.getDouble(0), it.getDouble(1), it.getDouble(2), it.getDouble(3)) }
        }
    }
}

/** A square as wide as the published area's circle. It only sets how far the map zooms. */
private fun PublicArea.box(): MapBox {
    val high = radiusKm / 111
    val wide = high / cos(Math.toRadians(latitude))
    return MapBox(longitude - wide, latitude - high, longitude + wide, latitude + high)
}
