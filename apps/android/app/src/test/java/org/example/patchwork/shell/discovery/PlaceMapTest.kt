package org.example.patchwork.shell.discovery

import java.io.File
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaceMapTest {
    @get:Rule val temporary = TemporaryFolder()
    private val server = MockWebServer().apply { start() }
    private val fixture = File(System.getProperty("patchwork.contracts"), "resource-map.json").readText()
    private val geography by lazy {
        fun file(name: String) = JSONObject(File(System.getProperty("patchwork.geography"), name).readText())
        PublicGeography(file("postal-index.json"), file("county-index.json"), file("geography-names.json"))
    }
    private val view = MapBox(-89.0, 41.0, -86.0, 43.0)
    private val query = DiscoveryQuery(DiscoveryKind.RESOURCES)
    @After fun close() { server.shutdown() }

    private fun asked(query: DiscoveryQuery): Map<String, String?> {
        server.enqueue(MockResponse().setBody(fixture))
        val cache = temporary.newFolder()
        PublicDiscoveryRepository(server.url("/api").toString(), geography, PublicDiscoveryCache(cache)).placeMap(query, view)
        assertEquals("an answer with addresses is not stored", 0, cache.walk().count { it.isFile })
        val url = server.takeRequest().requestUrl!!
        assertEquals("/api/query/resource-map", url.encodedPath)
        return url.queryParameterNames.associateWith { url.queryParameter(it) }
    }

    @Test fun `an answer has places, shared addresses and groups of addresses`() {
        val map = PlaceMap.decode(JSONObject(fixture))
        assertEquals(8 to 6, map.total to map.mapped)
        assertEquals(listOf(3, 2, 1), map.cells.map { it.count })
        assertEquals(emptyList<PlaceName>(), map.cells[0].members)
        assertEquals(listOf("Fictional Clinic", "Fictional Library"), map.cells[1].members.map { it.name })
        assertEquals(map.cells[2].members.single().uri, map.cells[2].id)
        assertEquals(3, map.cells.map { it.id }.toSet().size)
    }

    @Test fun `a malformed answer is refused and an addition is not`() {
        fun decode(change: JSONObject.() -> Unit) = PlaceMap.decode(JSONObject(fixture).apply { getJSONArray("cells").getJSONObject(0).change() })
        assertEquals(3, decode { put("future", true) }.cells.size)
        listOf<JSONObject.() -> Unit>({ put("latitude", 91) }, { put("longitude", -181) }, { put("count", 0) }, { remove("members") },
            { getJSONArray("members").remove(0) }, { remove("west") }).forEach { assertThrows(Exception::class.java) { decode(it) } }
    }

    @Test fun `the map asks with the list's filters and area`() {
        val params = asked(query.copy(search = "bread", postalCode = "60608", category = "food-bank", program = "wic", radiusKm = 10, page = 3))
        val zip = geography.selected("60608", "")!!
        assertEquals(mapOf("searchText" to "bread", "page" to "1", "pageSize" to "1", "dataset" to "all", "program" to "wic",
            "category" to "food-bank", "latitude" to "${zip.latitude}", "longitude" to "${zip.longitude}", "radiusKm" to "10.0",
            "mapZoom" to "8", "west" to "-89.0", "east" to "-86.0", "south" to "41.0", "north" to "43.0"), params)
    }

    @Test fun `a saved point is sent only when it was chosen on the map`() {
        val saved = asked(query.copy(savedCenter = SavedCenter(11.11, -22.22), radiusKm = 10))
        assertFalse(saved.keys.any { it in setOf("latitude", "longitude", "radiusKm") } || "11.11" in saved.values)
        assertEquals("11.11", asked(query.copy(savedCenter = SavedCenter(11.11, -22.22, fromMap = true), radiusKm = 10))["latitude"])
    }

    @Test fun `every view fits what the server accepts`() {
        fun edges(box: MapBox) = box.viewport().let { listOf(it["west"], it["east"]).map { edge -> edge!!.toDouble() } }
        assertEquals(listOf(-180.0, 180.0), edges(MapBox(-300.0, -95.0, 100.0, 95.0)))
        // Across the date line the west is the greater one.
        assertEquals(listOf(170.0, -170.0), edges(MapBox(170.0, 50.0, 190.0, 60.0)))
        assertEquals(listOf(170.0, -170.0), edges(MapBox(-190.0, 50.0, -170.0, 60.0)))
        assertEquals("-90.0" to "90.0", MapBox(-300.0, -95.0, 100.0, 95.0).viewport().let { it["south"] to it["north"] })
        assertEquals(listOf(0, 4, 20), listOf(MapBox(-300.0, 0.0, 300.0, 1.0), CONTIGUOUS_STATES, MapBox(0.0, 0.0, 0.00001, 1.0)).map { it.gridZoom })
    }

    @Test fun `search this area replaces the ZIP with a rounded middle`() {
        val found = searchArea(query.copy(postalCode = "60608", category = "food-bank", page = 2), MapBox(-87.71234, 41.81234, -87.61234, 41.91234))!!
        assertEquals(query.copy(category = "food-bank", savedCenter = SavedCenter(41.86, -87.66, fromMap = true), radiusKm = 8), found)
        assertNull("wider than the API searches", searchArea(query, CONTIGUOUS_STATES))
        assertEquals(-180.0, searchArea(query, MapBox(179.5, 51.0, 180.5, 52.0))!!.savedCenter!!.longitude, 0.0)
    }

    @Test fun `a ZIP or county search opens where it looks`() {
        assertNull(geography.searched(query))
        val zip = geography.searched(query.copy(postalCode = "60608", radiusKm = 111))!!
        assertEquals(2.0, zip.north - zip.south, 0.001)
        assertTrue(geography.searched(query.copy(countyId = "17031"))!!.let { -87.75 in it.west..it.east && 41.8 in it.south..it.north })
    }
}
