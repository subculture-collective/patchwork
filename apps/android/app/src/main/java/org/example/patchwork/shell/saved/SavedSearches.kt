package org.example.patchwork.shell.saved

import kotlin.math.roundToInt
import org.example.patchwork.shell.discovery.DEFAULT_DISTANCE_KM
import org.example.patchwork.shell.discovery.DiscoveryKind
import org.example.patchwork.shell.discovery.DiscoveryQuery
import org.example.patchwork.shell.discovery.GeoPoint
import org.example.patchwork.shell.discovery.PublicGeography
import org.example.patchwork.shell.discovery.SavedCenter
import org.example.patchwork.shell.discovery.aidCategories
import org.example.patchwork.shell.discovery.countyRadiusKm
import org.example.patchwork.shell.discovery.directoryCategories
import org.example.patchwork.shell.discovery.resourcePrograms
import org.example.patchwork.shell.discovery.resourceServices
import org.json.JSONObject

/**
 * What is stored for the search for public resources behind the results, in the web app's fields.
 * The area is a ZIP, or a point rounded to about 1 km: the county's, a saved one, or, as on the web,
 * the approximate position the person searched near. Reading [geography] blocks.
 */
fun searchToSave(query: DiscoveryQuery, position: GeoPoint?, geography: () -> PublicGeography): JSONObject {
    require(query.kind == DiscoveryKind.RESOURCES)
    val search = JSONObject().put("nearbyIntent", "resources")
    var meters = (if (query.radiusKm > 0) query.radiusKm else DEFAULT_DISTANCE_KM) * 1000
    var center: GeoPoint? = null
    when {
        query.postalCode.isNotEmpty() -> search.put("postalCode", query.postalCode)
        query.countyId.isNotEmpty() -> {
            val county = requireNotNull(geography().selected("", query.countyId))
            center = GeoPoint.coarse(county.latitude, county.longitude)
            meters = (countyRadiusKm(county) * 1000).roundToInt()
        }
        query.savedCenter != null -> center = GeoPoint.coarse(query.savedCenter.latitude, query.savedCenter.longitude)
        position != null -> center = GeoPoint.coarse(position.latitude, position.longitude)
    }
    center?.let { search.put("center", JSONObject().put("lat", it.latitude).put("lng", it.longitude)) }
    if (center != null || query.postalCode.isNotEmpty()) search.put("radiusMeters", meters)
    if (query.search.isNotBlank()) search.put("text", query.search.trim())
    if (query.category.isNotEmpty()) search.put("resourceCategory", query.category)
    if (query.service.isNotEmpty()) search.put("resourceService", query.service)
    if (query.program.isNotEmpty()) search.put("resourceProgram", query.program)
    if (query.includeLibraries) search.put("includeLibraries", true)
    return search
}

/**
 * A saved search as this app runs it. [incomplete] means part of it could not be carried over, and
 * [rounded] that its distance was rounded up to a whole kilometre. The person is told about both.
 */
data class OpenedSearch(val query: DiscoveryQuery, val incomplete: Boolean = false, val rounded: Boolean = false)

private val fields = setOf("nearbyIntent", "postalCode", "center", "radiusMeters", "postType", "category", "status",
    "minUrgency", "feedTab", "text", "resourceCategory", "resourceService", "resourceProgram", "includeLibraries")

/** Null when this app cannot tell what the search looks for. Reading [geography] blocks. */
fun openSearch(search: JSONObject, geography: () -> PublicGeography): OpenedSearch? {
    val resources = when (search.opt("nearbyIntent")) {
        null, "resources" -> true
        "requests" -> false
        else -> return null
    }
    var incomplete = search.keys().asSequence().any { it !in fields }
    fun <T> read(key: String, value: (Any) -> T?): T? {
        val found = search.opt(key) ?: return null
        return value(found).also { if (it == null) incomplete = true }
    }
    fun choice(key: String, choices: List<String>) = read(key) { value -> choices.firstOrNull { it == value } }.orEmpty()

    val text = read("text") { it as? String }.orEmpty()
    val postalCode = read("postalCode") { value -> (value as? String)?.takeIf { Regex("[0-9]{5}").matches(it) } }.orEmpty()
    val point = read("center") { value ->
        val center = value as? JSONObject ?: return@read null
        val latitude = (center.opt("lat") as? Number)?.toDouble() ?: return@read null
        val longitude = (center.opt("lng") as? Number)?.toDouble() ?: return@read null
        if (latitude in -90.0..90.0 && longitude in -180.0..180.0) SavedCenter(latitude, longitude) else null
    }.takeIf { postalCode.isEmpty() }
    val meters = read("radiusMeters") { value -> (value as? Int)?.takeIf { it in 1000..250_000 } }
    val county = point?.let { countyAt(geography(), it, meters ?: (DEFAULT_DISTANCE_KM * 1000)) }.orEmpty()
    val center = point.takeIf { county.isEmpty() }
    var radius = 0
    var rounded = false
    // A county has its own size, and a distance with nothing to measure from does nothing.
    if (meters != null && (postalCode.isNotEmpty() || center != null)) {
        rounded = meters % 1000 != 0
        radius = ((meters + 999) / 1000).takeIf { it != DEFAULT_DISTANCE_KM } ?: 0
    }

    val area = DiscoveryQuery(search = text, postalCode = postalCode, countyId = county, radiusKm = radius,
        savedCenter = center)
    val query = if (resources) area.copy(kind = DiscoveryKind.RESOURCES,
        category = choice("resourceCategory", directoryCategories),
        service = choice("resourceService", resourceServices),
        program = choice("resourceProgram", resourcePrograms),
        includeLibraries = read("includeLibraries") { it as? Boolean } == true)
    else area.copy(kind = when (choice("postType", listOf("request", "offer"))) {
            "request" -> DiscoveryKind.REQUESTS
            "offer" -> DiscoveryKind.OFFERS
            else -> DiscoveryKind.POSTS
        },
        category = choice("category", aidCategories),
        status = choice("status", listOf("open", "in-progress", "resolved", "closed")),
        urgency = read("minUrgency") { value -> (value as? Int)?.takeIf { it in 1..5 } } ?: 0)
    return OpenedSearch(query, incomplete, rounded)
}

/** The county this app saved as [center] and [meters], written as the county field takes it; empty if none. */
private fun countyAt(geography: PublicGeography, center: SavedCenter, meters: Int): String =
    geography.countyIds().mapNotNull { geography.selected("", it) }.singleOrNull { county ->
        val point = GeoPoint.coarse(county.latitude, county.longitude)
        point.latitude == center.latitude && point.longitude == center.longitude &&
            (countyRadiusKm(county) * 1000).roundToInt() == meters
    }?.label.orEmpty()
