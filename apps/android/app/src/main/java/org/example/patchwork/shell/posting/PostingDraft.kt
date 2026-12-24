package org.example.patchwork.shell.posting

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import org.example.patchwork.shell.discovery.PostalArea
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
    /** The ZIP to publish, or null when the person chose to show the county of [chosenZip] instead. */
    val postalCode: String?, val chosenZip: String, val timeWindow: Pair<Instant, Instant>?
) {
    override fun toString() = "NormalizedPost(redacted)"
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
        postalCode.takeUnless { countyInstead && area.small }, postalCode, window)
}
