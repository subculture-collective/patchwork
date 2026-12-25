package org.example.patchwork.shell.listingreview

import java.time.Instant
import java.util.UUID
import org.example.patchwork.shell.corrections.CorrectionText
import org.example.patchwork.shell.listing.Hours
import org.example.patchwork.shell.listing.ServiceProfileDecoder
import org.example.patchwork.shell.listing.webLink
import org.example.patchwork.shell.listingeditor.ListingEditorApi
import org.example.patchwork.shell.listingeditor.ListingField
import org.example.patchwork.shell.listingeditor.ListingVersion
import org.example.patchwork.shell.listingeditor.problem
import org.example.patchwork.shell.listingeditor.trimmed
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.moderation.Wire
import org.example.patchwork.shell.moderation.read
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

enum class CorrectionStatus(override val wire: String) : Wire {
    PENDING("pending"), NEEDS_INFORMATION("needs-information"), UNKNOWN("")
}
enum class CorrectionCategory(override val wire: String) : Wire {
    CONTACT("contact"), HOURS("hours"), ACCESS("access"), CLOSURE("closure"), OTHER("other"), UNKNOWN("")
}
enum class ClaimStatus(override val wire: String) : Wire {
    PENDING("pending"), APPROVED("approved"), DENIED("denied"), REVOKED("revoked"), UNKNOWN("")
}
enum class ReviewStatus(override val wire: String) : Wire { PENDING("pending"), REVIEWED("reviewed"), REJECTED("rejected"), UNKNOWN("") }
enum class Conflict(override val wire: String) : Wire { NONE("none"), OPEN("open"), RESOLVED("resolved"), UNKNOWN("") }
enum class CollectorKind(override val wire: String) : Wire { YOU("you"), ACCOUNT("account"), SOURCE("source"), UNKNOWN("") }

/** What a reviewer can decide. */
sealed interface Choice : Wire
enum class CorrectionChoice(override val wire: String) : Choice {
    ASK("needs-information"), APPLY("applied"), DENY("denied"), DUPLICATE("duplicate")
}
enum class ClaimChoice(override val wire: String, val leads: ClaimStatus) : Choice {
    APPROVE("approve", ClaimStatus.APPROVED), DENY("deny", ClaimStatus.DENIED), REVOKE("revoke", ClaimStatus.REVOKED)
}
enum class FactChoice(override val wire: String) : Choice {
    ACCEPT("accept"), REJECT("reject"), FLAG("flag-conflict"), RESOLVE("resolve-conflict"), UNKNOWN("")
}

enum class FactField(override val wire: String) : Wire {
    NAME("name"), DELIVERY("delivery"), HOURS("hours"), SERVICE_AREA("serviceArea"), ELIGIBILITY("eligibility"),
    ELIGIBILITY_NOTES("eligibilityNotes"), COST("cost"), LANGUAGES("languages"), ACCESSIBILITY("accessibility"),
    DOCUMENTS("documents"), APPOINTMENT("appointment"), APPLICATION_URL("applicationUrl"), UNKNOWN("")
}

/**
 * Something in one of the lists. The words in it are other people's: never keep or log them.
 * [version] differs when the server would no longer accept a decision about the older one.
 */
sealed interface Item { val id: String; val version: Any }

/**
 * [changes] are the details a provider sent through a link, in the order of the listing. A blank one was removed.
 * [readable] is false when they also sent something this app does not know.
 */
data class CorrectionItem(override val id: String, val listing: String, val category: CorrectionCategory,
    val explanation: String, val source: String?, val status: CorrectionStatus, val revision: Int, val response: String?,
    val submittedAt: String, val fromProvider: Boolean, val changes: Map<ListingField, String>, val readable: Boolean,
    val recipient: String?, val recipientUrl: String?) : Item {
    override val version get() = revision
    override fun toString() = "CorrectionItem(redacted)"
}

data class ClaimItem(override val id: String, val listing: String, val organization: String, val applicant: String,
    val evidence: String, val status: ClaimStatus, val submittedAt: String, val decidedBy: String?, val reason: String?,
    val manages: Boolean) : Item {
    override val version get() = status
    /** The server refuses the applicant and everyone in their organization. This is the part of that we can tell. */
    fun ownedBy(did: String) = applicant == did || manages
    override fun toString() = "ClaimItem(redacted)"
}

