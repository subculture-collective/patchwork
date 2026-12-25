package org.example.patchwork.shell.ownlistings

import java.io.File
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** The answers and requests shared with the server's own test of them. */
internal fun fixtureText(name: String) = File(System.getProperty("patchwork.contracts"), "$name.json").readText()

internal fun fixture(name: String) = JSONObject(fixtureText(name))

internal val publishRequest get() = fixture("own-listing-requests").getJSONObject("publish")
internal val saveRequest get() = fixture("own-listing-requests").getJSONObject("save")
internal val removeRequest get() = fixture("own-listing-requests").getJSONObject("remove")

internal val stored: OwnListing get() = fixture("own-listing").let {
    OwnListing(it.getString("uri"), it.getString("cid"), it.getJSONObject("record"))
}

/** What a member types for the listing in the fixtures. */
internal val typed: OwnDraft = blankDraft() + mapOf(
    OwnField.NAME to "  Fictional Corner Pantry ", OwnField.AREA to "Fictional North Side",
    OwnField.WEBSITE to "https://pantry.example.org", OwnField.PHONE to "312-555-0100",
    OwnField.LATITUDE to "41.9", OwnField.LONGITUDE to "-87,64", OwnField.PRECISION to "2",
    OwnField.HOURS to "Saturdays 9 to 12", OwnField.ELIGIBILITY to "No documents needed")

/** JSON as plain values, so that 2 and 2.0 compare as equal and two spellings of one time do as well. */
internal fun plain(value: Any?): Any? = when (value) {
    is JSONObject -> value.keys().asSequence().map { it as String }.associateWith { plain(value.get(it)) }
    is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
    is Number -> value.toDouble()
    is String -> runCatching { Instant.parse(value) }.getOrDefault(value)
    else -> value
}
