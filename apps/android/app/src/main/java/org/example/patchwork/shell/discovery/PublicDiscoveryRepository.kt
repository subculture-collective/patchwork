package org.example.patchwork.shell.discovery

import java.io.File
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import okhttp3.HttpUrl
import org.json.JSONObject

class DiscoveryFailure(val code: String) : Exception(code)
data class DiscoveryResult(val value: PublicPage, val stale: Boolean, val code: String? = null)

/** Only public DTOs enter this bounded cache, never raw HTTP bodies or authentication state. */
class PublicDiscoveryCache(private val directory: File, private val now: () -> Instant = Instant::now) {
    companion object { const val MAX_ENTRY_BYTES = 256 * 1024; const val MAX_ENTRIES = 20 }
    private fun path(key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(directory, "$hash.json")
    }
    @Synchronized fun read(key: String): PublicPage? {
        val file = path(key)
        if (!file.exists()) return null
        return try {
            require(file.length() <= MAX_ENTRY_BYTES)
            PublicPage.cached(JSONObject(file.readText())).also { page ->
                val age = Duration.between(page.fetchedAt, now())
                require(!age.isNegative && age < Duration.ofHours(24))
            }
        } catch (_: Exception) { file.delete(); null }
    }
    @Synchronized fun write(key: String, page: PublicPage) {
        val content = page.json().toString().toByteArray()
        if (content.size > MAX_ENTRY_BYTES) return
        directory.mkdirs()
        val target = path(key)
        val temporary = File(directory, target.name + ".tmp")
        try {
            temporary.writeBytes(content)
            check(temporary.renameTo(target))
            // Only task-owned cache files are eligible; snapshots are oldest-fetch-first.
            directory.listFiles { file -> file.name.matches(Regex("[a-f0-9]{64}[.]json")) }
                ?.filter { it != target }?.sortedByDescending { it.lastModified() }
                ?.drop(MAX_ENTRIES - 1)?.forEach { it.delete() }
        } finally { temporary.delete() }
    }
}

