package org.example.patchwork.shell.listing

import java.io.File
import java.time.Instant
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.example.patchwork.shell.discovery.DiscoveryFailure
import org.example.patchwork.shell.discovery.PublicApi
import org.example.patchwork.shell.discovery.PublicCard
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ListingTest {
    private val now = Instant.parse("2026-11-16T12:00:00Z")
    private val uri = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
    private val server = MockWebServer().apply { start() }
    private fun api() = PublicApi(server.url("/api").toString())
    private fun fixture(name: String) = File(System.getProperty("patchwork.contracts"), "$name.json").readText()
    private fun decode(body: JSONObject, at: Instant = now) = ListingDecoder.decode(body, uri, at)
    private fun listing(name: String = "listing-detail") = decode(JSONObject(fixture(name)))
    private fun row(body: JSONObject) = body.getJSONArray("results").getJSONObject(0)
    @After fun close() { server.shutdown() }

    @Test fun listingJourneyReadsAFreshAnswerEveryTimeWithoutASession() {
        server.enqueue(MockResponse().setBody(fixture("listing-detail")))
        server.enqueue(MockResponse().setBody(fixture("listing-detail-no-address")))
        val first = api().listing(uri, "community", now)
        assertEquals("100 Example Street, Example City, IL 60000", first.address?.street)
        assertNull(first.address?.lastChecked)
        assertEquals("2026-11-12T12:00:00.000Z", first.source?.providerConfirmedAt)
        assertEquals("unclaimed", first.source?.claimStatus)
        assertEquals("Tuesdays, 10 to 2 (fictional).", first.hours)
        assertTrue(first.visitNotes.startsWith("Bring a bag."))
        // The second read withholds the address, so nothing from the first one remains.
        assertNull(api().listing(uri, "community", now).address)
        val request = server.takeRequest()
        assertEquals("/api/query/directory-resource", request.requestUrl!!.encodedPath)
        assertEquals(uri, request.requestUrl!!.queryParameter("uri"))
        assertEquals("community", request.requestUrl!!.queryParameter("dataset"))
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Cookie"))
    }

    @Test fun goneUnavailableAndWrongAnswersAreFailures() {
        val other = JSONObject(fixture("listing-detail")).also { row(it).put("uri", "$uri-other") }
        val cases = listOf(
            MockResponse().setResponseCode(404).setBody("{\"error\":{\"code\":\"NOT_FOUND\"}}") to "NOT_FOUND",
            MockResponse().setResponseCode(503).setBody("{\"error\":{\"code\":\"MAINTENANCE_MODE_ACTIVE\"}}") to "MAINTENANCE",
            MockResponse().setResponseCode(500).setBody("{}") to "REQUEST_FAILED",
            MockResponse().setBody("{\"results\":[]}") to "INVALID_RESPONSE",
            MockResponse().setBody(other.toString()) to "INVALID_RESPONSE")
        for ((response, code) in cases) {
            server.enqueue(response)
            try { api().listing(uri, "all", now); fail(code) }
            catch (error: DiscoveryFailure) { assertEquals(code, error.code) }
        }
    }

    @Test fun expiredSourceAddressKeepsItsLastCheckAndAnUnconfirmedOneIsAbsent() {
        val expired = listing("listing-detail-expired")
        assertEquals("100 Example Street, Example City, IL 60000", expired.address?.street)
        assertEquals("2026-05-04T00:00:00.000Z", expired.address?.lastChecked)
        assertEquals("geo:41.0,-87.0?q=41.0,-87.0", expired.directions)
        val withheld = listing("listing-detail-no-address")
        assertNull(withheld.address)
        // The approximate point in the answer is not somewhere to send a person.
        assertNull(withheld.directions)
    }

    @Test fun reviewedAddressNeedsACurrentApprovalAndUnknownOrBrokenOnesAreWithheld() {
        fun with(change: JSONObject.() -> Unit) = decode(JSONObject(fixture("listing-detail")).also {
            row(it).getJSONObject("exactPublicAddress").change()
        }).address
        fun reviewed(expires: String) = with { put("kind", "exact-public-resource"); put("approvalExpiresAt", expires) }
        assertNotNull(reviewed("2027-01-01T00:00:00.000Z"))
        assertNull(reviewed("2026-11-16T12:00:00.000Z"))
        assertNull(reviewed("not a date"))
        assertNull(with { put("kind", "future-kind") })
        assertNull(with { put("streetAddress", " ") })
        assertNull(with { remove("latitude") })
        assertNull(with { put("longitude", 181) })
    }

    @Test fun onlyDigitsBecomeACallAndOnlyWebLinksWithAHostOpen() {
        val base = listing()
        assertEquals("tel:+12025550100", base.telephone)
        assertEquals("tel:2025550100", base.copy(phone = " (202) 555.0100 ").telephone)
        for (phone in listOf("", "988;ext=1", "tel:988", "*67 555", "call us", "+1-202-555-0100,,9", "((()))", "1".repeat(31)))
            assertNull(phone, base.copy(phone = phone).telephone)
        assertEquals("https://resources.example.test/info", base.website)
        assertEquals("http://resources.example.test/", base.copy(contactUrl = "http://resources.example.test").website)
        for (url in listOf("", "javascript:alert(1)", "file:///sdcard/a", "intent://x#Intent;end", "tel:988", "https://",
            "https://someone:secret@example.test/", "//example.test", "example.test"))
            assertNull(url, base.copy(contactUrl = url).website)
    }

    @Test fun demoListingsOfferNoWayToActAndUnknownValuesDoNotCrash() {
        val demo = listing().copy(origin = "synthetic")
        assertNull(demo.telephone)
        assertNull(demo.website)
        assertNull(demo.directions)
        val body = JSONObject(fixture("listing-detail")).also {
            row(it).put("operationalStatus", "future").put("category", "future").put("recordOrigin", "future")
                .put("unexpected", "ignored").getJSONObject("publicListing").put("claimStatus", "future")
        }
        assertEquals("future", decode(body).operationalStatus)
        assertEquals("future", decode(body).source?.claimStatus)
    }

    @Test fun savedSummaryNeverHasAnAddressOrDirections() {
        val saved = PublicCard(uri, "Fictional Community Kitchen", "", "sourced-public", phone = "+1-202-555-0100",
            sourceName = "Fictional source", retrievedAt = "2026-11-10T00:00:00.000Z").savedListing()
        assertNull(saved.address)
        assertNull(saved.directions)
        assertEquals("tel:+12025550100", saved.telephone)
    }

    @Test fun sharedLinkIsTheListingPageOrTheDirectoryForOneWithoutAPage() {
        assertEquals("https://web.example.test/places/fictional-community-kitchen",
            shareUrl("https://web.example.test/", uri))
        val member = "at://did:example:member/app.patchwork.directory.resource/one"
        assertEquals("https://web.example.test/resources?resource=at%3A%2F%2Fdid%3Aexample%3Amember%2Fapp.patchwork.directory.resource%2Fone",
            shareUrl("https://web.example.test", member))
        // Not an ID the web app serves as a page.
        assertTrue(shareUrl("https://web.example.test", uri.substringBeforeLast('/') + "/Not_A_Page").contains("/resources?resource="))
    }

    @Test fun printedPageReadsListingTextAsTextOnly() {
        val html = ListingPage("Kitchen <b> & \"co\"", listOf(
            ListingParagraph("<script>alert('x')</script>", "Before <you> visit"))).html()
        assertFalse(html.contains("<script>"))
        assertFalse(html.contains("<b>"))
        assertTrue(html.contains("<h1>Kitchen &lt;b&gt; &amp; &quot;co&quot;</h1>"))
        assertTrue(html.contains("<h2>Before &lt;you&gt; visit</h2>"))
        assertTrue(html.contains("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;"))
    }
}
