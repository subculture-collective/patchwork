package org.example.patchwork.shell.discovery

import java.io.File
import java.time.Instant
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiscoveryFilterTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = Instant.parse("2026-11-16T12:00:00Z")
    private val server = MockWebServer().apply { start() }
    private fun fixture(name: String) = File(System.getProperty("patchwork.contracts"), "$name.json").readText()
    private fun geography(): PublicGeography {
        fun file(name: String) = JSONObject(File(System.getProperty("patchwork.geography"), name).readText())
        return PublicGeography(file("postal-index.json"), file("county-index.json"), file("geography-names.json"))
    }
    private fun repository(cache: File = temporary.newFolder()) =
        PublicDiscoveryRepository(server.url("/api").toString(), geography(), PublicDiscoveryCache(cache) { now }) { now }
    @After fun close() { server.shutdown() }

    /** An obviously fictional point in open ocean. Its digits are searched for wherever it must not be. */
    private val point = GeoPoint.coarse(11.111111, -22.222222)
    private val canaries = listOf("11.11", "22.22")

    /** The parameters that differ from the same kind of search with nothing chosen. */
    private fun added(query: DiscoveryQuery): Map<String, String?> {
        val repository = repository()
        fun parameters(of: DiscoveryQuery) = repository.url(of).let { url -> url.queryParameterNames.associateWith(url::queryParameter) }
        val bare = parameters(DiscoveryQuery(query.kind))
        return parameters(query).filter { bare[it.key] != it.value }
    }

    @Test fun eachRequestFilterSendsTheParameterTheWebSends() {
        val bare = DiscoveryQuery(DiscoveryKind.POSTS)
        assertNull(repository().url(bare).queryParameter("postType"))
        assertEquals("request", repository().url(bare.copy(kind = DiscoveryKind.REQUESTS)).queryParameter("postType"))
        assertEquals("offer", repository().url(bare.copy(kind = DiscoveryKind.OFFERS)).queryParameter("postType"))
        assertEquals(mapOf("category" to "food"), added(bare.copy(category = "food")))
        assertEquals(mapOf("status" to "open"), added(bare.copy(status = "open")))
        assertEquals(mapOf("freshnessHours" to "168"), added(bare.copy(maxAgeHours = 168)))
        assertEquals(mapOf("searchText" to "médico"), added(bare.copy(search = "médico")))
        assertEquals(mapOf("dataset" to "demo"), added(bare.copy(dataset = "demo")))
        assertEquals(mapOf("postalCode" to "60601"), added(bare.copy(postalCode = "60601")))
        assertEquals(listOf("low", "low", "medium", "high", "critical"),
            (1..5).map { added(bare.copy(urgency = it)).getValue("minimumUrgency") })
    }

    @Test fun eachResourceFilterSendsTheParameterTheWebSends() {
        val bare = DiscoveryQuery(DiscoveryKind.RESOURCES)
        assertEquals(mapOf("service" to "legal"), added(bare.copy(service = "legal")))
        assertEquals(mapOf("program" to "wic"), added(bare.copy(program = "wic")))
        assertEquals(mapOf("category" to "library"), added(bare.copy(category = "library")))
        assertEquals(mapOf("includeLibraries" to "true"), added(bare.copy(includeLibraries = true)))
        val zip = added(bare.copy(postalCode = "60601"))
        assertEquals(setOf("latitude", "longitude", "radiusKm"), zip.keys)
        assertEquals("20.0", zip["radiusKm"])
        assertEquals("100.0", added(bare.copy(postalCode = "60601", radiusKm = 100))["radiusKm"])
        // A distance alone has nothing to measure from.
        assertEquals(emptyMap<String, String>(), added(bare.copy(radiusKm = 100)))
    }

    @Test fun combinedFiltersAllReachTheServerAndOtherKindsFiltersDoNot() {
        val everything = DiscoveryQuery(DiscoveryKind.RESOURCES, search = "groceries", category = "food-bank", service = "food",
            program = "snap", includeLibraries = true, radiusKm = 50, urgency = 4, maxAgeHours = 24, status = "unverified")
        val url = repository().url(everything, point)
        assertEquals(mapOf("searchText" to "groceries", "category" to "food-bank", "service" to "food", "program" to "snap",
            "includeLibraries" to "true", "radiusKm" to "50.0", "latitude" to "11.11", "longitude" to "-22.22",
            "status" to "unverified", "page" to "1", "pageSize" to "20", "dataset" to "all"),
            url.queryParameterNames.associateWith(url::queryParameter))
        val posts = repository().url(everything.copy(kind = DiscoveryKind.REQUESTS, category = "food", status = "open"), point)
        assertEquals(setOf("searchText", "category", "status", "radiusKm", "latitude", "longitude", "minimumUrgency",
            "freshnessHours", "postType", "page", "pageSize", "dataset"), posts.queryParameterNames)
        // A distance belongs to the search, so requests near the phone use it too.
        assertEquals("50.0", posts.queryParameter("radiusKm"))
    }

    @Test fun theAppsServiceAndProgramListsMatchTheSharedOnes() {
        val source = File(System.getProperty("patchwork.services")!!).readText()
        fun shared(name: String) = Regex("export const $name = \\[([^]]*)]").find(source)!!.groupValues[1]
            .split(",").map { it.trim().trim('\'') }.filter { it.isNotEmpty() }
        assertEquals(shared("resourceServices"), resourceServices)
        assertEquals(shared("resourcePrograms"), resourcePrograms)
    }

    @Test fun oneFilterComesOffAloneAndClearingTakesThemAllButKeepsTheArea() {
        val posts = DiscoveryQuery(DiscoveryKind.REQUESTS, search = "rides", postalCode = "60601", category = "transport",
            status = "open", urgency = 3, maxAgeHours = 24, dataset = "community", page = 3)
        assertEquals(listOf(DiscoveryFilter.TYPE, DiscoveryFilter.CATEGORY, DiscoveryFilter.URGENCY, DiscoveryFilter.AGE,
            DiscoveryFilter.STATUS, DiscoveryFilter.DATASET), posts.activeFilters())
        assertEquals(posts.copy(category = "", page = 1), posts.without(DiscoveryFilter.CATEGORY))
        assertEquals(DiscoveryKind.POSTS, posts.without(DiscoveryFilter.TYPE).kind)
        assertEquals(DiscoveryQuery(DiscoveryKind.POSTS, search = "rides", postalCode = "60601"), posts.cleared())
        val resources = DiscoveryQuery(DiscoveryKind.RESOURCES, search = "clinic", postalCode = "60601", service = "health",
            program = "wic", includeLibraries = true, radiusKm = 5, category = "clinic", status = "unverified")
        for (filter in resources.activeFilters()) assertEquals(resources.activeFilters() - filter,
            resources.without(filter).activeFilters())
        assertEquals(DiscoveryQuery(DiscoveryKind.RESOURCES, postalCode = "60601"), resources.cleared())
        assertEquals("open", defaultQuery(DiscoveryKind.REQUESTS).status)
        assertEquals("", defaultQuery(DiscoveryKind.RESOURCES).status)
    }

    @Test fun distanceIsTheServersForRequestsAndMeasuredFromTheSearchedPointForResources() {
        val repository = repository()
        server.enqueue(MockResponse().setBody(fixture("feed-area")))
        assertEquals(3.0, repository.load(DiscoveryQuery(DiscoveryKind.OFFERS), point).value.cards.single().distanceKm!!, 0.0)

        server.enqueue(MockResponse().setBody(fixture("discovery-resources-nearby")))
        val near = repository.load(DiscoveryQuery(DiscoveryKind.RESOURCES), GeoPoint.coarse(41.9, -87.6))
        // 0.1 degrees of longitude at this latitude.
        assertEquals(8.28, near.value.cards.single().distanceKm!!, 0.01)

        server.enqueue(MockResponse().setBody(fixture("discovery-resources-nearby")))
        val zip = repository.load(DiscoveryQuery(DiscoveryKind.RESOURCES, postalCode = "60601"))
        assertTrue(zip.value.cards.single().distanceKm!! in 1.0..20.0)

        server.enqueue(MockResponse().setBody(fixture("discovery-resources-nearby")))
        assertNull(repository.load(DiscoveryQuery(DiscoveryKind.RESOURCES)).value.cards.single().distanceKm)
    }

    @Test fun unknownOrBrokenServerValuesShowNoDistanceAndNeverAKnownState() {
        val body = JSONObject(fixture("discovery-resources-nearby"))
        val row = body.getJSONArray("results").getJSONObject(0)
        row.put("status", "future-state").put("category", "future-category")
        row.put("approximateGeo", JSONObject().put("latitude", "north"))
        fun only(kind: DiscoveryKind) = PublicDiscoveryDecoder.page(body, DiscoveryQuery(kind), now, point).cards.single()
        val card = only(DiscoveryKind.RESOURCES)
        assertNull(card.distanceKm)
        assertEquals("future-state", card.status)
        assertEquals("future-category", card.category)
        row.put("distanceKm", -4).put("title", "Fictional post").put("postType", "future-type")
        val post = only(DiscoveryKind.POSTS)
        assertNull(post.distanceKm)
        assertEquals("future-type", post.postType)
        row.put("distanceKm", "close")
        assertNull(only(DiscoveryKind.POSTS).distanceKm)
    }

    @Test fun aSearchByPositionIsNeverWrittenToOrReadFromTheCache() {
        val directory = temporary.newFolder()
        val repository = repository(directory)
        val query = DiscoveryQuery(DiscoveryKind.RESOURCES)
        server.enqueue(MockResponse().setBody(fixture("discovery-resources-nearby")))
        val result = repository.load(query, point)
        assertEquals("11.11", server.takeRequest().requestUrl!!.queryParameter("latitude"))
        assertTrue(directory.walk().none { it.isFile })

        // Even an entry under that very address is not used.
        PublicDiscoveryCache(directory) { now }.write(repository.url(query, point).toString(), result.value)
        server.enqueue(MockResponse().setResponseCode(502).setBody("{}"))
        try { repository.load(query, point); fail() }
        catch (error: DiscoveryFailure) {
            assertEquals("REQUEST_FAILED", error.code)
            assertFalse(canaries.any { it in error.stackTraceToString() })
        }
    }

    @Test fun thePositionNeverReachesAFileASavedQueryOrPrintedState() {
        val directory = temporary.newFolder()
        val repository = repository(directory)
        server.enqueue(MockResponse().setBody(fixture("discovery-resources-nearby")))
        server.enqueue(MockResponse().setBody(fixture("discovery-resources-nearby")))
        val query = DiscoveryQuery(DiscoveryKind.RESOURCES)
        repository.load(query, point)
        // An ordinary search fills the cache, so the file search below has something to look through.
        val result = repository.load(query)
        val files = directory.walk().filter { it.isFile }.toList()
        assertEquals(1, files.size)
        val written = files.joinToString { it.name + it.readText() }
        val printed = listOf(point, query, DiscoveryState(query, result, position = point)).joinToString()
        for (canary in canaries) {
            assertFalse(canary, canary in written)
            assertFalse(canary, canary in printed)
        }
    }

    @Test fun volunteersAndOrganizationsAreNeverSentThePosition() {
        for (kind in listOf(DiscoveryKind.VOLUNTEERS, DiscoveryKind.ORGANIZATIONS)) {
            server.enqueue(MockResponse().setBody(fixture(if (kind == DiscoveryKind.VOLUNTEERS) "discovery-volunteers"
                else "discovery-organizations-page")))
            repository().load(DiscoveryQuery(kind), point)
            assertNull(server.takeRequest().requestUrl!!.queryParameter("latitude"))
        }
    }
}
