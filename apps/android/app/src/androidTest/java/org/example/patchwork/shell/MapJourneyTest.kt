package org.example.patchwork.shell

import android.app.Application
import android.content.res.Configuration
import android.os.LocaleList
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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.example.patchwork.shell.about.Licenses
import org.example.patchwork.shell.discovery.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * The map against a local site: a small archive around Chicago that is served in ranges, and invented
 * rectangles as boundaries. Map text needs an emulator that draws it; see `native-android.yml`.
 */
class MapJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as Application
    private val archive = instrumentation.context.assets.open("map-test/chicago.pmtiles").use { it.readBytes() }
    private val counts = instrumentation.context.assets.open("request-map.json").bufferedReader().use { it.readText() }
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    /** Answers a test gives in place of the site's own, by path. */
    @Volatile private var answers = mapOf<String, () -> MockResponse>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = answer(request) }
        start()
    }
    // Looked up here because the main thread may not use the network.
    private val site = server.url("/").newBuilder().host("127.0.0.1").build().toString()
    private val model = RequestMapViewModel(application, "${site}api", site)
    private var list by mutableStateOf(DiscoveryState(DiscoveryQuery(category = "food"), page()))

    @After fun close() { server.shutdown() }

    private fun page() = DiscoveryResult(PublicPage(emptyList(), 1, 0, false, Instant.parse("2026-11-16T12:00:00Z")), false)

    private fun answer(request: RecordedRequest): MockResponse {
        requests += request
        val path = request.requestUrl!!.encodedPath
        answers[path]?.let { return it() }
        return when (path) {
            "/map-files.json" -> MockResponse().setBody("""{"archive":"$ARCHIVE","boundaries":"/geography/census2020"}""")
            "/api/query/map" -> MockResponse().setBody(counts)
            "/geography/census2020/states.json" -> area("17", "Illinois", -91.5, 37.0, -87.5, 42.5)
            "/geography/census2020/17-county.json" -> area("17031", "Cook", -88.26, 41.47, -87.52, 42.15)
            "/geography/census2020/17-zip.json" -> area("60647", "60647", -87.74, 41.9, -87.67, 41.94)
            ARCHIVE -> ranged(request.getHeader("Range"))
            else -> if (path.startsWith("/geography/")) MockResponse().setBody("""{"type":"FeatureCollection","features":[]}""")
                else MockResponse().setResponseCode(404)
        }
    }

    private fun ranged(range: String?): MockResponse {
        val (from, to) = Regex("bytes=(\\d+)-(\\d+)").matchEntire(range.orEmpty())?.destructured
            ?: return MockResponse().setBody(Buffer().write(archive))
        val last = min(to.toInt(), archive.size - 1)
        return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $from-$last/${archive.size}")
            .setBody(Buffer().write(archive, from.toInt(), last - from.toInt() + 1))
    }

    private fun area(id: String, name: String, west: Double, south: Double, east: Double, north: Double): MockResponse {
        val ring = listOf(west to south, east to south, east to north, west to north, west to south)
            .fold(JSONArray()) { all, (x, y) -> all.put(JSONArray(listOf(x, y))) }
        val feature = JSONObject().put("type", "Feature").put("properties", JSONObject().put("id", id).put("name", name))
            .put("geometry", JSONObject().put("type", "Polygon").put("coordinates", JSONArray().put(ring)))
        return MockResponse().setBody(JSONObject().put("type", "FeatureCollection").put("features", JSONArray().put(feature)).toString())
    }

    private fun show(language: String = "en", dark: Boolean = false, limitMillis: Long = 60_000) {
        compose.setContent {
            val base = LocalContext.current
            val configuration = Configuration(base.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(language))
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            }
            CompositionLocalProvider(LocalContext provides base.createConfigurationContext(configuration),
                LocalConfiguration provides configuration, LocalActivityResultRegistryOwner provides compose.activity) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        DiscoveryPanel(list, { list = DiscoveryState(it, page()) }, {}, {}, {},
                            map = { showList -> RequestMap(list, { list = DiscoveryState(it, page()) }, showList, model, limitMillis) })
                    }
                }
            }
        }
        press("discovery.map")
    }

    private fun press(tag: String) { compose.onNodeWithTag(tag).performScrollTo().performClick() }
    private fun waitFor(what: String, condition: () -> Boolean) = try { compose.waitUntil(60_000) { condition() } } catch (failure: Throwable) {
        throw AssertionError("$what; state=${model.state.copy(areas = null)}; asked=${requests.map { it.path }}", failure)
    }
    private fun waitForTag(tag: String) = waitFor(tag) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun waitForMap() = waitFor("a drawn map with counts") {
        model.state.drawn && model.state.areas != null && model.state.move == null && model.state.view != null
    }
    private fun boundaries() = requests.map { it.path!! }.filter { it.startsWith("/geography/") }.toSet()
    private fun mapQueries() = requests.filter { it.path!!.startsWith("/api/query/map") }

    /** Where a published point is inside the map's own element, from the camera the map reports. */
    private fun place(latitude: Double, longitude: Double): Offset {
        val camera = model.state.camera!!
        fun y(degrees: Double) = ln(tan(PI / 4 + Math.toRadians(degrees) / 2)) / (2 * PI)
        val world = 512 * 2.0.pow(camera.zoom) * compose.density.density
        val size = compose.onNodeWithTag("map.view").fetchSemanticsNode().size
        return Offset((size.width / 2 + (longitude - camera.longitude) / 360 * world).toFloat(),
            (size.height / 2 - (y(latitude) - y(camera.latitude)) * world).toFloat())
    }

    /** Pixels close to [color] within 14 dp of [at]. */
    private fun pixels(at: Offset, color: Int): Int {
        val bitmap = compose.onNodeWithTag("map.view").captureToImage().asAndroidBitmap()
        val reach = (14 * compose.density.density).toInt()
        var found = 0
        for (x in max(0, at.x.toInt() - reach)..min(bitmap.width - 1, at.x.toInt() + reach))
            for (y in max(0, at.y.toInt() - reach)..min(bitmap.height - 1, at.y.toInt() + reach)) {
                val pixel = bitmap.getPixel(x, y)
                if (listOf(16, 8, 0).all { abs((pixel shr it and 255) - (color shr it and 255)) <= 24 }) found++
            }
        return found
    }

    private fun assertCountDrawn(area: MapArea, text: Int, halo: Int) {
        compose.onNodeWithTag("map.view").performScrollTo()
        val until = System.currentTimeMillis() + 30_000
        var seen: Pair<Int, Int>
        do {
            Thread.sleep(500)
            val at = place(area.latitude, area.longitude)
            seen = pixels(at, text) to pixels(at, halo)
        } while ((seen.first < 25 || seen.second < 25) && System.currentTimeMillis() < until)
        assertTrue("the number of ${area.label} is not drawn: $seen", seen.first >= 25 && seen.second >= 25)
    }

    @Test fun statesOpenCountiesThenZipsAndAZipFiltersTheList() {
        show()
        waitForMap()
        compose.onNodeWithTag("map.level.states").assertIsSelected()
        compose.onNodeWithTag("map.view").assert(SemanticsMatcher("describes the states on screen") { node ->
            node.config[SemanticsProperties.ContentDescription].any { "States" in it && "Illinois: 17 requests" in it }
        })
        compose.onNodeWithTag("map.credit").performScrollTo().assertIsDisplayed().assertHasClickAction()
            .assertTextContains("OpenStreetMap", substring = true)
        assertCountDrawn(model.area(MapLevel.STATES, "17")!!, 0x172019, 0xfffdf7)
        // Nothing smaller than the states is read before someone looks closer.
        assertEquals(setOf("/geography/census2020/states.json"), boundaries())

        press("map.area.17")
        waitFor("Illinois's counties") { model.state.level == MapLevel.COUNTIES && model.state.move == null }
        compose.onNodeWithTag("map.heading").assertTextEquals("Counties in Illinois")
        compose.onNodeWithTag("map.area.17031").assertTextEquals("Cook County, Illinois: 16 requests")
        compose.onNodeWithTag("map.area.55079").assertDoesNotExist()
        waitFor("Illinois's county file") { "/geography/census2020/17-county.json" in boundaries() }

        press("map.area.17031")
        waitFor("Cook County's ZIP areas") { model.state.level == MapLevel.ZIPS && model.state.move == null }
        waitFor("Illinois's ZIP file") { "/geography/census2020/17-zip.json" in boundaries() }
        assertFalse("/geography/census2020/06-county.json" in boundaries())
        compose.onNodeWithTag("map.countyOnly").assertExists()
        press("map.area.60647")
        compose.onNodeWithTag("discovery.list").assertIsSelected()
        compose.runOnIdle { assertEquals(DiscoveryQuery(category = "food", postalCode = "60647"), list.query) }
        // The map saw the list's filters and no position.
        assertTrue(mapQueries().all { it.requestUrl!!.queryParameter("category") == "food" })
        assertTrue(mapQueries().none { "latitude" in it.path!! || "longitude" in it.path!! })
    }

    @Test fun aTapOnTheMapOpensTheAreaUnderIt() {
        show()
        waitForMap()
        val illinois = model.area(MapLevel.STATES, "17")!!
        assertCountDrawn(illinois, 0x172019, 0xfffdf7)
        val at = place(illinois.latitude, illinois.longitude)
        compose.onNodeWithTag("map.view").performTouchInput { click(at) }
        waitFor("a tap on Illinois") { model.state.level == MapLevel.COUNTIES && model.state.focus?.id == "17" }
    }

    @Test fun theOpenAreaAndTheFiltersStayWhileTheListIsShown() {
        show()
        waitForMap()
        press("map.area.17")
        waitFor("Illinois's counties") { model.state.level == MapLevel.COUNTIES && model.state.move == null }
        val camera = model.state.camera
        press("discovery.list")
        compose.onNodeWithTag("map.view").assertDoesNotExist()
        compose.onNodeWithTag("discovery.empty").assertExists()
        press("discovery.map")
        waitForMap()
        compose.onNodeWithTag("map.heading").assertTextEquals("Counties in Illinois")
        assertEquals(camera!!.zoom, model.state.camera!!.zoom, 0.01)
        assertEquals(camera.longitude, model.state.camera!!.longitude, 0.01)
        assertEquals("food", list.query.category)
        assertEquals("the same query is counted once", 1, mapQueries().size)
    }

    @Test fun darkSpanishMapDrawsItsNumbers() {
        show("es", dark = true)
        waitForMap()
        compose.onNodeWithTag("map.level.states").assertTextEquals("Estados")
        assertCountDrawn(model.area(MapLevel.STATES, "17")!!, 0xe8efe9, 0x101512)
    }

    @Test fun aServerWithoutRangesLeavesTheAreasAndTheList() {
        answers = mapOf(ARCHIVE to { MockResponse().setBody(Buffer().write(archive)) })
        show()
        assertListStillWorks()
    }

    @Test fun anArchiveThatNeverAnswersEndsAtTheTimeLimit() {
        answers = mapOf(ARCHIVE to { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) })
        show(limitMillis = 3_000)
        assertListStillWorks()
    }

    @Test fun mapFilesOnAnotherSiteAreRefusedAndTryAgainRecovers() {
        answers = mapOf("/map-files.json" to { MockResponse().setBody("""{"archive":"//tiles.example/us.pmtiles","boundaries":"/geography"}""") })
        show()
        waitForTag("map.unavailable")
        assertTrue(requests.none { it.path!!.startsWith("/geography") || it.path == ARCHIVE })
        answers = emptyMap()
        press("map.retry")
        waitForMap()
        compose.onNodeWithTag("map.unavailable").assertDoesNotExist()
    }

    private fun assertListStillWorks() {
        waitForTag("map.unavailable")
        compose.onNodeWithTag("map.view").assertDoesNotExist()
        waitForTag("map.area.17")
        press("map.area.17"); press("map.area.17031"); press("map.area.60608")
        compose.runOnIdle { assertEquals("60608", list.query.postalCode) }
        compose.onNodeWithTag("discovery.list").assertIsSelected()
    }

    @Test fun missingBoundariesAndCountsAreSaidAndCanBeTriedAgain() {
        answers = mapOf("/geography/census2020/states.json" to { MockResponse().setResponseCode(404) },
            "/api/query/map" to { MockResponse().setResponseCode(503) })
        show()
        waitForTag("map.boundariesFailed")
        waitForTag("map.countsFailed")
        waitFor("the base map") { model.state.drawn }
        answers = emptyMap()
        press("map.retry")
        waitForMap()
        compose.onNodeWithTag("map.boundariesFailed").assertDoesNotExist()
        compose.onNodeWithTag("map.countsFailed").assertDoesNotExist()
        compose.onNodeWithTag("map.area.17").assertExists()
    }

    @Test fun licensesCanBeRead() {
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { Licenses() } } }
        press("about.licenses")
        listOf("maplibre-native", "maplibre-java", "maplibre-gestures", "protomaps-basemaps", "noto-sans", "webrtc", "apache-2.0").forEach { file ->
            press("license.$file")
            waitForTag("license.text")
            press("license.$file")
        }
    }

    private companion object { const val ARCHIVE = "/tiles/chicago.pmtiles" }
}
