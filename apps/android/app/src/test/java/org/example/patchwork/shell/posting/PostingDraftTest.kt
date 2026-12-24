package org.example.patchwork.shell.posting

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.example.patchwork.shell.discovery.PublicGeography
import org.example.patchwork.shell.listing.Listing
import org.example.patchwork.shell.listing.ListingAddress
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The public geography the app bundles. */
fun testGeography(): PublicGeography {
    fun read(name: String) = JSONObject(File(System.getProperty("patchwork.geography"), name).readText())
    return PublicGeography(read("postal-index.json"), read("county-index.json"), read("geography-names.json"))
}

val fictionalDraft = PostingDraft(title = "Fictional soup", description = "Fictional neighbors need soup.",
    postalCode = "60601", tagsText = "Step-free", startAt = "2026-12-24T09:00", endAt = "2026-12-24T11:30")

class PostingDraftTest {
    private val geography = testGeography()
    private fun check(draft: PostingDraft, zone: ZoneId = ZoneOffset.UTC) =
        draft.check(geography.postalArea(draft.postalCode), zone)

    @Test fun savesOnlyTheListedFieldsAndReadsThemBack() {
        val json = fictionalDraft.copy(offer = true, countyInstead = true, category = AidCategory.TRANSPORT, urgency = 2).json()
        assertEquals(setOf("postType", "title", "description", "postalCode", "countyInstead", "category", "urgency",
            "tagsText", "startAt", "endAt"), json.keys().asSequence().toSet())
        json.put("latitude", 41.0).put("attachments", "fictional")
        val decoded = PostingDraft.decode(json)
        assertEquals(fictionalDraft.copy(offer = true, countyInstead = true, category = AidCategory.TRANSPORT, urgency = 2), decoded)
        assertFalse(decoded.json().has("latitude"))
        assertFalse(decoded.json().has("attachments"))
    }

    @Test fun refusesWhatThisAppWouldNotWrite() {
        listOf("postType" to "wish", "category" to "money", "urgency" to 6, "title" to "t".repeat(141),
            "description" to "d".repeat(5001), "postalCode" to "606011", "tagsText" to "t".repeat(1001),
            "startAt" to "tomorrow").forEach { (name, value) ->
            assertThrows(name, Exception::class.java) { PostingDraft.decode(fictionalDraft.json().put(name, value)) }
        }
        assertThrows(Exception::class.java) { PostingDraft.decode(fictionalDraft.json().apply { remove("title") }) }
    }

    @Test fun repeatsTheWebRules() {
        assertEquals(listOf(PostingIssue.TITLE, PostingIssue.DESCRIPTION, PostingIssue.LOCATION), check(PostingDraft()).first)
        // Spaces alone, including the non-breaking one, are empty on the web too.
        assertEquals(listOf(PostingIssue.TITLE, PostingIssue.DESCRIPTION),
            check(fictionalDraft.copy(title = " \u00A0\n", description = "\uFEFF\t")).first)
        assertEquals(emptyList<PostingIssue>(),
            check(fictionalDraft.copy(title = "t".repeat(140), description = "d".repeat(5000))).first)
        assertEquals(listOf(PostingIssue.UNSUPPORTED_ZIP), check(fictionalDraft.copy(postalCode = "00000")).first)
        assertEquals(listOf(PostingIssue.LOCATION), check(fictionalDraft.copy(postalCode = "606")).first)
        assertEquals(listOf(PostingIssue.TIME_ORDER), check(fictionalDraft.copy(endAt = "2026-12-24T09:00")).first)
    }

    @Test fun normalisesAsTheWebDoesBeforePublishing() {
        val post = check(fictionalDraft.copy(title = "  Fictional soup ", offer = true, urgency = 5,
            tagsText = " Step-free, ,QUIET,step-free,a,b,c,d,e,f"), ZoneId.of("America/Chicago")).second!!
        assertEquals("Fictional soup", post.title)
        assertEquals(1, post.urgency)
        // The web takes the first eight tags and then drops repeats.
        assertEquals(listOf("step-free", "quiet", "a", "b", "c", "d", "e"), post.accessibilityTags)
        assertEquals("60601", post.postalCode)
        assertEquals(Instant.parse("2026-12-24T15:00:00Z") to Instant.parse("2026-12-24T17:30:00Z"), post.timeWindow)
        assertNull(check(fictionalDraft.copy(endAt = "")).second!!.timeWindow)
    }

    @Test fun offersTheCountyOnlyForASmallZip() {
        val small = geography.postalArea("10111")!!
        assertTrue(small.small)
        assertEquals("New York County" to "New York", small.county to small.state)
        assertFalse(geography.postalArea("60601")!!.small)
        assertNull(check(fictionalDraft.copy(postalCode = "10111", countyInstead = true)).second!!.postalCode)
        assertEquals("60601", check(fictionalDraft.copy(countyInstead = true)).second!!.postalCode)
    }

    @Test fun writesTheRecordsTheServerAccepts() {
        val at = "2026-07-10T12:00:00.123Z"
        val request = check(fictionalDraft).second!!.record(at)
        assertEquals(canonical(contract("post-requests").getJSONObject("createWithZip")), canonical(request))
        val offer = check(PostingDraft(true, "Fictional crib", "A fictional spare crib.", "10111", true, AidCategory.CHILDCARE)).second!!
        assertEquals(canonical(contract("post-requests").getJSONObject("createOfferWithCounty")), canonical(offer.record(at)))
        // An edit keeps what it does not change and sends the area without the server's position for it.
        val current = contract("authoring-post").getJSONObject("record").put("status", "in-progress")
        val edited = offer.record(at, current)
        assertEquals("in-progress", edited.getString("status"))
        assertEquals("2026-07-10T12:00:00.000Z", edited.getString("createdAt"))
        assertEquals(setOf("countryCode", "countyId"), edited.getJSONObject("location").keys().asSequence().toSet())
        assertFalse(edited.has("postType"))
    }

    private fun canonical(json: JSONObject): Map<String, Any> = json.keys().asSequence()
        .associateWith { key -> json.get(key).let { if (it is JSONObject) canonical(it) else it } }

    @Test fun startsARequestFromWhatAListingPublishes() {
        val listing = Listing("at://x", "Fictional Kitchen", "food-bank", "Cook County, Illinois", "sourced-public", "", "", "", "", "",
            ListingAddress("100 Example Street, Example City, IL 60601-1234", 41.0, -87.0))
        assertEquals(PostingDraft(title = "Fictional title", postalCode = "60601"), listing.request("Fictional title", ""))
        assertEquals("10111", listing.request("t", "10111").postalCode)
        val other = listing.copy(category = "library", address = null).request("t".repeat(300), "")
        assertEquals(AidCategory.OTHER to "", other.category to other.postalCode)
        assertEquals(TITLE_MAX, other.title.length)
    }

    @Test fun neverPrintsWhatWasTyped() {
        assertFalse("$fictionalDraft ${check(fictionalDraft).second}".contains("soup"))
    }
}
