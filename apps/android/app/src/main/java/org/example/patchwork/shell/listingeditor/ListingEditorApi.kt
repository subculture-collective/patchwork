package org.example.patchwork.shell.listingeditor

import androidx.annotation.StringRes
import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.example.patchwork.shell.R
import org.example.patchwork.shell.listing.text
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The public facts the web editor changes, with the server's limits. There is no address among them. */
enum class ListingField(@StringRes val label: Int, val limit: Int?, val required: Boolean = true) {
    NAME(R.string.listing_editor_name, 120),
    HOURS(R.string.listing_editor_hours, 200),
    REQUIREMENTS(R.string.listing_editor_requirements, 500),
    WEBSITE(R.string.listing_editor_website, null),
    PHONE(R.string.listing_editor_phone, 32, required = false)
}

enum class ListingProblem { MISSING, TOO_LONG, NOT_A_LINK }

/** A value as the server reads it, trimmed the way JavaScript trims. */
internal fun String.trimmed() = trim { it.isWhitespace() || Character.isSpaceChar(it) || it == '\uFEFF' }

/** Why the server would refuse [value]. It answers bad input without saying which field, so this has to. */
fun ListingField.problem(value: String): ListingProblem? {
    val text = value.trimmed()
    return when {
        text.isEmpty() -> ListingProblem.MISSING.takeIf { required }
        limit != null && text.length > limit -> ListingProblem.TOO_LONG
        this == ListingField.WEBSITE && !((text.startsWith("http://") || text.startsWith("https://")) &&
            text.toHttpUrlOrNull() != null) -> ListingProblem.NOT_A_LINK
        else -> null
    }
}

/**
 * One listing as published at [updatedAt], which a save has to quote. [profile] is the provider's own service details
 * as sent, [revision] counts their saves, and [sourceUrl] is the public source the listing was imported from.
 * [fromWebsite] is set while the public page shows details a reviewer copied instead.
 */
data class ListingVersion(val details: Map<ListingField, String>, val updatedAt: String, val profile: String? = null,
    val revision: Int = 0, val sourceUrl: String = "", val fromWebsite: Boolean = false) {
    /** Null when this app cannot edit the published service details. */
    val services: ServicesDraft? = ServicesDraft.of(profile)

    /** A changed detail is said to come from the listing, as on the web. The server sets its own dates over ours. */
    fun source(website: String): Source {
        val urls = listOf(details[ListingField.WEBSITE].orEmpty(), sourceUrl, website.trimmed())
        return Source(urls.firstOrNull { ListingField.WEBSITE.problem(it) == null } ?: website.trimmed(),
            details[ListingField.NAME].orEmpty().trimmed().take(160),
            // The same for a retry, so the server sees the same change.
            runCatching { Instant.parse(updatedAt) }.getOrDefault(Instant.EPOCH))
    }

    // A number or a note half typed by a steward has no place in a log.
    override fun toString() = "ListingVersion(redacted)"
}

/** The service details to publish over [revision], and the services the steward says are still current. */
data class ServiceChange(val profile: JSONObject, val revision: Int, val reconfirm: List<String>) {
    override fun toString() = "ServiceChange(redacted)"
}

/** Reading and changing a listing as the signed-in member. Every call blocks. */
class ListingEditorApi(private val api: MemberApi) {
    /** A fresh read of what is published. Nothing else about the listing, its address included, is kept. */
    fun read(uri: String): ListingVersion {
        val response = api.get("/query/directory-resource", mapOf("uri" to uri, "dataset" to "all"))
        return decode {
            val rows = response.getJSONArray("results")
            val row = rows.getJSONObject(0)
            if (rows.length() != 1 || row.getString("uri") != uri) throw MemberFailure("INVALID_RESPONSE")
            val contact = row.optJSONObject("contact")
            val profile = row.opt("serviceProfile")?.takeUnless { it == JSONObject.NULL }?.toString()
            ListingVersion(mapOf(
                ListingField.NAME to row.getString("name"),
                ListingField.HOURS to row.text("openHours"),
                ListingField.REQUIREMENTS to row.text("eligibilityNotes"),
                ListingField.WEBSITE to contact?.text("url").orEmpty(),
                ListingField.PHONE to contact?.text("phone").orEmpty()
            ), row.getString("updatedAt"), profile, row.optInt("serviceProfileRevision", 0),
                row.optJSONObject("publicListing")?.text("sourceUrl").orEmpty(),
                profile == null && !row.isNull("reviewedServiceProfile"))
        }
    }

    /**
     * Publishes [details] over the version from [updatedAt]. With no [services] the service details are left out,
     * so the server keeps them as they are.
     */
    fun save(uri: String, updatedAt: String, details: Map<ListingField, String>, key: String,
        services: ServiceChange? = null) {
        fun value(field: ListingField) = details[field].orEmpty().trimmed()
        val contact = JSONObject().put("url", value(ListingField.WEBSITE))
        value(ListingField.PHONE).takeIf { it.isNotEmpty() }?.let { contact.put("phone", it) }
        val body = JSONObject()
            .put("resourceUri", uri).put("expectedUpdatedAt", updatedAt)
            .put("name", value(ListingField.NAME)).put("openHours", value(ListingField.HOURS))
            .put("eligibilityNotes", value(ListingField.REQUIREMENTS)).put("contact", contact)
        services?.let {
            body.put("serviceProfile", it.profile).put("serviceProfileRevision", it.revision)
                .put("reconfirmServiceIds", JSONArray(it.reconfirm))
        }
        val response = api.send("PUT", "/organizations/public-resource", body, key)
        decode { if (!response.getBoolean("updated")) throw MemberFailure("INVALID_RESPONSE") }
    }

    // A parser's message can quote the response, so none of it is kept.
    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) {
        throw MemberFailure("INVALID_RESPONSE")
    }
}
