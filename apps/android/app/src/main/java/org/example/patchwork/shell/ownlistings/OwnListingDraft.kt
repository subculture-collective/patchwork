package org.example.patchwork.shell.ownlistings

import androidx.annotation.StringRes
import java.math.BigDecimal
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.directoryCategories
import org.example.patchwork.shell.listing.webLink
import org.example.patchwork.shell.listingeditor.trimmed
import org.json.JSONObject

/** The fields of the web's directory form, in its order, with the server's limits on length. */
enum class OwnField(@StringRes val label: Int, val limit: Int? = null) {
    NAME(R.string.own_listings_name, 120),
    CATEGORY(R.string.own_listings_category),
    AREA(R.string.own_listings_area, 120),
    WEBSITE(R.string.own_listings_website),
    PHONE(R.string.own_listings_phone, 32),
    LATITUDE(R.string.own_listings_latitude),
    LONGITUDE(R.string.own_listings_longitude),
    PRECISION(R.string.own_listings_precision),
    HOURS(R.string.own_listings_hours, 200),
    ELIGIBILITY(R.string.own_listings_eligibility, 500),
    STATUS(R.string.own_listings_status)
}

enum class OwnProblem { MISSING, TOO_LONG, NOT_A_LINK, NO_CONTACT, PHONE_LENGTH, LATITUDE, LONGITUDE, PRECISION }

/** The text of each field. A category or a status is the server's word for it. */
typealias OwnDraft = Map<OwnField, String>

internal val operationalStatuses = listOf("open", "limited", "closed", "unknown")

/** A new form, with the web's choices already made. There is no position until someone gives one. */
internal fun blankDraft(): OwnDraft = OwnField.entries.associateWith { "" } +
    mapOf(OwnField.CATEGORY to "food-bank", OwnField.PRECISION to "1", OwnField.STATUS to "open")

internal fun number(value: String): Double? =
    value.trimmed().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }

/** Two decimals are about 1 km, the finest a public position may be. Phone positions are rounded the same way. */
internal fun approximate(coordinate: Double): Double = Math.round(coordinate * 100) / 100.0

/** A number as a field shows it, without trailing zeros. */
internal fun fieldText(value: Double): String = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

/** What stops the form being sent. The server answers bad input without naming a field, so this has to. */
internal fun listingProblems(draft: OwnDraft): Map<OwnField, OwnProblem> {
    fun text(field: OwnField) = draft[field].orEmpty().trimmed()
    val noContact = text(OwnField.WEBSITE).isEmpty() && text(OwnField.PHONE).isEmpty()
    return OwnField.entries.mapNotNull { field ->
        val value = text(field)
        val problem = when (field) {
            OwnField.CATEGORY, OwnField.STATUS -> null
            OwnField.NAME, OwnField.AREA -> if (value.isEmpty()) OwnProblem.MISSING else tooLong(field, value)
            OwnField.HOURS, OwnField.ELIGIBILITY -> tooLong(field, value)
            OwnField.WEBSITE -> when {
                value.isEmpty() -> OwnProblem.NO_CONTACT.takeIf { noContact }
                (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)) &&
                    webLink(value) != null -> null
                else -> OwnProblem.NOT_A_LINK
            }
            OwnField.PHONE -> when {
                value.isEmpty() -> OwnProblem.NO_CONTACT.takeIf { noContact }
                value.length in 7..32 -> null
                else -> OwnProblem.PHONE_LENGTH
            }
            OwnField.LATITUDE -> outside(value, -90.0..90.0, OwnProblem.LATITUDE)
            OwnField.LONGITUDE -> outside(value, -180.0..180.0, OwnProblem.LONGITUDE)
            OwnField.PRECISION -> outside(value, 1.0..50.0, OwnProblem.PRECISION)
        }
        problem?.let { field to it }
    }.toMap()
}

private fun tooLong(field: OwnField, value: String) =
    OwnProblem.TOO_LONG.takeIf { value.length > (field.limit ?: Int.MAX_VALUE) }

private fun outside(value: String, range: ClosedFloatingPointRange<Double>, problem: OwnProblem): OwnProblem? {
    if (value.isEmpty()) return OwnProblem.MISSING
    return problem.takeIf { number(value)?.let { it in range } != true }
}

/**
 * The public record for a draft with no [listingProblems]. A new one, with no [existing] record, is unverified.
 * A change keeps the date and the verification the record has.
 */
internal fun listingRecord(draft: OwnDraft, at: String, existing: JSONObject?): JSONObject {
    fun text(field: OwnField) = draft[field].orEmpty().trimmed()
    fun value(field: OwnField) = requireNotNull(number(text(field)))
    val contact = JSONObject()
    text(OwnField.WEBSITE).takeIf { it.isNotEmpty() }?.let { contact.put("url", it) }
    text(OwnField.PHONE).takeIf { it.isNotEmpty() }?.let { contact.put("phone", it) }
    val record = JSONObject()
        .put("\$type", "app.patchwork.directory.resource").put("version", "1.1.0")
        .put("name", text(OwnField.NAME)).put("category", text(OwnField.CATEGORY))
        .put("serviceArea", text(OwnField.AREA)).put("contact", contact)
        .put("verificationStatus", existing?.optString("verificationStatus")?.ifEmpty { null } ?: "unverified")
        .put("location", JSONObject()
            .put("latitude", approximate(value(OwnField.LATITUDE)))
            .put("longitude", approximate(value(OwnField.LONGITUDE)))
            .put("precisionKm", value(OwnField.PRECISION))
            .put("areaLabel", text(OwnField.AREA)))
    text(OwnField.HOURS).takeIf { it.isNotEmpty() }?.let { record.put("openHours", it) }
    text(OwnField.ELIGIBILITY).takeIf { it.isNotEmpty() }?.let { record.put("eligibilityNotes", it) }
    record.put("operationalStatus", text(OwnField.STATUS))
        .put("createdAt", existing?.optString("createdAt")?.ifEmpty { null } ?: at)
    if (existing != null) record.put("updatedAt", at)
    return record
}

/** The member's record as it is now. A change names [cid], so it cannot overwrite a version nobody saw. */
class OwnListing(val uri: String, val cid: String, val record: JSONObject) {
    /** The record as a form, or null when it holds something this version of the app does not know. */
    val draft: OwnDraft? = run {
        val category = record.optString("category")
        val status = record.optString("operationalStatus").ifEmpty { "unknown" }
        if (category !in directoryCategories || status !in operationalStatuses) return@run null
        val contact = record.optJSONObject("contact")
        val location = record.optJSONObject("location")
        fun coordinate(name: String) =
            location?.optDouble(name)?.takeIf { it.isFinite() }?.let { fieldText(approximate(it)) }.orEmpty()
        mapOf(
            OwnField.NAME to record.optString("name"),
            OwnField.CATEGORY to category,
            OwnField.AREA to record.optString("serviceArea"),
            OwnField.WEBSITE to contact?.optString("url").orEmpty(),
            OwnField.PHONE to contact?.optString("phone").orEmpty(),
            OwnField.LATITUDE to coordinate("latitude"),
            OwnField.LONGITUDE to coordinate("longitude"),
            OwnField.PRECISION to (location?.optDouble("precisionKm")?.takeIf { it.isFinite() }?.let(::fieldText) ?: "1"),
            OwnField.HOURS to record.optString("openHours"),
            OwnField.ELIGIBILITY to record.optString("eligibilityNotes"),
            OwnField.STATUS to status)
    }

    // What someone published is not for logs.
    override fun toString() = "OwnListing(redacted)"
}
