package org.example.patchwork.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.example.patchwork.shell.discovery.GeoPoint
import org.example.patchwork.shell.discovery.LocationProblem
import org.example.patchwork.shell.listing.*
import org.example.patchwork.shell.travel.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TravelJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val uri = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
    private val server = MockWebServer().apply { start() }
    // Looked up here because Android refuses it on the main thread, where the model is made.
    private val base = server.url("/api").newBuilder().host("127.0.0.1").build().toString()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun fixture(name: String) = instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() }
    private var origin = GeoPoint.coarse(41.88, -87.63)
    private var directions = 0
    private val model by lazy {
        TravelViewModel({ origin }, TravelApi(base)::plan,
            { Instant.parse("2026-11-17T20:47:30Z") })
    }
    @After fun stop() = server.shutdown()

    private fun show(fontScale: Float = 1f) {
        instrumentation.runOnMainSync { model.open(uri) }
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        TravelPanel(model.state, model::choose, model::find, { directions++ }) { current, picked ->
                            picked(current.plusDays(1))
                        }
                    }
                }
            }
        }
    }
    private fun press(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()
    private fun waitFor(tag: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun travelJourneyPlansWithTheChosenOptionsAndShowsEachLeg() {
        server.enqueue(MockResponse().setBody(fixture("travel-plan").replace("\"BUS\"", "\"HOVERCRAFT\"")))
        show()
        press("travel.mode")
        compose.onNodeWithTag("travel.mode.true").performClick()
        press("travel.arriveBy")
        press("travel.wheelchair")
        press("travel.time")
        assertEquals(0, server.requestCount)
        press("travel.plan")
        waitFor("travel.trip.0")
        val sent = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("walk", sent.getString("mode"))
        assertTrue(sent.getBoolean("arriveBy"))
        assertTrue(sent.getBoolean("wheelchair"))
        assertEquals("2026-11-18T21:05:00Z", sent.getString("dateTime"))
        compose.onNodeWithTag("travel.trip.0").performScrollTo().assertTextContains("25 min", substring = true)
        compose.onNodeWithTag("travel.trip.1").performScrollTo().assertIsDisplayed()
        // A mode the app does not know is not passed off as one it does.
        compose.onNodeWithTag("travel.leg.0.1").performScrollTo()
            .assertTextContains("Other transport 22", substring = true)
        compose.onNodeWithTag("travel.problem").assertDoesNotExist()
    }

    private fun problem(text: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("travel.problem") and hasText(text, substring = true))
                .fetchSemanticsNodes().isNotEmpty()
        }
        val before = directions
        press("travel.directions")
        compose.runOnIdle { assertEquals(before + 1, directions) }
        compose.onNodeWithTag("travel.options").assertDoesNotExist()
    }

    @Test fun everyFailureSaysSoAndStillOffersDirections() {
        show()
        compose.runOnIdle { model.refused(LocationProblem.DENIED) }
        problem("did not allow")
        compose.runOnIdle { origin = GeoPoint.coarse(45.0, -93.0) }
        press("travel.plan")
        problem("only the Chicago area")
        assertEquals(0, server.requestCount)
        compose.runOnIdle { origin = GeoPoint.coarse(41.88, -87.63) }
        server.enqueue(MockResponse().setBody("{\"itineraries\":[]}"))
        press("travel.plan")
        problem("No matching trips")
        server.enqueue(MockResponse().setResponseCode(503).setBody("{\"error\":{\"code\":\"ROUTING_UNAVAILABLE\"}}"))
        press("travel.plan")
        problem("temporarily unavailable")
        server.enqueue(MockResponse().setResponseCode(429).setBody("{\"error\":{\"code\":\"RATE_LIMITED\"}}"))
        press("travel.plan")
        problem("Too many requests")
        server.shutdown()
        press("travel.plan")
        problem("Could not reach Patchwork")
    }

    @Test fun largeTextOnANarrowPhoneKeepsEveryControlReachable() {
        show(fontScale = 2f)
        for (tag in listOf("travel.mode", "travel.arriveBy", "travel.time", "travel.wheelchair", "travel.plan")) {
            compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun aListingOffersTheTripAndAPlaceOutsideTheAreaOnlyDirections() {
        val body = JSONObject(fixture("listing-detail"))
        body.getJSONArray("results").getJSONObject(0).getJSONObject("exactPublicAddress").put("latitude", 45.0)
        var shown by mutableStateOf(body)
        val actions = mutableListOf<ListingAction>()
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val listing = ListingDecoder.decode(shown, uri, Instant.parse("2026-11-16T12:00:00Z"))
                    ListingPanel(ListingState(ListingTarget(uri, "all"), listing), "https://web.example.test", {},
                        { actions.add(it) }, {})
                }
            }
        }
        compose.onNodeWithTag("travel.problem").performScrollTo().assertTextContains("Chicago", substring = true)
        compose.onNodeWithTag("travel.plan").assertDoesNotExist()
        press("travel.directions")
        compose.runOnIdle { assertEquals(listOf(ListingAction.Open("geo:45.0,-87.0?q=45.0,-87.0")), actions) }
        compose.runOnIdle { shown = JSONObject(fixture("listing-detail")) }
        compose.onNodeWithTag("travel.plan").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { shown = JSONObject(fixture("listing-detail-no-address")) }
        compose.onNodeWithTag("travel.plan").assertDoesNotExist()
        compose.onNodeWithTag("travel.directions").assertDoesNotExist()
    }
}