/** [expiresAt] is null when the service was reached from a change of its listing, which does not say it. */
data class ServiceItem(override val id: String, val name: String, val organization: String?, val expiresAt: String?,
    val listing: String?, val listingName: String?) : Item {
    override val version get() = id
}

/** What a source says about one field of a service. */
sealed interface FactValue {
    data class Words(val lines: List<String>) : FactValue
    data class Opening(val hours: Hours) : FactValue
}

/** Who collected a fact. [name] is there for a program or an import; the server does not name another person. */
data class Collector(val kind: CollectorKind, val name: String? = null)

class FactReview(val revision: Int, val choice: FactChoice, val by: String?, val reason: String?, val at: String)

/** [value] is null when this app cannot show it. [review] is the last decision; its states count, not those of the intake. */
data class FactItem(override val id: String, val field: FactField, val value: FactValue?, val sourceName: String,
    val sourceUrl: String, val excerpt: String?, val observedAt: String, val confirmedAt: String?, val expiresAt: String?,
    val status: ReviewStatus, val conflict: Conflict, val review: FactReview?, val current: Boolean,
    val collector: Collector) : Item {
    override val version get() = review?.revision ?: 0
    /** The server refuses a decision by the person who collected the fact. */
    val own get() = collector.kind == CollectorKind.YOU
    override fun toString() = "FactItem(redacted)"
}

enum class FactRefusal { UNCHANGED, CONFLICT_OPEN, NOT_CONFIRMED, NOT_CURRENT, NO_CONFLICT }

/** Why the server would refuse [choice] at [now], as `directoryReviewTransition` decides there. Null when it is possible. */
fun FactItem.refusal(choice: FactChoice, now: Instant): FactRefusal? {
    fun time(value: String) = runCatching { Instant.parse(value) }.getOrNull()
    return when (choice) {
        FactChoice.ACCEPT -> when {
            status == ReviewStatus.REVIEWED -> FactRefusal.UNCHANGED
            conflict == Conflict.OPEN -> FactRefusal.CONFLICT_OPEN
            confirmedAt == null || expiresAt == null -> FactRefusal.NOT_CONFIRMED
            time(confirmedAt)?.isAfter(now) != false || time(expiresAt)?.isAfter(now) != true -> FactRefusal.NOT_CURRENT
            else -> null
        }
        FactChoice.REJECT -> FactRefusal.UNCHANGED.takeIf { status == ReviewStatus.REJECTED }
        FactChoice.FLAG -> FactRefusal.UNCHANGED.takeIf { conflict == Conflict.OPEN }
        FactChoice.RESOLVE -> FactRefusal.NO_CONFLICT.takeIf { conflict != Conflict.OPEN }
        FactChoice.UNKNOWN -> FactRefusal.UNCHANGED
    }
}

/** What [did] can decide now. Nothing about a state or value from a newer server, which this app would misread. */
fun Item.choices(did: String, now: Instant): List<Choice> = when (this) {
    is CorrectionItem -> when {
        status == CorrectionStatus.UNKNOWN -> emptyList()
        // Applying would silently leave out the part this app cannot show.
        else -> CorrectionChoice.entries.filter { readable || it != CorrectionChoice.APPLY }
    }
    is ClaimItem -> when {
        ownedBy(did) -> emptyList()
        status == ClaimStatus.PENDING -> listOf(ClaimChoice.APPROVE, ClaimChoice.DENY)
        status == ClaimStatus.APPROVED -> listOf(ClaimChoice.REVOKE)
        else -> emptyList()
    }
    is FactItem -> if (own || value == null || status == ReviewStatus.UNKNOWN || conflict == Conflict.UNKNOWN) emptyList()
        else FactChoice.entries.filter { refusal(it, now) == null }
    is ServiceItem -> emptyList()
    is SourceItem -> if (status != SourceStatus.PENDING || kind == SourceKind.UNKNOWN) emptyList()
        else SourceChoice.entries.filter { it != SourceChoice.APPLY || contact.isNotEmpty() }
    // The server would take a person's decision about their own case, so this rule is the app's.
    is EvidenceItem -> if (applicant == did) emptyList() else possible()
}

