package org.example.patchwork.shell.posting

import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import org.example.patchwork.shell.discovery.PostalArea
import org.example.patchwork.shell.listing.Listing
import org.json.JSONObject

// The same fields and limits as the web form's draft, apps/web/src/features/posting-draft.ts.
const val TITLE_MAX = 140
const val DESCRIPTION_MAX = 5000
const val POSTAL_CODE_MAX = 5
const val TAGS_MAX = 1000

enum class AidCategory { FOOD, SHELTER, MEDICAL, TRANSPORT, CHILDCARE, OTHER;
    val wire get() = name.lowercase()
}

/** What the person has typed. Times are local, like the web's `yyyy-MM-ddTHH:mm`, or empty. */
data class PostingDraft(
    val offer: Boolean = false, val title: String = "", val description: String = "",
    val postalCode: String = "", val countyInstead: Boolean = false,
    val category: AidCategory = AidCategory.FOOD, val urgency: Int = 4, val tagsText: String = "",
    val startAt: String = "", val endAt: String = ""
) {
    // Private text must not reach a log through a stray string template.
    override fun toString() = "PostingDraft(redacted)"

    /** Only the fields named here are ever saved. */
    fun json(): JSONObject = JSONObject().put("postType", if (offer) "offer" else "request").put("title", title)
        .put("description", description).put("postalCode", postalCode).put("countyInstead", countyInstead)
        .put("category", category.wire).put("urgency", urgency).put("tagsText", tagsText)
        .put("startAt", startAt).put("endAt", endAt)

    companion object {
        /** Throws for anything this app would not have written. */
        fun decode(json: JSONObject): PostingDraft {
            fun text(name: String, max: Int) = json.getString(name).also { require(it.length <= max) }
            fun time(name: String) = text(name, 40).also { if (it.isNotEmpty()) LocalDateTime.parse(it) }
            val postType = json.getString("postType").also { require(it == "request" || it == "offer") }
            val category = json.getString("category")
            return PostingDraft(postType == "offer", text("title", TITLE_MAX), text("description", DESCRIPTION_MAX),
                text("postalCode", POSTAL_CODE_MAX), json.getBoolean("countyInstead"),
                AidCategory.entries.single { it.wire == category }, json.getInt("urgency").also { require(it in 1..5) },
                text("tagsText", TAGS_MAX), time("startAt"), time("endAt"))
        }
    }
}

enum class PostingIssue { TITLE, DESCRIPTION, LOCATION, UNSUPPORTED_ZIP, TIME_ORDER }

/** A draft that passed the web's rules, normalised the way the web normalises it before publishing. */
data class NormalizedPost(
    val offer: Boolean, val title: String, val description: String, val category: AidCategory,
    val urgency: Int, val accessibilityTags: List<String>,
    /** The ZIP to publish, or null when the person chose to show the county [countyId] instead. */
    val postalCode: String?, val countyId: String, val timeWindow: Pair<Instant, Instant>?
) {
    override fun toString() = "NormalizedPost(redacted)"

    /** The public record has four levels, chosen as urgencyToLexicon does in apps/web/src/posting-form.ts. */
    val publicUrgency get() = when { urgency >= 5 -> "critical"; urgency == 4 -> "high"; urgency == 3 -> "medium"; else -> "low" }

    /**
     * What the public record says, over [current] when editing. The record has no field for
     * accessibility tags or a time window. The area is a ZIP or a county, never a position.
     */
    fun record(at: String, current: JSONObject? = null): JSONObject {
        val record = current?.let { JSONObject(it.toString()) } ?: JSONObject().put("\$type", "app.patchwork.aid.post")
            .put("status", "open").put("createdAt", at).apply { if (offer) put("postType", "offer") }
        val location = JSONObject().put("countryCode", "US")
        if (postalCode == null) location.put("countyId", countyId) else location.put("postalCode", postalCode)
        return record.put("version", if (postalCode == null) "3.0.0" else "2.0.0").put("title", title)
            .put("description", description).put("category", category.wire).put("urgency", publicUrgency)
            .put("location", location).put("updatedAt", at)
    }

    /** Two posts with the same digest publish the same thing. */
    fun digest(): String = MessageDigest.getInstance("SHA-256").digest(
        listOf(offer, title, description, category.wire, publicUrgency, postalCode, countyId.takeIf { postalCode == null })
            .joinToString("\u0000").toByteArray()).joinToString("") { "%02x".format(it) }
}

