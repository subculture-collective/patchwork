package org.example.patchwork.shell.ownlistings

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OwnListingDraftTest {
    private fun problems(vararg changes: Pair<OwnField, String>) = listingProblems(typed + changes)

    @Test fun aNewListingIsTheRecordTheServerAccepts() {
        assertEquals(emptyMap<OwnField, OwnProblem>(), listingProblems(typed))
        assertEquals(plain(publishRequest), plain(listingRecord(typed, publishRequest.getString("createdAt"), null)))
    }

    @Test fun aChangeKeepsTheVerificationAndTheDateTheRecordHas() {
        val record = saveRequest.getJSONObject("record")
        val draft = stored.draft!! + (OwnField.NAME to "Fictional Corner Pantry and Library")
        assertEquals(plain(record), plain(listingRecord(draft, record.getString("updatedAt"), stored.record)))
    }

    @Test fun aPositionIsNeverMoreExactThanAboutOneKilometre() {
        val location = listingRecord(typed + mapOf(OwnField.LATITUDE to "41.878113", OwnField.LONGITUDE to "-87.629799"),
            "2026-07-10T12:00:00Z", null).getJSONObject("location")
        assertEquals(41.88, location.getDouble("latitude"), 0.0)
        assertEquals(-87.63, location.getDouble("longitude"), 0.0)
        // One published with more decimals, by another app, is shown and saved rounded.
        val exact = JSONObject(stored.record.toString())
        exact.getJSONObject("location").put("latitude", 41.878113).put("longitude", -87.629799)
        val draft = OwnListing(stored.uri, stored.cid, exact).draft!!
        assertEquals("41.88", draft[OwnField.LATITUDE])
        assertEquals("-87.63", draft[OwnField.LONGITUDE])
    }

    @Test fun aNewFormHasTheWebsChoicesAndNoPosition() {
        val blank = blankDraft()
        assertEquals("food-bank", blank[OwnField.CATEGORY])
        assertEquals("open", blank[OwnField.STATUS])
        assertEquals("1", blank[OwnField.PRECISION])
        assertEquals("", blank[OwnField.LATITUDE])
        assertEquals("", blank[OwnField.LONGITUDE])
        assertEquals(mapOf(OwnField.NAME to OwnProblem.MISSING, OwnField.AREA to OwnProblem.MISSING,
            OwnField.WEBSITE to OwnProblem.NO_CONTACT, OwnField.PHONE to OwnProblem.NO_CONTACT,
            OwnField.LATITUDE to OwnProblem.MISSING, OwnField.LONGITUDE to OwnProblem.MISSING), listingProblems(blank))
    }

    @Test fun aWebsiteOrAPhoneNumberIsEnough() {
        assertEquals(emptyMap<OwnField, OwnProblem>(), problems(OwnField.WEBSITE to ""))
        assertEquals(emptyMap<OwnField, OwnProblem>(), problems(OwnField.PHONE to " "))
        val phoneOnly = listingRecord(typed + (OwnField.WEBSITE to ""), "2026-07-10T12:00:00Z", null)
        assertFalse(phoneOnly.getJSONObject("contact").has("url"))
    }

    @Test fun saysWhichFieldTheServerWouldRefuse() {
        assertEquals(mapOf(OwnField.WEBSITE to OwnProblem.NOT_A_LINK), problems(OwnField.WEBSITE to "pantry.example.org"))
        assertEquals(mapOf(OwnField.WEBSITE to OwnProblem.NOT_A_LINK), problems(OwnField.WEBSITE to "ftp://example.org"))
        assertEquals(mapOf(OwnField.PHONE to OwnProblem.PHONE_LENGTH), problems(OwnField.PHONE to "911"))
        assertEquals(mapOf(OwnField.PHONE to OwnProblem.PHONE_LENGTH), problems(OwnField.PHONE to "5".repeat(33)))
        assertEquals(mapOf(OwnField.NAME to OwnProblem.TOO_LONG), problems(OwnField.NAME to "n".repeat(121)))
        assertEquals(mapOf(OwnField.HOURS to OwnProblem.TOO_LONG), problems(OwnField.HOURS to "h".repeat(201)))
        assertEquals(mapOf(OwnField.ELIGIBILITY to OwnProblem.TOO_LONG),
            problems(OwnField.ELIGIBILITY to "e".repeat(501)))
        assertEquals(mapOf(OwnField.LATITUDE to OwnProblem.LATITUDE), problems(OwnField.LATITUDE to "91"))
        assertEquals(mapOf(OwnField.LONGITUDE to OwnProblem.LONGITUDE), problems(OwnField.LONGITUDE to "west"))
        assertEquals(mapOf(OwnField.PRECISION to OwnProblem.PRECISION), problems(OwnField.PRECISION to "0.5"))
        assertEquals(mapOf(OwnField.PRECISION to OwnProblem.PRECISION), problems(OwnField.PRECISION to "51"))
        assertEquals(mapOf(OwnField.PRECISION to OwnProblem.MISSING), problems(OwnField.PRECISION to ""))
    }

    @Test fun aRecordThisVersionDoesNotKnowIsNotPutIntoAForm() {
        for (change in listOf("category" to "tool-library", "operationalStatus" to "seasonal")) {
            val record = JSONObject(stored.record.toString()).put(change.first, change.second)
            assertNull(OwnListing(stored.uri, stored.cid, record).draft)
        }
    }

    @Test fun onlyARecordInTheAccountIsItsOwn() {
        assertTrue(isOwnListing(stored.uri, "did:plc:alice"))
        assertFalse(isOwnListing(stored.uri, "did:plc:bob"))
        assertFalse(isOwnListing(stored.uri, "did:plc:alic"))
        assertFalse(isOwnListing(stored.uri, ""))
        assertFalse(isOwnListing("at://did:plc:alice/app.patchwork.aid.post/fictional", "did:plc:alice"))
    }
}
