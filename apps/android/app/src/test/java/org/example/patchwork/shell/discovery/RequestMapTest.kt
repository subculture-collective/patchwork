package org.example.patchwork.shell.discovery

import java.io.File
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RequestMapTest {
    @get:Rule val temporary = TemporaryFolder()
    private val server = MockWebServer().apply { start() }
    private fun fixture(name: String) = File(System.getProperty("patchwork.contracts"), "$name.json").readText()
    private val geography by lazy {
        fun file(name: String) = JSONObject(File(System.getProperty("patchwork.geography"), name).readText())
        PublicGeography(file("postal-index.json"), file("county-index.json"), file("geography-names.json"))
    }
    private val bounds by lazy { MapPlaces.bounds(JSONObject(File(System.getProperty("patchwork.map"), "state-bounds.json").readText())) }
    private val places by lazy { MapPlaces(geography, bounds) }
    private val counts by lazy { MapCounts.decode(JSONObject(fixture("request-map"))) }
    private fun repository() = PublicDiscoveryRepository(server.url("/api").toString(), geography, PublicDiscoveryCache(temporary.newFolder()))
    @After fun close() { server.shutdown() }

    private fun MapAreas.counted(level: MapLevel) = byLevel.getValue(level).associate { it.id to it.count }

    @Test fun `counts add up from ZIPs and counties to states`() {
        val areas = places.areas(counts)
        assertEquals(mapOf("17" to 17, "55" to 5, "15" to 2), areas.counted(MapLevel.STATES))
        assertEquals(mapOf("17031" to 16, "17097" to 1, "55079" to 5, "15003" to 2), areas.counted(MapLevel.COUNTIES))
        assertEquals(mapOf("60608" to 4, "60622" to 2, "60647" to 7, "53202" to 5, "96813" to 2), areas.counted(MapLevel.ZIPS))
        assertEquals(4, areas.countyOnly)
        assertEquals(26 to 24, areas.total to areas.located)
        assertEquals("Illinois", areas.byLevel.getValue(MapLevel.STATES).first().label)
        assertEquals("60647, Cook County, Illinois", areas.byLevel.getValue(MapLevel.ZIPS).first().label)
    }

    @Test fun `every area stands at its published reference point`() {
        // The cells' own points are rounded; none of them is drawn.
        places.areas(counts).byLevel.getValue(MapLevel.ZIPS).forEach { area ->
            val published = geography.selected(area.id, "")!!
            assertEquals(published.latitude, area.latitude, 0.0)
            assertEquals(published.longitude, area.longitude, 0.0)
        }
    }

    @Test fun `unknown places are left out and malformed counts are refused`() {
        fun decode(change: JSONObject.() -> Unit) = MapCounts.decode(JSONObject(fixture("request-map")).apply { getJSONObject("aggregates").change() })
        val unknown = decode { getJSONArray("cells").getJSONObject(0).put("postalCode", "00000").put("future", true) }
        assertFalse("15" in places.areas(unknown).counted(MapLevel.STATES))
        assertThrows(Exception::class.java) { decode { put("locatedRequestCount", 27) } }
        assertThrows(Exception::class.java) { decode { getJSONArray("cells").getJSONObject(0).put("count", -1) } }
        assertThrows(Exception::class.java) { decode { remove("cells") } }
    }

    @Test fun `the counts use the list's filters and never a point that may be a person's`() {
        server.enqueue(MockResponse().setBody(fixture("request-map")))
        val query = DiscoveryQuery(DiscoveryKind.OFFERS, search = "rice", postalCode = "60608", category = "food", page = 3,
            status = "open", urgency = 3, maxAgeHours = 24)
        assertEquals(counts, repository().mapCounts(query))
        val url = server.takeRequest().requestUrl!!
        assertEquals("/api/query/map", url.encodedPath)
        assertEquals(mapOf("searchText" to "rice", "page" to "1", "pageSize" to "1", "dataset" to "all", "status" to "open",
            "postType" to "offer", "postalCode" to "60608", "minimumUrgency" to "medium", "freshnessHours" to "24", "category" to "food"),
            url.queryParameterNames.associateWith { url.queryParameter(it) })

        server.enqueue(MockResponse().setBody(fixture("request-map")))
        repository().mapCounts(DiscoveryQuery(savedCenter = SavedCenter(11.11, -22.22), radiusKm = 10))
        assertFalse(server.takeRequest().path!!.contains(Regex("latitude|longitude|11.11|22.22")))
    }

    @Test fun `the counts may be larger than other public answers`() {
        val cells = (1..12_000).joinToString(",") { """{"latitude":41.845,"longitude":-87.675,"count":1,"radiusKm":2,"postalCode":"60608","countyId":null}""" }
        server.enqueue(MockResponse().setBody("""{"aggregates":{"requestCount":12000,"locatedRequestCount":12000,"truncated":false,"cells":[$cells]}}"""))
        assertEquals(mapOf("60608" to 12_000), places.areas(repository().mapCounts(DiscoveryQuery())).counted(MapLevel.ZIPS))
    }

    @Test fun `levels start one zoom lower than on the web`() {
        assertEquals(listOf(MapLevel.STATES, MapLevel.STATES, MapLevel.COUNTIES, MapLevel.COUNTIES, MapLevel.ZIPS),
            listOf(0.0, 5.99, 6.0, 8.99, 9.0).map(MapLevel::at))
    }

    @Test fun `only states on screen need boundary files`() {
        assertEquals(56, bounds.size)
        assertEquals(setOf("17", "18", "26", "55"), places.visibleStates(MapBox(-88.5, 41.5, -87.0, 42.6)))
        // Alaska reaches over the date line, whichever way the map counts its degrees.
        assertEquals(setOf("02"), places.visibleStates(MapBox(172.0, 52.0, 174.0, 53.0)))
        assertEquals(setOf("02"), places.visibleStates(MapBox(-188.0, 52.0, -186.0, 53.0)))
        assertEquals(emptySet<String>(), places.visibleStates(MapBox(-40.0, 30.0, -39.0, 31.0)))
    }

    @Test fun `every state has a point inside its own bounds`() {
        bounds.forEach { (id, box) ->
            val state = places.state(id)!!
            assertTrue(state.label, box.meets(MapBox(state.longitude, state.latitude, state.longitude, state.latitude)))
        }
    }

    @Test fun `the list offers what is inside the open area, or on screen`() {
        val areas = places.areas(counts)
        fun ids(level: MapLevel, focus: MapArea?, view: MapBox?) = areas.listed(level, focus, view).map { it.id }.toSet()
        assertEquals(setOf("17", "55", "15"), ids(MapLevel.STATES, null, MapBox(-88.0, 41.0, -87.0, 42.0)))
        assertEquals(setOf("17031", "17097"), ids(MapLevel.COUNTIES, places.state("17"), null))
        assertEquals(setOf("60608", "60622", "60647"), ids(MapLevel.ZIPS, places.county("17031"), MapBox(0.0, 0.0, 1.0, 1.0)))
        assertEquals(setOf("53202"), ids(MapLevel.ZIPS, null, MapBox(-88.2, 42.9, -87.8, 43.2)))
        // With no map there is no screen to compare with, so everything is offered.
        assertEquals(5, ids(MapLevel.ZIPS, null, null).size)
    }

    private fun files(archive: Any?, boundaries: Any? = "/geography/census2020"): MapFiles {
        server.enqueue(MockResponse().setBody(JSONObject().put("archive", archive).put("boundaries", boundaries).toString()))
        return MapFiles.load(server.url("/").toString())
    }

    @Test fun `map files are read from the web app's own site`() {
        server.enqueue(MockResponse().setBody(fixture("map-files")))
        val files = MapFiles.load(server.url("/").toString())
        assertEquals("/map-files.json", server.takeRequest().path)
        assertEquals(server.url(JSONObject(fixture("map-files")).getString("archive")), files.archive)
        assertEquals(server.url("/geography/census2020/17-zip.json"), files.boundary("17-zip"))
    }

    @Test fun `map files on another site are refused`() {
        listOf("//tiles.example/us.pmtiles", "https://tiles.example/us.pmtiles", "/\\tiles.example/us.pmtiles", "\\\\tiles.example/a",
            "tiles/us.pmtiles", "/", "", "/tiles/../us.pmtiles", "/tiles//us.pmtiles", "/tiles/us.pmtiles?x=1", "/tiles/us.pmtiles#x",
            "/%2F/tiles.example", " /tiles/us.pmtiles", "/tiles/us.pmtiles\n", "/@tiles.example/us", JSONObject.NULL, 7).forEach { path ->
            assertThrows("$path", DiscoveryFailure::class.java) { files(path) }
            assertThrows("$path", DiscoveryFailure::class.java) { files("/tiles/us.pmtiles", path) }
        }
    }

    @Test fun `a redirected, missing or broken map file is refused`() {
        listOf(MockResponse().setResponseCode(302).setHeader("Location", server.url("/other.json")),
            MockResponse().setResponseCode(404), MockResponse().setBody("<html>"), MockResponse().setBody("{}")).forEach {
            server.enqueue(it)
            assertThrows(DiscoveryFailure::class.java) { MapFiles.load(server.url("/").toString()) }
        }
        assertEquals(4, server.requestCount)
    }

    private val results = mutableListOf<Pair<HttpUrl, Boolean>>()
    private fun map(url: HttpUrl, files: MapFiles) = mapClient(files) { file, read -> results += file to read }
        .newCall(Request.Builder().url(url).header("User-Agent", "Fictional phone").header("Range", "bytes=0-9").build()).execute()

    @Test fun `the map reads its own files only and says nothing about the phone`() {
        val files = MapFiles(server.url("/tiles/us.pmtiles"), server.url("/geography/census2020"))
        server.enqueue(MockResponse().setResponseCode(206).setBody("PMTiles").setHeader("Set-Cookie", "a=b"))
        server.enqueue(MockResponse().setBody("{}"))
        map(files.archive, files).use { assertEquals("PMTiles", it.body!!.string()) }
        map(files.boundary("states"), files).use { assertEquals(200, it.code) }
        assertEquals(listOf(files.archive to true, files.boundary("states") to true), results)
        server.takeRequest().let { assertFalse(it.getHeader("User-Agent")!!.contains("phone")); assertEquals("bytes=0-9", it.getHeader("Range")) }
        assertNull(server.takeRequest().getHeader("Cookie"))
        map(server.url("/private"), files).use { assertEquals(404, it.code) }
        map(server.url("/geography/census2020/a/b.json"), files).use { assertEquals(404, it.code) }
        assertEquals(2, server.requestCount)
    }

    @Test fun `a server without ranges cannot send the whole archive`() {
        val files = MapFiles(server.url("/tiles/us.pmtiles"), server.url("/geography/census2020"))
        server.enqueue(MockResponse().setBody("the whole country"))
        map(files.archive, files).use { assertEquals("", it.body!!.string()); assertFalse(it.isSuccessful) }
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere")))
        map(files.boundary("states"), files).use { assertEquals(302, it.code) }
        assertEquals(listOf(files.archive to false, files.boundary("states") to false), results)
        assertEquals(2, server.requestCount)
    }
}