val Item.reasonLength get() = if (this is EvidenceItem) 1..2000 else 10..2000

/** What an applied correction changes. A provider's changes go together; otherwise it is the one [field]. */
data class Change(val listing: ListingVersion? = null, val loading: Boolean = false, val failure: String? = null,
    val field: ListingField = ListingField.NAME, val values: Map<ListingField, String> = emptyMap(), val source: String = "") {
    override fun toString() = "Change(redacted)"

    fun fields(item: CorrectionItem): List<ListingField> = item.changes.keys.toList().ifEmpty { listOf(field) }
    fun sourceValid(item: CorrectionItem) = CorrectionText(source = source).sourceValid && (item.fromProvider || source.isNotBlank())
    fun valid(field: ListingField) = values[field].orEmpty().let { field.problem(it) == null && it.trimmed().length <= MAX_LINK }
    fun complete(item: CorrectionItem) = listing != null && !loading && sourceValid(item) &&
        fields(item).all(::valid) &&
        // Only a provider can say that their phone number is gone.
        (item.changes.isNotEmpty() || values[field].orEmpty().isNotBlank())

    /** The website and phone number are one value to the server, so the one that stays is sent as it is published. */
    fun patch(item: CorrectionItem): JSONObject {
        val fields = fields(item)
        fun value(field: ListingField) = (if (field in fields) values[field] else listing?.details?.get(field)).orEmpty().trimmed()
        return JSONObject().apply {
            mapOf(ListingField.NAME to "name", ListingField.HOURS to "openHours", ListingField.REQUIREMENTS to "eligibilityNotes")
                .forEach { (field, key) -> if (field in fields) put(key, value(field)) }
            if (ListingField.WEBSITE in fields || ListingField.PHONE in fields) put("contact",
                JSONObject().put("url", value(ListingField.WEBSITE)).apply {
                    value(ListingField.PHONE).takeIf { it.isNotEmpty() }?.let { put("phone", it) }
                })
        }
    }

    private companion object { const val MAX_LINK = 2000 }
}

/** One confirmed decision about [item] as the reviewer saw it. It never changes, so it can be sent again. */
class Decision(val item: Item, val choice: Choice, reason: String, change: Change = Change()) {
    val key = UUID.randomUUID().toString()
    val reason = reason.trimmed()
    internal val path: Pair<String, String>
    internal val body: JSONObject

    init {
        when (item) {
            is CorrectionItem -> {
                path = "POST" to "/resource-corrections/review"
                body = JSONObject().put("id", item.id).put("revision", item.revision).put("action", choice.wire)
                    .put("response", this.reason)
                if (choice == CorrectionChoice.APPLY) {
                    body.put("patch", change.patch(item)).put("expectedUpdatedAt", change.listing!!.updatedAt)
                    change.source.trimmed().takeIf { it.isNotEmpty() }?.let { body.put("sourceUrl", it) }
                }
            }
            is ClaimItem -> {
                path = "PUT" to "/organizations/resource-claims/decision"
                body = JSONObject().put("claimId", item.id).put("action", choice.wire).put("reason", this.reason)
            }
            is FactItem -> {
                path = "POST" to "/admin/source-refresh/directory-evidence/decisions"
                body = JSONObject().put("assertionId", item.id).put("decision", choice.wire)
                    .put("expectedRevision", item.version).put("reason", this.reason)
            }
            is SourceItem -> {
                path = "POST" to "/admin/source-refresh/candidates/${choice.wire}"
                body = JSONObject().put("candidateId", item.id)
                // The server compares the listing itself before it applies a change, and takes no reason for that.
                if (choice == SourceChoice.DISMISS) body.put("expectedUpdatedAt", item.version).put("reason", this.reason)
            }
            is EvidenceItem -> item.request(choice, this.reason).let { (route, wanted) ->
                path = "POST" to route
                body = wanted
            }
            is ServiceItem -> error("A service is decided one fact at a time")
        }
    }

