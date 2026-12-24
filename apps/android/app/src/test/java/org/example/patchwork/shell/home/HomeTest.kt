package org.example.patchwork.shell.home

import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.example.patchwork.shell.discovery.PublicDiscoveryCache
import org.example.patchwork.shell.discovery.PublicDiscoveryRepository
import org.example.patchwork.shell.posting.testGeography
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HomeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val server = MockWebServer().apply { start() }
    private val now = Instant.parse("2026-11-16T12:00:00Z")
    private val geography = testGeography()
    private val repository by lazy {
        PublicDiscoveryRepository("http://127.0.0.1:${server.port}/api", geography,
            PublicDiscoveryCache(temporary.root) { now }) { now }
    }
    private val model by lazy {
        HomeViewModel({ repository }, { geography.postalArea(it) != null },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
    }
    @After fun stop() = server.shutdown()

    private fun fixture(name: String) = File(System.getProperty("patchwork.contracts"), "$name.json").readText()
    private fun answer(name: String) = server.enqueue(MockResponse().setBody(fixture(name)))
    private fun listed() { answer("discovery-resources-nearby"); answer("feed-area") }
    private fun failure(code: Int = 500) = server.enqueue(MockResponse().setResponseCode(code).setBody("{}"))
    private fun nothing() = JSONObject().put("total", 0).put("page", 1).put("hasNextPage", false)
        .put("results", JSONArray()).toString()
    private fun request() = server.takeRequest().requestUrl!!

    @Test fun aZipAsksForPlacesAroundItAndForOpenRequestsInIt() {
        listed()
        val nearby = repository.nearby("60601")

        val places = request()
        assertEquals("/api/query/directory", places.encodedPath)
        assertEquals("20.0", places.queryParameter("radiusKm"))
        assertNotNull(places.queryParameter("latitude"))
        assertNull(places.queryParameter("postalCode"))
        val requests = request()
        assertEquals("/api/query/feed", requests.encodedPath)
        assertEquals("60601", requests.queryParameter("postalCode"))
        assertEquals("open", requests.queryParameter("status"))
        assertEquals("request", requests.queryParameter("postType"))
        assertNull(requests.queryParameter("latitude"))

        assertEquals("Fictional Community Kitchen", nearby.places.single().title)
        assertEquals("2026-11-16T12:00:00.000Z", nearby.places.single().retrievedAt)
        assertNotNull(nearby.places.single().distanceKm)
        assertEquals("2026-11-15T12:00:00.000Z", nearby.requests!!.single().updatedAt)
        assertEquals(1, nearby.placeTotal)
        assertEquals(now, nearby.fetchedAt)
        assertFalse(nearby.stale)
    }

    @Test fun withoutAZipBothSearchesUseTheWebPreviewArea() {
        listed()
        repository.nearby("")
        for (url in listOf(request(), request())) {
            assertEquals("41.885", url.queryParameter("latitude"))
            assertEquals("-87.623", url.queryParameter("longitude"))
            assertNull(url.queryParameter("postalCode"))
        }
    }

    @Test fun onlyTheFirstFewListingsAreShownWithTheTotalOfPlaces() {
        fun many(name: String) = JSONObject(fixture(name)).also { body ->
            val row = body.getJSONArray("results").getJSONObject(0)
            body.put("total", 5).put("results", JSONArray((1..5).map { JSONObject(row.toString()).put("uri", "$it") }))
        }.toString()
        server.enqueue(MockResponse().setBody(many("discovery-resources-nearby")))
        server.enqueue(MockResponse().setBody(many("feed-area")))
        val nearby = repository.nearby("60601")
        assertEquals(listOf("1", "2", "3"), nearby.places.map { it.id })
        assertEquals(listOf("1", "2"), nearby.requests!!.map { it.id })
        assertEquals(5, nearby.placeTotal)
    }

    @Test fun placesStillShowWhenOnlyTheRequestsFail() {
        answer("discovery-resources-nearby")
        failure()
        model.find("60601")
        assertEquals(1, model.state.listings!!.places.size)
        assertNull(model.state.listings!!.requests)
        assertNull(model.state.failure)
    }

    @Test fun anEmptyAreaAFailureAndMaintenanceAreDifferentStates() {
        server.enqueue(MockResponse().setBody(nothing()))
        server.enqueue(MockResponse().setBody(nothing()))
        model.find(" 60601 ")
        assertEquals("60601", model.state.zip)
        assertTrue(model.state.listings!!.places.isEmpty())
        assertTrue(model.state.listings!!.requests!!.isEmpty())

        failure()
        model.find("01001")
        assertEquals("REQUEST_FAILED", model.state.failure)
        assertNull(model.state.listings)
        assertEquals("01001", model.state.zip)

        server.enqueue(MockResponse().setResponseCode(503).setBody("{\"error\":{\"code\":\"MAINTENANCE_MODE_ACTIVE\"}}"))
        model.refresh()
        assertEquals("MAINTENANCE", model.state.failure)

        listed()
        model.refresh()
        assertNull(model.state.failure)
        assertEquals(1, model.state.listings!!.places.size)
    }

    @Test fun anUnknownOrMalformedZipChangesNothingAndSendsNothing() {
        listed()
        model.find("60601")
        val shown = model.state.listings
        for (zip in listOf("00000", "6060", "", "abcde")) {
            model.find(zip)
            assertTrue(zip, model.state.unknownZip)
            assertEquals("60601", model.state.zip)
            assertSame(shown, model.state.listings)
        }
        assertEquals(2, server.requestCount)
        listed()
        model.find("60601")
        assertFalse(model.state.unknownZip)
    }

    @Test fun offlineShowsTheCachedZipAsOutOfDateAndSaysSoWithoutACopy() {
        listed()
        model.find("60601")
        server.shutdown()
        model.refresh()
        assertTrue(model.state.listings!!.stale)
        assertEquals("REQUEST_FAILED", model.state.listings!!.code)
        assertEquals("Fictional Community Kitchen", model.state.listings!!.places.single().title)

        model.find("01001")
        assertEquals("REQUEST_FAILED", model.state.failure)
        assertNull(model.state.listings)
    }

    @Test fun policyPagesAreOnTheSameAddressesAsTheSignupLinks() {
        assertEquals("https://patchwork.example.test/legal/terms",
            legalUrl("https://patchwork.example.test/api", "terms"))
        assertEquals("http://10.0.2.2:4000/legal/community-guidelines",
            legalUrl("http://10.0.2.2:4000", "community-guidelines"))
    }
}
