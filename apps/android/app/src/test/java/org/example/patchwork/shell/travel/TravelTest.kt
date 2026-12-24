package org.example.patchwork.shell.travel

import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.example.patchwork.shell.discovery.GeoPoint
import org.example.patchwork.shell.discovery.LocationFailure
import org.example.patchwork.shell.discovery.LocationProblem
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class TravelTest {
    private val uri = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
    private val server = MockWebServer().apply { start() }
    private fun api() = TravelApi(server.url("/api").toString())
    private fun fixture(name: String) = File(System.getProperty("patchwork.contracts"), "$name.json").readText()
    private val requests = JSONObject(fixture("travel-requests"))
    private val start = GeoPoint.coarse(41.8815, -87.6298)
    private val departAt = TripChoices(LocalDateTime.parse("2026-11-17T15:05"))
    private val arriveBy = TripChoices(LocalDateTime.parse("2026-11-18T09:30"), walkOnly = true, arriveBy = true,
        wheelchair = true)
    private fun planned() = MockResponse().setBody(fixture("travel-plan"))
    @After fun close() { server.shutdown() }

    private fun assertSent(name: String) {
        val request = server.takeRequest()
        assertEquals("/api/travel/plan", request.path)
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Cookie"))
        val expected = requests.getJSONObject(name)
        val sent = JSONObject(request.body.readUtf8())
        assertEquals(expected.keys().asSequence().toSet(), sent.keys().asSequence().toSet())
        for (key in listOf("resourceUri", "dateTime", "arriveBy", "mode", "wheelchair")) assertEquals(key, expected.get(key), sent.get(key))
        assertEquals(41.88, sent.getJSONObject("origin").getDouble("latitude"), 0.0)
        assertEquals(-87.63, sent.getJSONObject("origin").getDouble("longitude"), 0.0)
    }

    @Test fun travelJourneySendsTheChoicesInChicagoTimeAndReadsEachLeg() {
        server.enqueue(planned())
        server.enqueue(planned())
        val trips = api().plan(uri, start, departAt)
        api().plan(uri, start, arriveBy)
        assertSent("departAt")
        assertSent("arriveBy")
        assertEquals(2, trips.size)
        assertEquals(Instant.parse("2026-11-17T21:08:00Z"), trips[0].start)
        assertEquals(1500, trips[0].durationSeconds)
        assertEquals(listOf("WALK", "BUS", "WALK"), trips[0].legs.map { it.mode })
        assertEquals("22", trips[0].legs[1].route)
        assertEquals("", trips[0].legs[0].route)
    }

    @Test fun aPastTimeAndSummerTimeAreSentAsChosen() {
        for ((chosen, sent) in listOf("2000-01-01T12:00" to "2000-01-01T18:00:00Z", "2027-07-01T12:00" to "2027-07-01T17:00:00Z")) {
            server.enqueue(planned())
            api().plan(uri, start, TripChoices(LocalDateTime.parse(chosen)))
            assertEquals(sent, JSONObject(server.takeRequest().body.readUtf8()).getString("dateTime"))
        }
    }

    @Test fun theFirstTimeIsAQuarterHourAheadOnAFiveMinuteStep() {
        assertEquals(LocalDateTime.parse("2026-11-17T15:05"), defaultTripTime(Instant.parse("2026-11-17T20:47:30Z")))
        assertEquals(LocalDateTime.parse("2026-11-17T15:00"), defaultTripTime(Instant.parse("2026-11-17T20:45:59Z")))
    }

    @Test fun theCoveredAreaIsTheServersAndItsEdgesAreInside() {
        val area = requests.getJSONObject("coveredArea")
        val latitude = area.getJSONArray("latitude")
        val longitude = area.getJSONArray("longitude")
        assertEquals(latitude.getDouble(0)..latitude.getDouble(1), CoveredArea.latitude)
        assertEquals(longitude.getDouble(0)..longitude.getDouble(1), CoveredArea.longitude)
        assertTrue(CoveredArea.covers(40.5, -86.5))
        assertFalse(CoveredArea.covers(40.49, -87.0))
        assertFalse(CoveredArea.covers(41.0, -86.49))
    }

    private fun failure(response: MockResponse): String {
        server.enqueue(response)
        return try { api().plan(uri, start, departAt); fail(); "" } catch (error: TravelFailure) {
            // Nothing from the request or the answer travels with the failure.
            assertNull(error.cause)
            error.code
        }
    }

    @Test fun refusalsKeepTheServersCodeAndOtherTroubleIsNamed() {
        val refusals = JSONObject(fixture("travel-refusals"))
        for (name in refusals.keys()) {
            val refusal = refusals.getJSONObject(name)
            assertEquals(refusal.getString("code"), failure(MockResponse().setResponseCode(refusal.getInt("status"))
                .setBody("{\"error\":{\"code\":\"${refusal.getString("code")}\",\"message\":\"x\"}}")))
        }
        assertEquals("RATE_LIMITED", failure(MockResponse().setResponseCode(429).setBody("{\"error\":{\"code\":\"RATE_LIMITED\"}}")))
        assertEquals("REQUEST_FAILED", failure(MockResponse().setResponseCode(500).setBody("<html>")))
        assertEquals("INVALID_RESPONSE", failure(MockResponse().setBody("{}")))
        assertEquals("INVALID_RESPONSE", failure(MockResponse().setBody(fixture("travel-plan").replace("2026-11-17T21:08:00.000Z", "soon"))))
        val offline = api()
        server.shutdown()
        try { offline.plan(uri, start, departAt); fail() } catch (error: TravelFailure) { assertEquals("OFFLINE", error.code) }
    }

    private var located = 0
    private var origin: suspend () -> GeoPoint = { start }
    private val sent = mutableListOf<TripChoices>()
    private var answer: () -> List<Trip> = { decodeTrips(JSONObject(fixture("travel-plan"))) }
    private val model: TravelViewModel by lazy {
        TravelViewModel({ located++; origin() }, { _, _, choices -> sent += choices; answer() },
            { Instant.parse("2026-11-17T20:47:30Z") }, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
    }

    @Test fun thePhoneIsFoundOnlyWhenAskedAndTheStartingPointIsNotKept() {
        model.open(uri)
        model.choose(model.state.choices.copy(wheelchair = true))
        assertEquals(0, located)
        model.find()
        assertEquals(1, located)
        assertEquals(2, model.state.trips.size)
        assertNull(model.state.problem)
        assertFalse(model.state.toString().contains("41.8"))
        // Turning the phone opens the same listing again.
        model.open(uri)
        assertEquals(2, model.state.trips.size)
        model.choose(model.state.choices.copy(arriveBy = true))
        assertTrue(model.state.trips.isEmpty())
        model.close()
        assertEquals(TravelState(TripChoices(LocalDateTime.parse("2026-11-17T15:05"))), model.state)
        // Nothing is asked for a listing that was left.
        model.find()
        assertEquals(1, located)
    }

    @Test fun aStartOutsideTheAreaIsNotSentAndEveryProblemHasACode() {
        model.open(uri)
        origin = { GeoPoint.coarse(45.0, -93.0) }
        model.find()
        assertEquals("OUTSIDE_AREA", model.state.problem)
        assertTrue(sent.isEmpty())
        for (problem in LocationProblem.entries) {
            origin = { throw LocationFailure(problem) }
            model.find()
            assertEquals("LOCATION_${problem.name}", model.state.problem)
        }
        model.refused(LocationProblem.DENIED)
        assertEquals("LOCATION_DENIED", model.state.problem)
        origin = { start }
        answer = { emptyList() }
        model.find()
        assertEquals("NO_TRIPS", model.state.problem)
        answer = { throw TravelFailure("ROUTING_BUSY") }
        model.find()
        assertEquals("ROUTING_BUSY", model.state.problem)
        assertEquals(TripStep.IDLE, model.state.step)
    }

    @Test fun anOlderRequestNeverReplacesANewerOne() {
        model.open(uri)
        val slow = CompletableDeferred<GeoPoint>()
        origin = { slow.await() }
        model.find()
        assertEquals(TripStep.LOCATING, model.state.step)
        origin = { start }
        model.choose(model.state.choices.copy(walkOnly = true))
        model.find()
        slow.complete(start)
        assertEquals(listOf(true), sent.map { it.walkOnly })
        // The listing is left while the server is still answering.
        answer = { model.close(); decodeTrips(JSONObject(fixture("travel-plan"))) }
        model.find()
        assertTrue(model.state.trips.isEmpty())
        assertEquals(TripStep.IDLE, model.state.step)
    }
}