    override fun toString() = "Decision(redacted)"
}

/** What became of a decision whose answer was lost. */
enum class Outcome { RECORDED, NOT_RECORDED, UNSURE }

/** Compares this decision by [did] with the item as it is [now]. Null while the item is as it was. */
fun Decision.outcome(now: Item?, did: String): Outcome? = when {
    // A decided correction or source change leaves the list, and no route says who decided it.
    now == null -> Outcome.UNSURE
    now.version == item.version -> null
    item is CorrectionItem && now is CorrectionItem -> when {
        now.revision != item.revision + 1 -> Outcome.UNSURE
        choice == CorrectionChoice.ASK && now.status == CorrectionStatus.NEEDS_INFORMATION && now.response == reason -> Outcome.RECORDED
        else -> Outcome.NOT_RECORDED
    }
    item is ClaimItem && now is ClaimItem -> when {
        now.status == (choice as ClaimChoice).leads -> if (now.decidedBy == did && now.reason == reason) Outcome.RECORDED else Outcome.NOT_RECORDED
        // It may have been approved by this decision and revoked since.
        choice == ClaimChoice.APPROVE && now.status == ClaimStatus.REVOKED -> Outcome.UNSURE
        else -> Outcome.NOT_RECORDED
    }
    now is FactItem -> when {
        now.version != (item.version as Int) + 1 -> Outcome.UNSURE
        now.review?.by == did && now.review.choice == choice && now.review.reason == reason -> Outcome.RECORDED
        else -> Outcome.NOT_RECORDED
    }
    else -> Outcome.UNSURE
}

/** One answer of a list. [cursor] asks for what follows, where a list has one. */
class Page<T : Item>(val items: List<T>, val page: Int = 1, val hasNext: Boolean = false, val cursor: String? = null)

/** What listing reviewers read and decide. The server checks the role and the independence on every call. Every call blocks. */
class ListingReviewApi(private val api: MemberApi) {
    private val listings = ListingEditorApi(api)

    fun corrections(page: Int): Page<CorrectionItem> = api.get("/resource-corrections/review", mapOf("page" to "$page")).let {
        decoded { Page(it.getJSONArray("items").rows(::correction), it.getInt("page"), it.getBoolean("hasNextPage")) }
    }

    /** Reads the correction again. Decisions only move it to an earlier page than [page]. Null when it left the list. */
    fun correction(id: String, page: Int): CorrectionItem? =
        (page downTo 1).firstNotNullOfOrNull { corrections(it).items.find { item -> item.id == id } }

    /** The newest 200 claims. Anyone else is sent only their own, which are not for this screen. */
    fun claims(): Page<ClaimItem> = whole("/organizations/resource-claims") {
        if (!it.getBoolean("reviewer")) throw MemberFailure("REVIEWER_REQUIRED", 403)
        Page(it.getJSONArray("claims").rows(::claim))
    }

    /** Open applications, and approvals that end soon. */
    fun applications(): Page<ApplicationItem> = whole("/verification/review") { Page(applicationItems(it)) }
    fun appeals(): Page<AppealItem> = whole("/verification/review") { Page(it.getJSONArray("appeals").rows(::appealItem)) }

    /** The requests without their addresses, which this app reads only for the one that is open. */
    fun addresses(): Page<AddressItem> = whole(ADDRESSES) { Page(it.getJSONArray("requests").rows { row -> addressItem(row, false) }) }
    fun address(id: String): AddressItem? = whole(ADDRESSES) { all ->
        all.getJSONArray("requests").objects().find { it.getString("id") == id }?.let { addressItem(it, true) }
    }

    // These come without pages, so the answer can be larger than others.
    private fun <T> whole(path: String, read: (JSONObject) -> T): T =
        api.download(path).let { raw -> decoded { read(JSONObject(String(raw, Charsets.UTF_8))) } }

    fun services(decided: Boolean, after: String?): Page<ServiceItem> =
        api.get("/admin/source-refresh/directory-evidence/services",
            mapOf("status" to if (decided) "resolved" else "pending") + listOfNotNull(after?.let { "after" to it })).let {
            decoded { Page(it.getJSONArray("items").rows(::service), cursor = it.textOrNull("nextCursor")) }
        }

