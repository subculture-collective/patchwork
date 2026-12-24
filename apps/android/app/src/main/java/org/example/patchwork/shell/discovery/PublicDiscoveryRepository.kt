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

    fun url(query: DiscoveryQuery): HttpUrl {
        require(query.page in 1..100_000 && query.dataset in setOf("all", "community", "demo"))
        require(query.search.length <= if (query.kind == DiscoveryKind.ORGANIZATIONS) 120 else 200)
        val area = geography.selected(query.postalCode, query.countyId)
        val url = api.url(query.kind.path)
        url.addQueryParameter("searchText", query.search)
        url.addQueryParameter("page", query.page.toString()).addQueryParameter("pageSize", "20")
            .addQueryParameter("dataset", query.dataset)
        if (query.kind != DiscoveryKind.ORGANIZATIONS) {
            if (query.status.isNotEmpty()) url.addQueryParameter(
                if (query.kind == DiscoveryKind.VOLUNTEERS) "availability" else "status", query.status)
        }
        if (query.kind == DiscoveryKind.REQUESTS || query.kind == DiscoveryKind.OFFERS) {
            url.addQueryParameter("postType", if (query.kind == DiscoveryKind.OFFERS) "offer" else "request")
            if (query.postalCode.isNotEmpty()) url.addQueryParameter("postalCode", query.postalCode)
        }
        if (query.kind in setOf(DiscoveryKind.REQUESTS, DiscoveryKind.OFFERS, DiscoveryKind.RESOURCES)) {
            if (query.category.isNotEmpty()) url.addQueryParameter("category", query.category)
            if (area != null && (query.kind == DiscoveryKind.RESOURCES || query.postalCode.isEmpty())) {
                url.addQueryParameter("latitude", area.latitude.toString()).addQueryParameter("longitude", area.longitude.toString())
                    .addQueryParameter("radiusKm", maxOf(25.0, area.radiusKm).toString())
            }
        }
        return url.build()
    }

    fun load(query: DiscoveryQuery): DiscoveryResult {
        val url = try { url(query) } catch (_: Exception) { throw DiscoveryFailure("INVALID_QUERY") }
        val key = url.toString()
        return try {
            val page = PublicDiscoveryDecoder.page(api.get(url), query, now())
            try { cache.write(key, page) } catch (_: Exception) { /* Online discovery does not depend on writable cache storage. */ }
            DiscoveryResult(page, false)
        } catch (error: Exception) {
            val code = (error as? DiscoveryFailure)?.code ?: "REQUEST_FAILED"
            if (code in setOf("INVALID_QUERY", "NOT_FOUND")) throw DiscoveryFailure(code)
            cache.read(key)?.let { return DiscoveryResult(it, true, code) }
            throw DiscoveryFailure(code)
        }
    }

    fun organization(id: String): PublicCard = PublicDiscoveryDecoder.organization(api.get(
        api.url("/organizations/profile").addQueryParameter("id", id).build()))
}
