package org.example.patchwork.shell.saved

import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.AuthPhase
import org.example.patchwork.shell.auth.AuthState
import org.example.patchwork.shell.discovery.DiscoveryKind
import org.example.patchwork.shell.discovery.DiscoveryQuery
import org.example.patchwork.shell.discovery.GeoPoint
import org.example.patchwork.shell.discovery.PublicDiscoveryCache
import org.example.patchwork.shell.discovery.PublicDiscoveryRepository
import org.example.patchwork.shell.discovery.PublicGeography
import org.example.patchwork.shell.discovery.SavedCenter
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.after
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedTest {
    @get:Rule val temporary = TemporaryFolder()
    private val server = MockWebServer()
    // One address, not "localhost": after a dropped connection the client would otherwise try the other one.
    private val member = Member("did:plc:fictionalsaver", MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, {}))
    private val api = SavedApi(member.api)
    private val geography by lazy {
        fun file(name: String) = JSONObject(File(System.getProperty("patchwork.geography"), name).readText())
        PublicGeography(file("postal-index.json"), file("county-index.json"), file("geography-names.json"))
    }
    // Unconfined runs every step, requests included, before the action returns.
    private val model = SavedViewModel(api, { geography }, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)

    private fun fixture(name: String) =
        JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())
    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun answerList() = answer(fixture("saved-discovery"))
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun open(search: JSONObject) = openSearch(search, { geography })
    private fun assertSends(name: String, input: JSONObject) {
        val expected = fixture("saved-discovery-inputs").getJSONObject(name)
        assertEquals(name, plain(expected), plain(input))
    }
    /** An object as a map, so two bodies compare whatever their field order. */
    private fun plain(value: Any): Any = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
        is Number -> value.toDouble()
        else -> value
    }
    private fun resources() = DiscoveryQuery(DiscoveryKind.RESOURCES)

    @After fun stop() = server.shutdown()

    @Test fun decodesTheSharedListWithEachSearchReadyToRun() {
        answerList()
        val items = api.list { geography }
        assertEquals(listOf("resource", "resource", "search", "search", "search"), items.map { it.kind })
        assertEquals("Fictional Community Kitchen", items[0].name)
        assertEquals("", items[1].name)
        assertEquals(listOf(true, false, false, true, false), items.map { it.alerts })
        assertEquals(OpenedSearch(DiscoveryQuery(DiscoveryKind.RESOURCES, "fictional pantry", "60601",
            service = "food", program = "wic", includeLibraries = true, radiusKm = 50)), items[2].search)
        // Saved on the web: a point, and a distance this app has to round. Request filters do nothing to places.
        assertEquals(OpenedSearch(DiscoveryQuery(DiscoveryKind.RESOURCES, category = "food-bank", radiusKm = 17,
            savedCenter = SavedCenter(41.89, -87.62)), rounded = true), items[3].search)
        assertEquals(OpenedSearch(DiscoveryQuery(DiscoveryKind.REQUESTS, category = "food", status = "open",
            urgency = 3)), items[4].search)
        assertFalse(items.toString().contains("Fictional"))
        assertEquals("GET /api/account/saved-discovery HTTP/1.1", requests().single().requestLine)
    }

    @Test fun whatThisAppCannotRepresentIsReportedAndNeverGuessed() {
        fun incomplete(json: String) = open(JSONObject(json))!!.let { it.incomplete to it.query }
        assertEquals(true to resources(), incomplete("""{"resourceService":"future-service"}"""))
        assertEquals(true to resources(), incomplete("""{"nearbyIntent":"resources","futureFilter":"x"}"""))
        assertEquals(true to resources(), incomplete("""{"radiusMeters":"far"}"""))
        assertEquals(true to resources(), incomplete("""{"center":{"lat":200,"lng":0}}"""))
        assertEquals(true to DiscoveryQuery(DiscoveryKind.POSTS),
            incomplete("""{"nearbyIntent":"requests","postType":"trade","status":"future"}"""))
        // A search of a kind the app does not know is not run at all.
        assertNull(open(JSONObject("""{"nearbyIntent":"rides"}""")))
        answer(JSONObject("""{"items":[{"id":"x","kind":"route","createdAt":"2026-11-20T12:00:00.000Z"}]}"""))
        val unknown = api.list { geography }.single()
        assertFalse(unknown.isResource || unknown.isSearch || unknown.canOpen)
        answer(JSONObject("""{"items":[{"id":"x"}],"private":"canary"}"""))
        model.reload()
        assertEquals(R.string.member_failed, model.state.loadFailure)
        assertNull(model.state.items)
    }

    @Test fun savesThePublicAreaThePersonChoseAsTheServerAcceptsIt() {
        val resource = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
        assertSends("resource", resourceToSave(resource))
        // A ZIP is kept as the ZIP, with no point at all.
        assertSends("postalSearch", searchInput(searchToSave(resources().copy(search = " fictional pantry ",
            postalCode = "60601", radiusKm = 50, category = "food-bank", service = "food", program = "wic",
            includeLibraries = true), GeoPoint(41.987654, -87.123456)) { geography }))
        val county = resources().copy(countyId = "Cook County, Illinois")
        val kept = searchToSave(county, null) { geography }
        assertSends("countySearch", searchInput(kept))
        // Opening it again gives the county back, not a bare point.
        assertEquals(OpenedSearch(county), open(kept))
        // Near the phone, the approximate position is kept, as the web app does: never anything finer.
        val near = searchToSave(resources(), GeoPoint(41.878113, -87.629799)) { geography }
        assertSends("positionSearch", searchInput(near))
        assertFalse(near.toString().contains("878113"))
        assertEquals(OpenedSearch(resources().copy(savedCenter = SavedCenter(41.88, -87.63))), open(near))
        // A search with no area keeps no area and no distance.
        assertEquals("""{"nearbyIntent":"resources"}""", searchToSave(resources(), null) { geography }.toString())
    }

    @Test fun aSavedPointRunsTheSearchButIsNeverCached() {
        val directory = temporary.newFolder()
        val repository = PublicDiscoveryRepository(server.url("/api").toString(), geography,
            PublicDiscoveryCache(directory)) { Instant.parse("2026-11-16T12:00:00Z") }
        answer(fixture("discovery-resources-nearby"))
        val result = repository.load(resources().copy(savedCenter = SavedCenter(41.89, -87.62), radiusKm = 17))
        assertNotNull(result.value.cards.single().distanceKm)
        val url = requests().single().requestUrl!!
        assertEquals("41.89", url.queryParameter("latitude"))
        assertEquals("-87.62", url.queryParameter("longitude"))
        assertEquals("17.0", url.queryParameter("radiusKm"))
        assertEquals(0, directory.listFiles()!!.size)
    }

    @Test fun alertsAndRemovalAreSentAndTheListIsReadAgain() {
        val id = fixture("saved-discovery-changes").getJSONObject("saved").getString("id")
        answer(fixture("saved-discovery-changes").getJSONObject("saved"))
        val input = fixture("saved-discovery-inputs").getJSONObject("resource")
        api.save(input, "fictional-save-key")
        val save = requests().single()
        assertEquals("PUT /api/account/saved-discovery HTTP/1.1", save.requestLine)
        assertEquals("fictional-save-key", save.getHeader("Idempotency-Key"))
        assertEquals(plain(input), plain(JSONObject(save.body.readUtf8())))
        answerList()
        model.reload()
        requests()
        answer(fixture("saved-discovery-changes").getJSONObject("alerts"))
        answerList()
        model.setAlerts(id, false)
        val (alerts, afterAlerts) = requests()
        assertEquals("PUT /api/account/saved-discovery/alerts HTTP/1.1", alerts.requestLine)
        assertEquals(plain(JSONObject().put("id", id).put("enabled", false)), plain(JSONObject(alerts.body.readUtf8())))
        assertEquals("GET", afterAlerts.method)
        // With no answer the outcome is unknown: the retry carries the same key and the list is read again.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        answerList()
        model.remove(id)
        assertEquals(R.string.member_offline, model.state.notice)
        assertEquals(5, model.state.items!!.size)
        val key = requests().first { it.method == "DELETE" }.getHeader("Idempotency-Key")
        answer(fixture("saved-discovery-changes").getJSONObject("removed"))
        answer(JSONObject("""{"items":[]}"""))
        model.remove(id)
        assertEquals(key, requests().first().getHeader("Idempotency-Key"))
        assertNull(model.state.notice)
        assertTrue(model.state.items!!.isEmpty())
    }

    @Test fun refusalsAreExplainedInPlainWords() {
        val refusals = fixture("saved-discovery-changes").getJSONObject("refusals")
        fun text(name: String): Int {
            val refusal = refusals.getJSONObject(name)
            answer(JSONObject().put("error", JSONObject().put("code", refusal.getString("code"))), refusal.getInt("status"))
            answer(JSONObject("""{"items":[]}"""))
            model.setAlerts("x", true)
            return model.state.notice!!
        }
        assertEquals(R.string.saved_resource_gone, text("resourceGone"))
        assertEquals(R.string.saved_limit, text("limit"))
        assertEquals(R.string.saved_invalid_zip, text("unsupportedZip"))
        assertEquals(R.string.saved_invalid, text("invalid"))
        assertEquals(R.string.saved_item_gone, text("itemGone"))
    }

    @Test fun anOpenedItemRunsAfreshEachTimeAndTheListsGoWithTheAccount() {
        answerList()
        model.reload()
        val id = model.state.items!![2].id
        model.open(id)
        assertEquals(id, model.state.open!!.id)
        model.close()
        model.open(id)
        assertEquals(2, model.state.opens)
        // The member store holds the view model, so signing out or another account clears it.
        val store = object : androidx.lifecycle.ViewModelProvider.Factory {
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                @Suppress("UNCHECKED_CAST")
                return model as T
            }
        }
        androidx.lifecycle.ViewModelProvider(member, store)[SavedViewModel::class.java]
        assertFalse(member.viewModelStore.keys().isEmpty())
        member.after(AuthState(AuthPhase.READY, "did:plc:fictionalother")) { Member(it, member.api) }
        assertTrue(member.viewModelStore.keys().isEmpty())
    }
}