    /** Everything recorded about a service, because sources can only be compared when all of them are there. */
    fun evidence(serviceId: String): Page<FactItem> {
        val facts = mutableListOf<FactItem>()
        var after: String? = null
        do {
            val body = JSONObject().put("subjectType", "service").put("subjectId", serviceId)
            after?.let { body.put("after", it) }
            val answer = api.send("POST", "/admin/source-refresh/directory-evidence", body, UUID.randomUUID().toString())
            val next = decoded {
                facts += answer.getJSONArray("items").rows(::fact)
                answer.textOrNull("nextCursor")
            }
            if (next != null && next == after) throw MemberFailure("INVALID_RESPONSE")
            after = next
        } while (after != null)
        return Page(facts)
    }

    /** One page of the changes found in public sources, the oldest first. There can be thousands. */
    fun sources(decided: Boolean, page: Int): Page<SourceItem> = api.get("/admin/source-refresh/candidates",
        mapOf("status" to if (decided) "resolved" else "pending", "page" to "$page")).let {
        decoded { Page(it.getJSONArray("items").rows(::sourceItem), it.getInt("page"), it.getBoolean("hasNextPage")) }
    }

    /**
     * Reads [seen] again. Decisions move what is pending to an earlier page than [page], and what is decided to a later
     * one. The list is in order, so this stops where the item would be. Null when it left the list.
     */
    fun source(seen: SourceItem, decided: Boolean, page: Int): SourceItem? {
        var at = page
        while (true) {
            val answer = sources(decided, at)
            answer.items.find { it.id == seen.id }?.let { return it }
            val passed = if (decided) !answer.hasNext || answer.items.lastOrNull()?.comesAfter(seen) == true
                else at == 1 || answer.items.firstOrNull()?.comesAfter(seen) == false
            if (passed) return null
            at += if (decided) 1 else -1
        }
    }

    /** The listing as published now, which an applied correction has to name. */
    fun listing(uri: String): ListingVersion = listings.read(uri)

    fun decide(decision: Decision) {
        val (method, path) = decision.path
        val answer = api.send(method, path, decision.body, decision.key)
        decoded {
            when (decision.item) {
                is CorrectionItem -> if (!answer.getBoolean("updated")) throw MemberFailure("INVALID_RESPONSE")
                is ClaimItem -> answer.getString("status")
                is SourceItem -> if (!answer.getBoolean(if (decision.choice == SourceChoice.APPLY) "applied" else "updated"))
                    throw MemberFailure("INVALID_RESPONSE")
                is EvidenceItem -> {
                    val state = decision.item.stateIn(answer)
                    if (state == (decision.choice as EvidenceChoice).leads) return@decoded
                    // An approval without the two verifications it needs is recorded as this instead.
                    if (decision.item is AddressItem && state == AddressStatus.QUARANTINED.wire) throw MemberFailure(ADDRESS_HELD, 200)
                    throw MemberFailure("INVALID_RESPONSE")
                }
                else -> answer.getJSONObject("review")
            }
        }
    }

    private fun correction(row: JSONObject): CorrectionItem {
        val answer = row.optJSONObject("provider_answer")
        val patch = answer?.optJSONObject("patch")
        val contact = patch?.optJSONObject("contact")
        val link = row.optJSONObject("provider_link")
        val changes = buildMap {
            patch?.textOrNull("name")?.let { put(ListingField.NAME, it) }
            patch?.textOrNull("openHours")?.let { put(ListingField.HOURS, it) }
            patch?.textOrNull("eligibilityNotes")?.let { put(ListingField.REQUIREMENTS, it) }
            contact?.let {
                put(ListingField.WEBSITE, it.getString("url"))
                put(ListingField.PHONE, it.textOrNull("phone").orEmpty())
            }
        }
        return CorrectionItem(row.getString("id"), row.getString("resource_uri"), read(row.optString("category")),
            row.getString("explanation"), row.textOrNull("source_url"), read(row.optString("status")), row.getInt("revision"),
            row.textOrNull("response"), row.getString("submitted_at"), answer != null, changes,
            (patch?.only("name", "openHours", "eligibilityNotes", "contact") ?: true) && (contact?.only("url", "phone") ?: true), link?.textOrNull("recipient"),
            link?.textOrNull("recipientUrl"))
    }

