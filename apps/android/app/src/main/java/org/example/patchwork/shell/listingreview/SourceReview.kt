package org.example.patchwork.shell.listingreview

import org.example.patchwork.shell.moderation.Wire
import org.example.patchwork.shell.moderation.read
import org.json.JSONArray
import org.json.JSONObject

enum class SourceKind(override val wire: String) : Wire {
    CONTACT("contact-automation-candidate"), REVIEW("review"), NEW("new-listing-review"), MISSING("missing-review"), UNKNOWN("")
}
enum class SourceStatus(override val wire: String) : Wire {
    PENDING("pending"), APPLIED("applied"), DISMISSED("dismissed"), SUPERSEDED("superseded"), UNKNOWN("")
}
enum class SourceChoice(override val wire: String) : Choice { APPLY("apply-contact"), DISMISS("dismiss") }

const val PHONE_FIELD = "phone"
const val WEBSITE_FIELD = "website"

/**
 * What a public source says about one listing. [now] is the listing when the source was compared and [proposed] is
 * what the source says, by the server's field names. A new listing has no [now], and one that left the source has neither.
 */
data class SourceItem(override val id: String, val listing: String, val kind: SourceKind, val kindSent: String,
    val status: SourceStatus, val changedFields: List<String>, val reasons: List<String>, val now: Map<String, Any>?,
    val proposed: Map<String, Any>?, val sourceName: String, val sourceUrl: String?, val sha256: String, val readAt: String,
    val createdAt: String, override val version: String, val services: List<ServiceItem>, val decisionReason: String?) : Item {
    val name get() = (proposed ?: now)?.get("name") as? String ?: listing.substringAfterLast('/')

    private val differing get() = if (proposed == null) emptyList()
        else (now.orEmpty().keys + proposed.keys).filter { now?.get(it)?.toString() != proposed[it]?.toString() }

    /** Every field to compare: those the server names, and any other that is not the same. */
    val fields get() = (changedFields + differing).distinct()

    /**
     * The fields the server would change on the public listing. Empty when it would refuse, or when this app cannot
     * show every value: it writes the phone number and website of [proposed], and nothing else.
     */
    val contact get() = differing.takeIf { fields ->
        kind == SourceKind.CONTACT && reasons.isEmpty() && now != null && fields.toSet() == changedFields.toSet() && fields.all {
            (it == PHONE_FIELD || it == WEBSITE_FIELD) && (now[it] ?: "") is String && !(proposed?.get(it) as? String).isNullOrBlank()
        }
    }.orEmpty()

    /** The order of the list. Everything one reading of a source found has the same time. */
    fun comesAfter(other: SourceItem) = compareValuesBy(this, other, { it.createdAt }, { it.id }) > 0

    override fun toString() = "SourceItem(redacted)"
}

internal fun sourceItem(row: JSONObject): SourceItem {
    val listing = row.getString("resourceUri")
    val evidence = row.optJSONObject("evidence")
    val after = row.optJSONObject("after")?.values()
    val before = row.optJSONObject("before")?.values()
    val services = row.optJSONArray("services") ?: JSONArray()
    return SourceItem(row.getString("candidateId"), listing, read(row.getString("disposition")), row.getString("disposition"),
        read(row.getString("status")), row.getJSONArray("changedFields").words(), row.getJSONArray("reasons").words(), before, after,
        evidence?.opt("name") as? String ?: row.getString("sourceId"), evidence?.opt("url") as? String, row.getString("rawSha256"),
        row.getString("retrievedAt"), row.getString("createdAt"), row.getString("updatedAt"),
        List(services.length()) { services.getJSONObject(it) }.map {
            ServiceItem(it.getString("id"), it.getString("name"), null, null, listing, (after ?: before)?.get("name") as? String)
        },
        row.optJSONObject("decisionDetails")?.opt("reason") as? String)
}

private fun JSONArray.words() = List(length()) { getString(it) }
private fun JSONObject.values(): Map<String, Any> = keys().asSequence().filterNot(::isNull).associateWith { get(it) }
