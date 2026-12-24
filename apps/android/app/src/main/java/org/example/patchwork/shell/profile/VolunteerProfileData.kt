package org.example.patchwork.shell.profile

import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

val CAPABILITIES = listOf("transport", "food-delivery", "translation", "first-aid", "childcare", "other")
val AVAILABILITY = listOf("immediate", "within-24h", "scheduled", "unavailable")

private const val PROFILE_PATH = "/at/volunteer-profile"
private const val MAX_PAGES = 200

/** A public ZIP or county point. It never comes from the device's location. */
data class AreaPoint(val latitude: Double, val longitude: Double)

/** The editing form. Fields the web takes as comma-separated text stay text. */
data class VolunteerForm(
    val displayName: String = "",
    val bio: String = "",
    val capabilities: List<String> = emptyList(),
    val availability: String = "within-24h",
    val skills: String = "",
    val languages: String = "en",
    val areaLabel: String = "",
    val areaPoint: AreaPoint? = null,
    val precisionKm: String = "",
    val noPermanentAddress: Boolean = false,
    val contactEmail: String = "",
    val availabilityWindows: String = "",
)

/** The profile as the server last returned it, including what the form does not show. */
class SavedProfile(val uri: String, val cid: String, val record: JSONObject, val privateProfile: JSONObject?) {
    val form: VolunteerForm = record.optJSONObject("serviceArea").let { area ->
        VolunteerForm(
            displayName = record.getString("displayName"),
            bio = record.optString("bio"),
            capabilities = record.getJSONArray("capabilities").strings(),
            availability = record.getString("availability"),
            skills = record.optJSONArray("skills")?.strings().orEmpty().joinToString(", "),
            languages = record.optJSONArray("languages")?.strings().orEmpty().joinToString(", "),
            areaLabel = area?.getString("areaLabel").orEmpty(),
            areaPoint = area?.takeIf { it.has("latitude") }
                ?.let { AreaPoint(it.getDouble("latitude"), it.getDouble("longitude")) },
            precisionKm = area?.takeIf { it.has("precisionKm") }
                ?.let { it.getDouble("precisionKm").toBigDecimal().stripTrailingZeros().toPlainString() }.orEmpty(),
            noPermanentAddress = area?.getBoolean("noPermanentAddress") ?: false,
            contactEmail = privateProfile?.takeUnless { it.isNull("contactEmail") }?.getString("contactEmail").orEmpty(),
            availabilityWindows = privateProfile?.getJSONArray("availabilityWindows")?.strings().orEmpty().joinToString(", "),
        )
    }
}

private fun JSONArray.strings() = (0 until length()).map { getString(it) }

internal fun JSONObject.copy() = JSONObject(toString())

internal fun <T> decoding(block: () -> T): T =
    try { block() } catch (_: JSONException) { throw MemberFailure("INVALID_RESPONSE") }

fun decodeProfile(body: JSONObject): SavedProfile = decoding {
    // A missing private part must not read as "none", or the next save would replace it with blanks.
    val private = if (body.has("privateProfile") && body.isNull("privateProfile")) null else
        body.getJSONObject("privateProfile").also { it.getJSONObject("matchingPreferences") }
    val record = body.getJSONObject("record")
    record.getString("contactPreference")
    SavedProfile(body.getString("uri"), body.getString("cid"), record, private)
}

fun loadProfile(api: MemberApi, uri: String): SavedProfile? = try {
    decodeProfile(api.get(PROFILE_PATH, mapOf("uri" to uri)))
} catch (failure: MemberFailure) {
    if (failure.code == "NOT_FOUND") null else throw failure
}

/** The server reads a profile only by its address, so find the member's own in the public list, as the web does. */
fun findOwnProfile(api: MemberApi, did: String): SavedProfile? {
    for (page in 1..MAX_PAGES) {
        val body = api.get("/query/volunteers", mapOf("page" to page.toString(), "pageSize" to "50"))
        val own = decoding {
            val results = body.getJSONArray("results")
            (0 until results.length()).map { results.getJSONObject(it) }
                .filter { it.getString("authorDid") == did }.map { it.getString("uri") }
        }
        own.forEach { uri -> loadProfile(api, uri)?.let { return it } }
        if (!decoding { body.getBoolean("hasNextPage") }) return null
    }
    // Never say there is no profile without having looked at all of them.
    throw MemberFailure("INVALID_RESPONSE")
}