    private fun claim(row: JSONObject) = ClaimItem(row.getString("claim_id"), row.getString("resource_uri"),
        row.getString("organization_name"), row.getString("applicant_did"), row.getString("evidence"), read(row.optString("status")),
        row.getString("submitted_at"), row.textOrNull("decided_by_did"), row.textOrNull("decision_reason"), row.getBoolean("can_edit"))

    private fun service(row: JSONObject): ServiceItem {
        val listing = row.optJSONObject("listing")
        return ServiceItem(row.getString("id"), row.getString("name"), row.textOrNull("organizationName"), row.getString("expiresAt"),
            listing?.getString("resourceUri"), listing?.textOrNull("name"))
    }

    private fun fact(row: JSONObject): FactItem {
        val assertion = row.getJSONObject("assertion")
        val evidence = assertion.getJSONObject("evidence")
        val review = row.optJSONObject("review")
        val states = review ?: evidence
        val field = read<FactField>(assertion.optString("field"))
        return FactItem(assertion.getString("id"), field, factValue(field, assertion.opt("value")), evidence.getString("sourceName"),
            evidence.getString("sourceUrl"), evidence.textOrNull("excerpt"), evidence.getString("observedAt"),
            evidence.textOrNull("confirmedAt"), evidence.textOrNull("expiresAt"), read(states.optString("reviewState")),
            read(states.optString("conflictState")), review?.let {
                FactReview(it.getInt("revision"), read(it.optString("decision")), it.textOrNull("reviewerDid"), it.textOrNull("reason"),
                    it.getString("decidedAt"))
            }, row.getBoolean("current"), row.optJSONObject("collectedBy").let {
                Collector(read(it?.optString("kind").orEmpty()), it?.textOrNull("name"))
            })
    }

    private fun factValue(field: FactField, value: Any?): FactValue? {
        fun <T> each(read: (Any?) -> T?): List<T>? = (value as? JSONArray)?.let { array ->
            List(array.length()) { read(array.get(it)) }.let { all -> all.filterNotNull().takeIf { it.size == all.size } }
        }
        val words: List<String>? = when (field) {
            FactField.HOURS -> return ServiceProfileDecoder.hours(value as? JSONObject)?.takeIf { it.zone != null }?.let(FactValue::Opening)
            FactField.UNKNOWN -> null
            FactField.LANGUAGES, FactField.ACCESSIBILITY, FactField.DOCUMENTS -> each { it as? String }
            FactField.ELIGIBILITY -> each { (it as? JSONObject)?.textOrNull("description") }
            FactField.DELIVERY -> (value as? String)?.takeIf { it in setOf("in-person", "remote", "hybrid") }?.let(::listOf)
            FactField.APPOINTMENT -> (value as? String)?.takeIf { it in setOf("required", "recommended", "walk-in") }?.let(::listOf)
            FactField.APPLICATION_URL -> (value as? String)?.takeIf { webLink(it) != null }?.let(::listOf)
            else -> (value as? String)?.let(::listOf)
        }
        return words?.let(FactValue::Words)
    }

    private fun JSONObject.only(vararg keys: String) = keys().asSequence().all { it in keys }

    private fun JSONObject.textOrNull(key: String) = if (isNull(key)) null else getString(key)

    private fun <T> JSONArray.rows(read: (JSONObject) -> T): List<T> = List(length()) { read(getJSONObject(it)) }

    // A parser's message can quote the response, so none of it is kept.
    private fun <T> decoded(read: () -> T): T = try { read() } catch (_: JSONException) { throw MemberFailure("INVALID_RESPONSE") }

    internal companion object {
        const val ADDRESS_HELD = "EXACT_ADDRESS_HELD"
        private const val ADDRESSES = "/verification/exact-address/review"
    }
}
