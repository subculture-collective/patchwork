package org.example.patchwork.shell.home

import java.net.URI
import java.time.Instant
import org.example.patchwork.shell.discovery.DiscoveryFailure
import org.example.patchwork.shell.discovery.DiscoveryKind
import org.example.patchwork.shell.discovery.DiscoveryQuery
import org.example.patchwork.shell.discovery.GeoPoint
import org.example.patchwork.shell.discovery.PublicCard
import org.example.patchwork.shell.discovery.PublicDiscoveryRepository
import org.example.patchwork.shell.discovery.defaultQuery

/** The web app's preview area while no ZIP has been chosen: downtown Chicago, not the phone's position. */
private val previewCenter = GeoPoint(41.885, -87.623)

/** As many as the web home page shows. */
private const val PLACES = 3
private const val REQUESTS = 2

const val SUPPORT_LINK = "mailto:info@subcult.tv"

/** The web app serves the policy pages on the API's own origin, as the signup form's links assume. */
fun legalUrl(apiBaseUrl: String, page: String): String = URI(apiBaseUrl).resolve("/legal/$page").toString()

/** The directory searches the home screen reads from and links to. An empty [zip] means no area. */
fun nearbyPlaces(zip: String) = DiscoveryQuery(DiscoveryKind.RESOURCES, postalCode = zip)
fun nearbyRequests(zip: String) = defaultQuery(DiscoveryKind.REQUESTS).copy(postalCode = zip)

/** [requests] is null when only they could not be read. [stale] is a cached copy, with the failure's [code]. */
data class NearbyListings(val places: List<PublicCard>, val placeTotal: Int, val requests: List<PublicCard>?,
    val fetchedAt: Instant, val stale: Boolean = false, val code: String? = null)

/** A short excerpt of what is listed around [zip], or around the preview area when it is empty. */
fun PublicDiscoveryRepository.nearby(zip: String): NearbyListings {
    val center = previewCenter.takeIf { zip.isEmpty() }
    val places = load(nearbyPlaces(zip), center)
    // As on the web, the places are still worth showing without the requests.
    val requests = try { load(nearbyRequests(zip), center) } catch (_: DiscoveryFailure) { null }
    val results = listOfNotNull(places, requests)
    return NearbyListings(places.value.cards.take(PLACES), places.value.total, requests?.value?.cards?.take(REQUESTS),
        results.minOf { it.value.fetchedAt }, results.any { it.stale }, results.firstNotNullOfOrNull { it.code })
}
