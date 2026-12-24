package org.example.patchwork.shell.travel

import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.example.patchwork.shell.discovery.GeoPoint
import org.json.JSONObject

/** The zone of the covered area, and of every time the planner takes or shows, as on the web. */
val travelZone: ZoneId = ZoneId.of("America/Chicago")

/** Where the server takes a starting point (travel-service.ts). A test compares the two. */
object CoveredArea {
    val latitude = 40.5..43.0
    val longitude = -89.5..-86.5
    fun covers(latitude: Double, longitude: Double) = latitude in this.latitude && longitude in this.longitude
}

/** What the person chose. [time] is a wall-clock time in [travelZone]: when to leave, or to arrive by. */
data class TripChoices(val time: LocalDateTime, val walkOnly: Boolean = false, val arriveBy: Boolean = false,
    val wheelchair: Boolean = false)

/** The web form's first time: a quarter of an hour from [now], up to the next five minutes. */
fun defaultTripTime(now: Instant): LocalDateTime {
    val soon = LocalDateTime.ofInstant(now.plusSeconds(15 * 60), travelZone).truncatedTo(ChronoUnit.MINUTES)
    return soon.plusMinutes(((5 - soon.minute % 5) % 5).toLong())
}

/** [mode] is the router's own word for it, which may be one this app does not know. */
data class TripLeg(val mode: String, val route: String, val start: Instant, val durationSeconds: Long,
    val from: String, val to: String)

data class Trip(val start: Instant, val end: Instant, val durationSeconds: Long, val legs: List<TripLeg>)

/** Carries the server's stable code and nothing from the request or the answer. */
class TravelFailure(val code: String) : Exception(code)

/** Anonymous trip planning: no session, cookies, redirects, cache, logging or automatic retries. Blocks. */
class TravelApi(private val baseUrl: String) {
    private val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false)
        .followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).build()

    /** [origin] goes into this one request and nowhere else. */
    fun plan(resourceUri: String, origin: GeoPoint, choices: TripChoices): List<Trip> {
        val body = JSONObject().put("resourceUri", resourceUri)
            .put("origin", JSONObject().put("latitude", origin.latitude).put("longitude", origin.longitude))
            .put("dateTime", choices.time.atZone(travelZone).toInstant().toString())
            .put("arriveBy", choices.arriveBy).put("mode", if (choices.walkOnly) "walk" else "transit")
            .put("wheelchair", choices.wheelchair)
        val request = Request.Builder().url(baseUrl.trimEnd('/') + "/travel/plan").header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val (status, raw) = try {
            client.newCall(request).execute().use { response ->
                val source = response.body?.source() ?: throw TravelFailure("INVALID_RESPONSE")
                if (source.request(MAX_BODY_BYTES + 1)) throw TravelFailure("INVALID_RESPONSE")
                response.code to source.readUtf8()
            }
        } catch (_: IOException) { throw TravelFailure("OFFLINE") }
        // A parser's message can quote what it read, so none of it is kept.
        if (status !in 200..299) throw TravelFailure(runCatching { JSONObject(raw).getJSONObject("error").getString("code") }
            .getOrDefault("REQUEST_FAILED"))
        return runCatching { decodeTrips(JSONObject(raw)) }.getOrElse { throw TravelFailure("INVALID_RESPONSE") }
    }

    private companion object { const val MAX_BODY_BYTES = 512 * 1024L }
}

fun decodeTrips(body: JSONObject): List<Trip> {
    val rows = body.getJSONArray("itineraries")
    return List(rows.length()) { index ->
        val row = rows.getJSONObject(index)
        val legs = row.getJSONArray("legs")
        Trip(Instant.parse(row.getString("startTime")), Instant.parse(row.getString("endTime")),
            row.getLong("durationSeconds"), List(legs.length()) {
                val leg = legs.getJSONObject(it)
                TripLeg(leg.getString("mode"), leg.optString("route"), Instant.parse(leg.getString("startTime")),
                    leg.getLong("durationSeconds"), leg.getString("from"), leg.getString("to"))
            })
    }
}