/**
 * One try at publishing. The server applies [key] once, and only for the same content and time, so a retry
 * must repeat both. [digest] says which content that was. It holds no text of its own.
 */
data class PublishAttempt(val key: String, val at: String, val digest: String) {
    fun json(): JSONObject = JSONObject().put("key", key).put("at", at).put("digest", digest)

    companion object {
        /** Throws for anything this app would not have written. */
        fun decode(json: JSONObject) = PublishAttempt(json.getString("key").also { require(Regex("[a-z0-9-]{1,64}").matches(it)) },
            json.getString("at").also { Instant.parse(it) },
            json.getString("digest").also { require(Regex("[0-9a-f]{64}").matches(it)) })
    }
}

/** What JavaScript's `trim` removes, so both forms agree on what is empty. */
private fun String.webTrim() = trim { it in "\t\n\u000B\u000C\r\uFEFF" || Character.isSpaceChar(it) }

/** Repeats validatePostingDraft in apps/web/src/posting-form.ts. The server still decides. */
fun PostingDraft.check(area: PostalArea?, zone: ZoneId): Pair<List<PostingIssue>, NormalizedPost?> {
    val cleanTitle = title.webTrim()
    val cleanDescription = description.webTrim()
    // Like the web, a time window counts only when both ends are set.
    val window = if (startAt.isEmpty() || endAt.isEmpty()) null else
        LocalDateTime.parse(startAt).atZone(zone).toInstant() to LocalDateTime.parse(endAt).atZone(zone).toInstant()
    val issues = buildList {
        if (cleanTitle.length !in 1..TITLE_MAX) add(PostingIssue.TITLE)
        if (cleanDescription.length !in 1..DESCRIPTION_MAX) add(PostingIssue.DESCRIPTION)
        if (area == null) add(if (postalCode.length == POSTAL_CODE_MAX) PostingIssue.UNSUPPORTED_ZIP else PostingIssue.LOCATION)
        if (window != null && !window.first.isBefore(window.second)) add(PostingIssue.TIME_ORDER)
    }
    if (area == null || issues.isNotEmpty()) return issues to null
    val tags = tagsText.split(",").map { it.webTrim().lowercase() }.filter { it.isNotEmpty() }.take(8).distinct()
    return issues to NormalizedPost(offer, cleanTitle, cleanDescription, category, if (offer) 1 else urgency, tags,
        postalCode.takeUnless { countyInstead && area.small }, area.countyId, window)
}

/** The aid category a kind of listing is mostly about. The person can change it. */
private val listingCategories = mapOf("food-bank" to AidCategory.FOOD, "shelter" to AidCategory.SHELTER, "clinic" to AidCategory.MEDICAL)

/**
 * A request about this listing. Its ZIP is the one searched for, as on the web, or else the one in the
 * listing's published address. The composer drops a ZIP it has no area for.
 */
fun Listing.request(title: String, searchedZip: String) = PostingDraft(title = title.limit(TITLE_MAX),
    category = listingCategories[category] ?: AidCategory.OTHER,
    postalCode = searchedZip.ifEmpty { address?.let { Regex("([0-9]{5})(-[0-9]{4})?$").find(it.street.trim())?.groupValues?.get(1) }.orEmpty() }
        .takeIf { Regex("[0-9]{5}").matches(it) }.orEmpty())