class PublicDiscoveryRepository(
    baseUrl: String, private val geography: PublicGeography,
    private val cache: PublicDiscoveryCache, private val now: () -> Instant = Instant::now
) {
    private val api = PublicApi(baseUrl)

    fun url(query: DiscoveryQuery, position: GeoPoint? = null, map: Boolean = false): HttpUrl {
        require(query.page in 1..100_000 && query.dataset in setOf("all", "community", "demo"))
        require(query.search.length <= 120)
        require(query.urgency in 0..5 && query.maxAgeHours in 0..8760 && query.radiusKm in 0..250)
        val area = geography.selected(query.postalCode, query.countyId)
        val url = api.url(if (!map) query.kind.path else if (query.kind.isPosts) "/query/map" else "/query/resource-map")
        url.addQueryParameter("searchText", query.search)
        url.addQueryParameter("page", query.page.toString()).addQueryParameter("pageSize", if (map) "1" else "20")
            .addQueryParameter("dataset", query.dataset)
        if (query.kind != DiscoveryKind.ORGANIZATIONS && query.status.isNotEmpty()) url.addQueryParameter(
            if (query.kind == DiscoveryKind.VOLUNTEERS) "availability" else "status", query.status)
        if (query.kind.isPosts) {
            query.kind.postType?.let { url.addQueryParameter("postType", it) }
            if (query.postalCode.isNotEmpty()) url.addQueryParameter("postalCode", query.postalCode)
            // The web app's five levels on the server's four.
            if (query.urgency > 0) url.addQueryParameter("minimumUrgency",
                listOf("low", "low", "medium", "high", "critical")[query.urgency - 1])
            if (query.maxAgeHours > 0) url.addQueryParameter("freshnessHours", query.maxAgeHours.toString())
        }
        if (query.kind == DiscoveryKind.RESOURCES) {
            if (query.service.isNotEmpty()) url.addQueryParameter("service", query.service)
            if (query.program.isNotEmpty()) url.addQueryParameter("program", query.program)
            if (query.includeLibraries) url.addQueryParameter("includeLibraries", "true")
        }
        if (query.kind.usesArea) {
            require(position == null || area == null)
            require(query.savedCenter == null || (position == null && area == null))
            if (query.category.isNotEmpty()) url.addQueryParameter("category", query.category)
            // Requests and offers for a ZIP are matched by the ZIP itself, as on the web.
            val saved = query.savedCenter?.let { GeoPoint(it.latitude, it.longitude) }
            val center = position ?: saved ?: area?.takeIf { query.kind == DiscoveryKind.RESOURCES || query.postalCode.isEmpty() }
                ?.let { GeoPoint(it.latitude, it.longitude) }
            if (center != null) {
                val radius = when {
                    query.countyId.isNotEmpty() -> countyRadiusKm(area!!)
                    query.radiusKm > 0 -> query.radiusKm.toDouble()
                    else -> DEFAULT_DISTANCE_KM.toDouble()
                }
                url.addQueryParameter("latitude", center.latitude.toString())
                    .addQueryParameter("longitude", center.longitude.toString())
                    .addQueryParameter("radiusKm", radius.toString())
            }
        }
        return url.build()
    }

    /**
     * A search by [position], or around a saved point that may have been one, is never read from or written
     * to the cache: the address holds the point.
     */
    fun load(query: DiscoveryQuery, position: GeoPoint? = null): DiscoveryResult {
        val sent = position?.takeIf { query.kind.usesArea }
        val url = try { url(query, sent) } catch (_: Exception) { throw DiscoveryFailure("INVALID_QUERY") }
        val saved = query.savedCenter?.takeIf { query.kind.usesArea }?.let { GeoPoint(it.latitude, it.longitude) }
        val key = if (sent == null && saved == null) url.toString() else null
        return try {
            // The server sends no distance for resources, so measure from the point searched, as the web app does.
            val origin = if (query.kind != DiscoveryKind.RESOURCES) null else sent ?: saved
                ?: geography.selected(query.postalCode, query.countyId)?.let { GeoPoint(it.latitude, it.longitude) }
            val page = PublicDiscoveryDecoder.page(api.get(url), query, now(), origin)
            if (key != null) try { cache.write(key, page) } catch (_: Exception) { /* Online discovery does not depend on writable cache storage. */ }
            DiscoveryResult(page, false)
        } catch (error: Exception) {
            val code = (error as? DiscoveryFailure)?.code ?: "REQUEST_FAILED"
            if (code in setOf("INVALID_QUERY", "NOT_FOUND")) throw DiscoveryFailure(code)
            key?.let(cache::read)?.let { return DiscoveryResult(it, true, code) }
            throw DiscoveryFailure(code)
        }
    }

    /**
     * The counts for the map, with the list's filters and its ZIP or county. A saved search's point may be
     * where someone was, so it is left out and the counts cover every area.
     */
    fun mapCounts(query: DiscoveryQuery): MapCounts {
        val url = try { url(query.copy(savedCenter = null, page = 1), map = true) } catch (_: Exception) {
            throw DiscoveryFailure("INVALID_QUERY")
        }
        // One count for every ZIP and county can take several megabytes.
        return MapCounts.decode(api.get(url, 8 * 1024 * 1024L))
    }

    /**
     * The public addresses in [view], with the list's filters and area. The server sends only addresses that are
     * approved now, so this is never cached. A saved point is left out unless it was chosen on the map.
     */
    fun placeMap(query: DiscoveryQuery, view: MapBox): PlaceMap {
        val asked = query.copy(savedCenter = query.savedCenter?.takeIf { it.fromMap }, page = 1)
        val url = try { url(asked, map = true).newBuilder() } catch (_: Exception) { throw DiscoveryFailure("INVALID_QUERY") }
        view.viewport().forEach { (name, value) -> url.addQueryParameter(name, value) }
        return PlaceMap.decode(api.get(url.build(), 2 * 1024 * 1024L))
    }

    /** One public request or offer, for a link to it. Never cached. A post that is closed or hidden is not found. */
    fun post(uri: String): PublicCard = PublicDiscoveryDecoder.post(api.get(
        api.url("/query/aid-post").addQueryParameter("uri", uri).build())).also {
        if (it.id != uri) throw DiscoveryFailure("INVALID_RESPONSE")
    }

    fun organization(id: String): PublicCard = PublicDiscoveryDecoder.organization(api.get(
        api.url("/organizations/profile").addQueryParameter("id", id).build()))
}
