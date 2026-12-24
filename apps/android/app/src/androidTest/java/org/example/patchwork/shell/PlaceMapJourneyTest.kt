package org.example.patchwork.shell

import android.app.Application
import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.example.patchwork.shell.discovery.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The map of places against a local site, with the archive of [MapJourneyTest] and invented places. */
class PlaceMapJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as Application
    private fun asset(name: String) = instrumentation.context.assets.open(name).use { it.readBytes() }
    private val archive = asset("map-test/chicago.pmtiles")
    private val approved = String(asset("resource-map.json"))
    private val listing = String(asset("listing-detail.json"))
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    /** The answer of `/query/resource-map`, or nothing for a server that fails. */
    @Volatile private var places: String? = approved
    @Volatile private var archiveWorks = true
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = answer(request) }
        start()
    }
    // Looked up here because the main thread may not use the network.
    private val site = server.url("/").newBuilder().host("127.0.0.1").build().toString()
    private val model = PlaceMapViewModel(application, "${site}api", site)
    private var list by mutableStateOf(DiscoveryState(DiscoveryQuery(DiscoveryKind.RESOURCES, postalCode = "60608", radiusKm = 100), page()))
    private var opened: String? = null

    @After fun close() { server.shutdown() }

    private fun page() = DiscoveryResult(PublicPage(emptyList(), 1, 0, false, Instant.parse("2026-11-16T12:00:00Z")), false)

    private fun answer(request: RecordedRequest): MockResponse {
        requests += request
        val url = request.requestUrl!!
        return when (url.encodedPath) {
            "/map-files.json" -> MockResponse().setBody("""{"archive":"$ARCHIVE","boundaries":"/geography/census2020"}""")
            "/api/query/resource-map" -> places?.let { MockResponse().setBody(it) } ?: MockResponse().setResponseCode(503)
            "/api/query/directory-resource" -> url.queryParameter("uri")!!.let { uri ->
                // The library was taken down after the map was read.
                if (uri == LIBRARY) MockResponse().setResponseCode(404).setBody("""{"error":{"code":"NOT_FOUND","message":"Not found."}}""")
                else MockResponse().setBody(listing.replace(KITCHEN, uri))
            }
            ARCHIVE -> if (archiveWorks) ranged(request.getHeader("Range")!!) else MockResponse().setResponseCode(503)
            else -> MockResponse().setResponseCode(404)
        }
    }

    private fun ranged(range: String): MockResponse {
        val (from, to) = Regex("bytes=(\\d+)-(\\d+)").matchEntire(range)!!.destructured
        val last = min(to.toInt(), archive.size - 1)
        return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $from-$last/${archive.size}")
            .setBody(Buffer().write(archive, from.toInt(), last - from.toInt() + 1))
    }

    private fun show(language: String = "en") {
        compose.setContent {
            val base = LocalContext.current
            val configuration = Configuration(base.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(language))
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
            }
            CompositionLocalProvider(LocalContext provides base.createConfigurationContext(configuration),
                LocalConfiguration provides configuration, LocalActivityResultRegistryOwner provides compose.activity) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        val load = { query: DiscoveryQuery -> list = DiscoveryState(query, page()) }
                        DiscoveryPanel(list, load, {}, {}, {},
                            map = { showList -> PlacesOnMap(list, load, showList, { opened = it }, model, 60_000) })
                    }
                }
            }
        }
        press("discovery.map")
    }

    private fun press(tag: String) { compose.onNodeWithTag(tag).performScrollTo().performClick() }
    private fun waitFor(what: String, condition: () -> Boolean) = try { compose.waitUntil(60_000) { condition() } } catch (failure: Throwable) {
        throw AssertionError("$what; state=${model.state}; places=${model.places}; asked=${requests.map { it.path }}", failure)
    }
    private fun waitForTag(tag: String) = waitFor(tag) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun waitForMap() = waitFor("a drawn map") { model.state.drawn && model.state.move == null && model.state.camera != null }
    /** Leaves the map and comes back, which reads the places again. */
    private fun comeBack() { press("discovery.list"); press("discovery.map") }

    /** Where the kitchen's address is inside the map's own element, from the camera the map reports. */
    private fun kitchen(): Offset {
        val camera = model.state.camera!!
        fun y(degrees: Double) = ln(tan(PI / 4 + Math.toRadians(degrees) / 2)) / (2 * PI)
        val world = 512 * 2.0.pow(camera.zoom) * compose.density.density
        val size = compose.onNodeWithTag("map.view").fetchSemanticsNode().size
        return Offset((size.width / 2 + (-87.0 - camera.longitude) / 360 * world).toFloat(),
            (size.height / 2 - (y(41.5) - y(camera.latitude)) * world).toFloat())
    }

    /** Waits until the circle's color is at the kitchen's address, or no longer is. */
    private fun waitForCircle(drawn: Boolean) {
        compose.onNodeWithTag("map.view").performScrollTo()
        val until = System.currentTimeMillis() + 30_000
        var seen: Int
        do {
            Thread.sleep(500)
            val at = kitchen()
            val bitmap = compose.onNodeWithTag("map.view").captureToImage().asAndroidBitmap()
            seen = 0
            for (x in at.x.toInt() - 4..at.x.toInt() + 4) for (y in at.y.toInt() - 4..at.y.toInt() + 4) {
                val pixel = bitmap.getPixel(x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1))
                if (listOf(16, 8, 0).all { abs((pixel shr it and 255) - (0x12664f shr it and 255)) <= 24 }) seen++
            }
        } while ((seen > 40) != drawn && System.currentTimeMillis() < until)
        assertEquals("$seen of 81 pixels have the circle's color", drawn, seen > 40)
    }

    @Test fun anApprovedAddressIsOnTheMapUntilItsApprovalEnds() {
        show()
        waitForMap()
        waitForTag("places.at.$KITCHEN")
        compose.onNodeWithTag("places.mapped").assertTextEquals("6 places in this view.")
        // The ZIP's surroundings were asked for, and never the whole country before the map had moved there.
        assertTrue(requests.filter { it.requestUrl!!.encodedPath == "/api/query/resource-map" }
            .all { it.requestUrl!!.queryParameter("west")!!.toDouble() > -95 })
        compose.onNodeWithTag("places.others").assertTextContains("2 more matches", substring = true)
        waitForCircle(drawn = true)
        val at = kitchen()
        compose.onNodeWithTag("map.view").performTouchInput { click(at) }
        waitFor("the listing under the finger") { opened == KITCHEN }

        places = JSONObject(approved).apply { put("mapped", 5); getJSONArray("cells").remove(0) }.toString()
        comeBack()
        waitForMap()
        waitFor("five places") { model.places.found?.mapped == 5 }
        compose.onNodeWithTag("places.at.$KITCHEN").assertDoesNotExist()
        compose.onNodeWithTag("places.others").assertTextContains("3 more matches", substring = true)
        waitForCircle(drawn = false)
    }

    @Test fun placesAtOneAddressOpenAsAListAndTheAreaCanBeSearched() {
        show()
        waitForMap()
        val shared = "places.at.-88.4,42.4,-88.4,42.4"
        waitForTag(shared)
        press(shared)
        waitFor("the library to go and the clinic to load") { model.places.address?.places?.singleOrNull()?.listing != null }
        compose.onNodeWithTag("places.address").assertTextEquals("2 places at this address")
        compose.onNodeWithTag("places.member.$LIBRARY").assertDoesNotExist()
        compose.onNodeWithTag("places.member.$CLINIC")
            .assert(hasText("Source: Fictional source", substring = true)).assert(hasText("The provider confirmed", substring = true))
        press("places.member.$CLINIC")
        compose.runOnIdle { assertEquals(CLINIC, opened) }

        press("places.address.close")
        press("places.search")
        compose.onNodeWithTag("discovery.list").assertIsSelected()
        compose.runOnIdle {
            assertEquals("", list.query.postalCode)
            assertTrue(list.query.savedCenter!!.fromMap)
        }
    }

    @Test fun aFailedReadLeavesNoOldPinsAndCanBeTriedAgain() {
        show()
        waitForMap()
        waitForTag("places.at.$KITCHEN")
        places = null
        comeBack()
        waitForTag("places.failed")
        compose.onNodeWithTag("places.at.$KITCHEN").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<MapPin>(), model.pins().pins) }
        places = approved
        press("map.retry")
        waitForTag("places.at.$KITCHEN")
        compose.onNodeWithTag("places.failed").assertDoesNotExist()
    }

    @Test fun withoutTilesTheSpanishListWorksAndThePositionStaysOnThePhone() {
        archiveWorks = false
        list = DiscoveryState(DiscoveryQuery(DiscoveryKind.RESOURCES), page(), position = GeoPoint(11.11, -22.22))
        show("es")
        waitForTag("map.unavailable")
        waitForTag("places.at.$KITCHEN")
        compose.onNodeWithTag("map.notNearby").assertExists()
        compose.onNodeWithTag("places.mapped").assertTextEquals("6 lugares en esta vista.")
        compose.onNodeWithTag("places.search").assertTextEquals("Buscar en esta zona").assertIsNotEnabled()
        press("places.at.$KITCHEN")
        compose.runOnIdle { assertEquals(KITCHEN, opened) }
        assertTrue(requests.none { it.path!!.contains(Regex("latitude|longitude|11\\.11|22\\.22")) })
    }

    private companion object {
        const val ARCHIVE = "/tiles/chicago.pmtiles"
        const val CATALOG = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource"
        const val KITCHEN = "$CATALOG/fictional-community-kitchen"
        const val CLINIC = "$CATALOG/fictional-clinic"
        const val LIBRARY = "$CATALOG/fictional-library"
    }
}
