package org.example.patchwork.shell.listing

import java.net.URLEncoder
import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.example.patchwork.shell.discovery.DiscoveryFailure
import org.example.patchwork.shell.discovery.PublicApi
import org.example.patchwork.shell.discovery.PublicCard
import org.json.JSONObject

/** An address the server sent with this answer. [lastChecked] is set once its evidence has expired. */
data class ListingAddress(val street: String, val latitude: Double, val longitude: Double, val lastChecked: String? = null)

data class ListingSource(val name: String, val url: String, val retrievedAt: String, val claimStatus: String = "",
    val providerConfirmedAt: String = "")

/** One public resource as its page shows it. It is never cached, so an address cannot outlive the server's answer. */
data class Listing(
    val uri: String, val name: String, val category: String, val area: String, val origin: String,
    val operationalStatus: String, val hours: String, val visitNotes: String, val phone: String, val contactUrl: String,
    val address: ListingAddress? = null, val source: ListingSource? = null, val services: ServiceProfile? = null
) {
    private val demo get() = origin == "synthetic"

    /** A `tel:` link, only for a number made of digits once its punctuation is removed. */
    val telephone: String? get() = phone.trim().takeIf { !demo && Regex("\\+?[\\d\\s().-]{3,30}").matches(it) }
        ?.replace(Regex("[\\s().-]"), "")?.takeIf { Regex("\\+?[0-9]{3,30}").matches(it) }?.let { "tel:$it" }

    val website: String? get() = if (demo) null else webLink(contactUrl)

    /** Directions lead only to an address the server published for this listing. */
    val directions: String? get() = address?.takeIf { !demo }?.let {
        "geo:${it.latitude},${it.longitude}?q=${it.latitude},${it.longitude}"
    }
}

/** An http or https link with a host and no sign-in part, or nothing. */
fun webLink(value: String): String? = value.trim().toHttpUrlOrNull()
    ?.takeIf { it.username.isEmpty() && it.password.isEmpty() }?.toString()

internal const val CATALOG = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/"

/** The last part of a listing's own page, `/places/<id>`. */
internal val listingId = Regex("[a-z0-9][a-z0-9-]{0,99}")

/** The web address to share: the listing's own page, or the directory for one without a page. */
fun shareUrl(webOrigin: String, uri: String): String {
    val id = if (uri.startsWith(CATALOG)) uri.removePrefix(CATALOG) else ""
    return webOrigin.trimEnd('/') + if (listingId.matches(id)) "/places/$id"
        else "/resources?resource=" + URLEncoder.encode(uri, "UTF-8")
}

/** What the list already knew, for when the listing cannot be loaded. It has no address. */
fun PublicCard.savedListing() = Listing(
    uri = id, name = title, category = category, area = area, origin = origin, operationalStatus = "",
    hours = hours, visitNotes = eligibility, phone = phone, contactUrl = contactUrl,
    source = if (sourceName.isEmpty()) null else ListingSource(sourceName, sourceUrl, retrievedAt)
)

internal fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key, "").takeIf { it.isNotBlank() }.orEmpty()

object ListingDecoder {
    fun decode(body: JSONObject, uri: String, now: Instant): Listing {
        val rows = body.getJSONArray("results")
        require(rows.length() == 1)
        val row = rows.getJSONObject(0)
        require(row.getString("uri") == uri)
        val contact = row.optJSONObject("contact")
        val source = row.optJSONObject("publicListing")?.let {
            ListingSource(it.text("sourceName"), it.text("sourceUrl"), it.text("sourceRetrievedAt"), it.text("claimStatus"),
                it.text("providerConfirmedAt"))
        }?.takeIf { it.name.isNotEmpty() && it.retrievedAt.isNotEmpty() }
        return Listing(
            uri = uri, name = row.getString("name"), category = row.text("category"), area = row.text("serviceArea"),
            origin = row.text("recordOrigin").ifEmpty { "visitor-created" },
            operationalStatus = row.text("operationalStatus"), hours = row.text("openHours"),
            visitNotes = row.text("eligibilityNotes"), phone = contact?.text("phone").orEmpty(),
            contactUrl = contact?.text("url").orEmpty(),
            address = row.optJSONObject("exactPublicAddress")?.let { address(it, source, now) }, source = source,
            services = ServiceProfileDecoder.decode(row)
        )
    }

    /** The web page's rules: a reviewed address needs a current approval; a publisher's keeps its date. */
    private fun address(json: JSONObject, source: ListingSource?, now: Instant): ListingAddress? {
        val street = json.text("streetAddress")
        val latitude = json.optDouble("latitude")
        val longitude = json.optDouble("longitude")
        if (street.isEmpty() || latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        fun current(key: String) = runCatching { Instant.parse(json.text(key)).isAfter(now) }.getOrDefault(false)
        return when (json.text("kind")) {
            "exact-public-resource" -> ListingAddress(street, latitude, longitude).takeIf { current("approvalExpiresAt") }
            "sourced-public-resource" -> ListingAddress(street, latitude, longitude,
                source?.retrievedAt?.takeUnless { current("sourceExpiresAt") })
            else -> null
        }
    }
}

/** A fresh read of one public resource. */
fun PublicApi.listing(uri: String, dataset: String, now: Instant = Instant.now()): Listing {
    val body = get(url("/query/directory-resource").addQueryParameter("uri", uri).addQueryParameter("dataset", dataset).build())
    return try { ListingDecoder.decode(body, uri, now) } catch (_: Exception) { throw DiscoveryFailure("INVALID_RESPONSE") }
}