enum class ProfileField { NAME, BIO, CAPABILITIES, SKILLS, LANGUAGES, AREA, PRECISION, EMAIL, WINDOWS }

private val languageTag = Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*")
private val email = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")

private fun commaList(value: String) = value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
private fun precision(value: String) = value.trim().replace(',', '.').toDoubleOrNull()

/** What the server would refuse, so the member hears about it before sending. */
fun profileProblems(form: VolunteerForm): Set<ProfileField> = buildSet {
    fun tooMany(value: String) = commaList(value).let { list -> list.size > 50 || list.any { it.length > 64 } }
    val languages = commaList(form.languages)
    if (form.displayName.trim().length !in 1..80) add(ProfileField.NAME)
    if (form.bio.length > 500) add(ProfileField.BIO)
    if (form.capabilities.isEmpty()) add(ProfileField.CAPABILITIES)
    if (tooMany(form.skills)) add(ProfileField.SKILLS)
    if (languages.size > 20 || languages.any { it.length > 35 || !languageTag.matches(it) }) add(ProfileField.LANGUAGES)
    val label = form.areaLabel.trim()
    if (label.length > 120 || (label.isEmpty() && form.noPermanentAddress)) add(ProfileField.AREA)
    val km = precision(form.precisionKm)
    if (label.isNotEmpty() && form.areaPoint != null && (km == null || km !in 1.0..50.0)) add(ProfileField.PRECISION)
    val contact = form.contactEmail.trim()
    if (contact.isNotEmpty() && (contact.length > 254 || !email.matches(contact))) add(ProfileField.EMAIL)
    if (tooMany(form.availabilityWindows)) add(ProfileField.WINDOWS)
}

/**
 * The body that publishes or updates a profile. It names only what a member may set, so it can never
 * carry a role or verification. What the form does not show is sent back as it was loaded.
 */
fun profileRequest(form: VolunteerForm, current: SavedProfile?): JSONObject {
    val profile = JSONObject()
        .put("displayName", form.displayName.trim())
        .put("capabilities", JSONArray(form.capabilities))
        .put("availability", form.availability)
        .put("contactPreference", current?.record?.getString("contactPreference") ?: "chat-only")
    if (form.bio.isNotBlank()) profile.put("bio", form.bio)
    // The server refuses empty lists, so an empty one is left out.
    commaList(form.skills).takeIf { it.isNotEmpty() }?.let { profile.put("skills", JSONArray(it)) }
    commaList(form.languages).takeIf { it.isNotEmpty() }?.let { profile.put("languages", JSONArray(it)) }
    if (form.areaLabel.isNotBlank()) {
        val area = current?.record?.optJSONObject("serviceArea")?.copy() ?: JSONObject()
        listOf("latitude", "longitude", "precisionKm").forEach { area.remove(it) }
        area.put("areaLabel", form.areaLabel.trim()).put("noPermanentAddress", form.noPermanentAddress)
        form.areaPoint?.let {
            area.put("latitude", it.latitude).put("longitude", it.longitude).put("precisionKm", precision(form.precisionKm))
        }
        profile.put("serviceArea", area)
    }
    val private = current?.privateProfile?.copy() ?: JSONObject()
        .put("contactPhone", JSONObject.NULL)
        .put("matchingPreferences", JSONObject().put("preferredCategories", JSONArray(listOf("other")))
            .put("preferredUrgencies", JSONArray(listOf("medium"))).put("maxDistanceKm", 10).put("acceptsLateNight", false))
    private.put("contactEmail", form.contactEmail.trim().ifEmpty { JSONObject.NULL })
        .put("availabilityWindows", JSONArray(commaList(form.availabilityWindows)))
    val body = JSONObject().put("profile", profile).put("privateProfile", private)
    current?.let { body.put("uri", it.uri).put("expectedCid", it.cid) }
    return body
}

fun saveProfile(api: MemberApi, body: JSONObject, create: Boolean, key: String): SavedProfile =
    decodeProfile(api.send(if (create) "POST" else "PUT", PROFILE_PATH, body, key))

fun deleteProfile(api: MemberApi, body: JSONObject, key: String) {
    api.send("DELETE", PROFILE_PATH, body, key)
}
