package org.example.patchwork.shell.listingeditor

import androidx.annotation.StringRes
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import org.example.patchwork.shell.R
import org.example.patchwork.shell.listing.AnswerKind
import org.example.patchwork.shell.listing.FactKey
import org.example.patchwork.shell.listing.Operator
import org.example.patchwork.shell.listing.Question
import org.example.patchwork.shell.listing.ServiceProfileDecoder
import org.example.patchwork.shell.listing.webLink
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

// The form's copy of packages/shared/src/resource-profile.ts. Each part remembers the JSON it came from, and only a
// part the steward changed is written again, so whatever the form does not show is sent back as it was published.

enum class PartKind { TEXT, LIST, CHOICE, LINK }

/** A part of a service with one value. [limit] is in characters, for a list on each line. */
enum class ServiceField(val wire: String, val kind: PartKind, @StringRes val label: Int, val limit: Int = 0,
    val choices: List<String> = emptyList()) {
    SERVICE_AREA("serviceArea", PartKind.TEXT, R.string.services_field_service_area, 1000),
    REQUIREMENTS("eligibilityNotes", PartKind.TEXT, R.string.services_field_requirements, 1000),
    COST("cost", PartKind.TEXT, R.string.services_field_cost, 500),
    LANGUAGES("languages", PartKind.LIST, R.string.services_field_languages, 80),
    ACCESSIBILITY("accessibility", PartKind.LIST, R.string.services_field_accessibility, 160),
    DOCUMENTS("documents", PartKind.LIST, R.string.services_field_documents, 200),
    DELIVERY("delivery", PartKind.CHOICE, R.string.services_field_delivery,
        choices = listOf("in-person", "remote", "hybrid")),
    APPOINTMENT("appointment", PartKind.CHOICE, R.string.services_field_appointment,
        choices = listOf("required", "recommended", "walk-in")),
    APPLICATION("applicationUrl", PartKind.LINK, R.string.service_editor_application)
}

const val MAX_SERVICES = 50
const val MAX_WEEKLY = 28
const val MAX_DATES = 100
const val MAX_INTERVALS = 8
const val MAX_RULES = 30
private const val MAX_LINES = 30
private const val MAX_SERVICE_NAME = 160
private const val MAX_ORGANIZATION = 200
private const val MAX_DESCRIPTION = 500

/** Times as typed, on a 24-hour clock where the service is. They are never moved to the phone's time zone. */
data class IntervalDraft(val start: String = "", val end: String = "")

/** [day] counts from Sunday, which is 0. */
data class WeeklyDraft(val day: Int, val hours: IntervalDraft)

/** A date with no intervals is a closure. */
data class DateDraft(val date: String = "", val intervals: List<IntervalDraft> = emptyList())

data class HoursDraft(val zone: String = "", val weekly: List<WeeklyDraft> = emptyList(),
    val dates: List<DateDraft> = emptyList())

data class RuleDraft(val question: Question, val operator: Operator, val value: String, val description: String)

/** [draft] is null for a rule this app cannot read, and [raw] is null for one added here. */
data class RuleEntry(val draft: RuleDraft?, val raw: String? = null)

data class ServiceDraft(
    val id: String,
    /** The published JSON this came from, or nothing for a service added here. */
    val raw: String?,
    val name: String = "",
    val values: Map<ServiceField, String> = emptyMap(),
    val hours: HoursDraft? = null,
    val rules: List<RuleEntry> = emptyList(),
    /** Parts this app cannot read. They are not offered for editing. */
    val locked: Set<ServiceField> = emptySet(),
    val hoursLocked: Boolean = false,
    val rulesLocked: Boolean = false,
    /** Set when some of the service cannot be shown, so the steward cannot say they checked all of it. */
    val partlyUnread: Boolean = false,
    /** An entry that is not a service this app understands. It is kept whole. */
    val opaque: Boolean = false,
    val reconfirm: Boolean = false
) {
    val isNew: Boolean get() = raw == null
}

fun newService() = ServiceDraft(UUID.randomUUID().toString(), null)

val newWeekly = WeeklyDraft(1, IntervalDraft("09:00", "17:00"))

val newRule = RuleEntry(RuleDraft(Question.AGE_YEARS, Operator.AT_LEAST, "18", ""))

/** A new question starts over, as on the web. */
fun RuleDraft.about(question: Question) = copy(question = question, operator = Operator.EQUALS, value = when (question.kind) {
    AnswerKind.NUMBER -> "0"
    AnswerKind.STATE -> ""
    AnswerKind.YES_NO -> "false"
})

/** Who a changed detail is said to come from, and the time it is stamped with until the server sets its own. */
data class Source(val url: String, val name: String, val stamp: Instant)

data class ServicesDraft(val organization: String = "", val services: List<ServiceDraft> = emptyList()) {
    override fun toString() = "ServicesDraft(redacted)"

    companion object {
        /** Null for a profile this app cannot edit without losing some of it. */
        fun of(profile: String?): ServicesDraft? {
            if (profile == null) return ServicesDraft()
            return runCatching {
                val json = JSONObject(profile)
                require(json.opt("version") == 1)
                val organization = if (json.has("organizationName")) json.get("organizationName") as String else ""
                val services = json.getJSONArray("services")
                ServicesDraft(organization, (0 until services.length()).map { serviceDraft(services.get(it), it) })
            }.getOrNull()
        }
    }
}

private fun JSONArray.items(): List<Any> = (0 until length()).map { get(it) }

private fun jsonText(value: Any): String = if (value is String) JSONObject.quote(value) else value.toString()

private fun parsed(text: String): Any = JSONTokener(text).nextValue()

private fun timeText(minutes: Int) = "%02d:%02d".format(Locale.ROOT, minutes / 60, minutes % 60)

private fun serviceDraft(value: Any, index: Int): ServiceDraft {
    val json = value as? JSONObject
    val id = json?.opt("id") as? String
    val name = json?.opt("name") as? String
    if (json == null || id == null || name == null) {
        return ServiceDraft("#$index", jsonText(value), name.orEmpty(), partlyUnread = true, opaque = true)
    }
    val decoded = ServiceProfileDecoder.service(json)
    // A key beside the value and its evidence could qualify it, so such a part is left alone.
    fun assertion(key: String) = json.optJSONObject(key)
        ?.takeIf { part -> part.keys().asSequence().all { it == "value" || it == "evidence" } }
    fun published(field: ServiceField) = !json.isNull(field.wire)
    val locked = ServiceField.entries.filter { field ->
        val read = if (field.kind == PartKind.LINK) decoded.application?.values
            else decoded.facts[FactKey.entries.first { it.wire == field.wire }]?.values
        published(field) && (assertion(field.wire) == null || read == null)
    }.toSet()
    val values = ServiceField.entries.filter { published(it) && it !in locked }.associateWith { field ->
        val part = json.getJSONObject(field.wire)
        if (field.kind == PartKind.LIST) part.getJSONArray("value").items().joinToString("\n") { it as String }
        else part.getString("value")
    }
    val hours = decoded.hours?.value?.takeIf { hours ->
        hours.zone != null && assertion("hours") != null &&
            hours.exceptions.size == json.getJSONObject("hours").getJSONObject("value").getJSONArray("exceptions").length()
    }?.let { hours ->
        HoursDraft(hours.zoneName,
            hours.weekly.map { WeeklyDraft(it.day, IntervalDraft(timeText(it.interval.start), timeText(it.interval.end))) },
            hours.exceptions.map { (date, intervals) ->
                DateDraft(date.toString(), intervals.map { IntervalDraft(timeText(it.start), timeText(it.end)) })
            })
    }
    val rules = json.optJSONArray("eligibility")?.items().orEmpty().mapIndexed { at, rule ->
        val test = decoded.rules[at].test
        val description = (rule as? JSONObject)?.opt("description") as? String
        RuleEntry(if (test == null || description == null) null else RuleDraft(test.question, test.operator,
            (test.value as? Double)?.let { BigDecimal.valueOf(it).stripTrailingZeros().toPlainString() }
                ?: test.value.toString(), description), jsonText(rule))
    }
    val hoursLocked = !json.isNull("hours") && hours == null
    val rulesLocked = !json.isNull("eligibility") && json.optJSONArray("eligibility") == null
    return ServiceDraft(id, json.toString(), name, values, hours, rules, locked, hoursLocked, rulesLocked,
        partlyUnread = decoded.incomplete || locked.isNotEmpty() || hoursLocked || rulesLocked ||
            rules.any { it.draft == null })
}

/** The service as it was read, to tell which of its parts the steward changed. */
private fun ServiceDraft.before(): ServiceDraft? = raw?.let { serviceDraft(parsed(it), 0) }

/** Minutes after midnight for "9:30", "0930" or "09:30", up to "24:00". */
internal fun minutes(text: String): Int? {
    val (hour, minute) = Regex("([0-9]{1,2}):?([0-9]{2})").matchEntire(text.trimmed())?.destructured ?: return null
    return (hour.toInt() * 60 + minute.toInt()).takeIf { minute.toInt() < 60 && it <= 1440 }
}

/** A closing time of 00:00 is the midnight that ends the day, as on the web. */
internal fun closingMinutes(text: String): Int? = minutes(text)?.let { if (it == 0) 1440 else it }

/** A date typed as 2026-11-23 or 20261123, in the server's form, or nothing when there is no such day. */
internal fun isoDate(text: String): String? {
    val (year, month, day) = Regex("([0-9]{4})-?([0-9]{2})-?([0-9]{2})").matchEntire(text.trimmed())?.destructured
        ?: return null
    return runCatching { LocalDate.of(year.toInt(), month.toInt(), day.toInt()).toString() }.getOrNull()
}

private fun lines(text: String) = text.split("\n").map { it.trimmed() }.filter { it.isNotEmpty() }

private fun webAddress(value: String) = (value.startsWith("http://") || value.startsWith("https://")) && webLink(value) != null

private fun Source.evidence() = JSONObject().put("sourceUrl", url).put("sourceName", name)
    .put("confirmedAt", stamp.toString()).put("expiresAt", stamp.plus(30, ChronoUnit.DAYS).toString())
    .put("reviewStatus", "reviewed")

private fun IntervalDraft.json() = JSONObject().put("start", minutes(start)).put("end", closingMinutes(end))

private fun HoursDraft.json() = JSONObject().put("timezone", zone.trimmed())
    .put("weekly", JSONArray(weekly.map { it.hours.json().put("day", it.day) }))
    .put("exceptions", JSONArray(dates.map {
        JSONObject().put("date", isoDate(it.date)).put("intervals", JSONArray(it.intervals.map(IntervalDraft::json)))
    }))

private fun RuleDraft.answer(): Any? = question.answer(value.trimmed())

private fun RuleEntry.published(): RuleDraft? = raw?.let { text ->
    serviceDraft(JSONObject().put("id", "rule").put("name", "rule").put("eligibility", JSONArray().put(parsed(text))), 0)
        .rules.single().draft
}

private fun RuleEntry.json(source: Source): Any {
    val rule = draft
    if (rule == null || (raw != null && rule == published())) return parsed(raw!!)
    val value = when (val answer = rule.answer()) {
        is Double -> if (answer % 1.0 == 0.0 && answer < 1e15) answer.toLong() else answer
        else -> answer
    }
    return JSONObject().put("question", rule.question.wire).put("operator", rule.operator.wire).put("value", value)
        .put("description", rule.description.trimmed()).put("evidence", source.evidence())
}

private fun ServiceDraft.json(source: Source): Any {
    if (opaque) return parsed(raw!!)
    val was = before()
    val json = raw?.let { JSONObject(it) } ?: JSONObject().put("id", id).put("eligibility", JSONArray())
    fun assert(key: String, value: Any?) {
        if (value == null) json.remove(key)
        else json.put(key, JSONObject().put("value", value).put("evidence", source.evidence()))
    }
    if (name != was?.name) json.put("name", name.trimmed())
    ServiceField.entries.forEach { field ->
        val typed = values[field].orEmpty()
        if (field in locked || typed == was?.values?.get(field).orEmpty()) return@forEach
        assert(field.wire, when {
            typed.trimmed().isEmpty() -> null
            field.kind == PartKind.LIST -> JSONArray(lines(typed))
            else -> typed.trimmed()
        })
    }
    if (!hoursLocked && hours != was?.hours) assert("hours", hours?.json())
    if (!rulesLocked && (rules.isNotEmpty() || json.has("eligibility"))) {
        json.put("eligibility", JSONArray(rules.map { it.json(source) }))
    }
    return json
}

/** The profile to send: [published] with the steward's changes written into it. Ask [problems] first. */
fun ServicesDraft.json(published: String?, source: Source): JSONObject {
    val json = published?.let { JSONObject(it) } ?: JSONObject().put("version", 1)
    if (organization != ServicesDraft.of(published)?.organization.orEmpty()) {
        if (organization.trimmed().isEmpty()) json.remove("organizationName")
        else json.put("organizationName", organization.trimmed())
    }
    return json.put("services", JSONArray(services.map { it.json(source) }))
}

/**
 * Something the server would refuse, at the entry it is in. It answers bad input without saying where, so this has to.
 * [field] ends the control's test tag, [label] and [number] name it, and [limit] completes some messages.
 */
data class ServiceProblem(val service: String?, val field: String, @StringRes val label: Int,
    @StringRes val message: Int, val number: Int = 0, val limit: Int = 0)

/** Only what was changed is checked: the server already took the rest. */
fun ServicesDraft.problems(published: String?): List<ServiceProblem> {
    val found = mutableListOf<ServiceProblem>()
    if (organization != ServicesDraft.of(published)?.organization.orEmpty() && organization.trimmed().length > MAX_ORGANIZATION) {
        found += ServiceProblem(null, "organization", R.string.service_editor_organization,
            R.string.listing_editor_too_long, limit = MAX_ORGANIZATION)
    }
    services.filter { !it.opaque }.forEach { found += it.problems() }
    return found
}

private fun ServiceDraft.problems(): List<ServiceProblem> {
    val was = before()
    val found = mutableListOf<ServiceProblem>()
    fun add(field: String, label: Int, message: Int, number: Int = 0, limit: Int = 0) {
        found += ServiceProblem(id, field, label, message, number, limit)
    }
    if (name != was?.name) when {
        name.trimmed().isEmpty() -> add("name", R.string.service_editor_name, R.string.listing_editor_missing)
        name.trimmed().length > MAX_SERVICE_NAME -> add("name", R.string.service_editor_name,
            R.string.listing_editor_too_long, limit = MAX_SERVICE_NAME)
    }
    ServiceField.entries.forEach { field ->
        val typed = values[field].orEmpty()
        if (field in locked || typed == was?.values?.get(field).orEmpty() || typed.trimmed().isEmpty()) return@forEach
        fun wrong(message: Int, limit: Int = 0) = add(field.wire, field.label, message, limit = limit)
        when (field.kind) {
            PartKind.TEXT -> if (typed.trimmed().length > field.limit) wrong(R.string.listing_editor_too_long, field.limit)
            PartKind.LIST -> lines(typed).let { entries ->
                if (entries.size > MAX_LINES) wrong(R.string.service_editor_too_many_lines, MAX_LINES)
                else if (entries.any { it.length > field.limit }) wrong(R.string.service_editor_line_too_long, field.limit)
            }
            PartKind.LINK -> if (!webAddress(typed.trimmed())) wrong(R.string.listing_editor_not_a_link)
            PartKind.CHOICE -> Unit
        }
    }
    if (hours != null && hours != was?.hours) hours.problems(::add)
    rules.forEachIndexed { index, entry ->
        val rule = entry.draft ?: return@forEachIndexed
        if (entry.raw != null && rule == entry.published()) return@forEachIndexed
        fun wrong(part: String, message: Int, limit: Int = 0) =
            add("rule.$index.$part", R.string.service_editor_requirement, message, index + 1, limit)
        val answer = rule.answer()
        if (answer == null) wrong("value", when (rule.question.kind) {
            AnswerKind.STATE -> R.string.services_invalid_state
            else -> R.string.services_invalid_number
        })
        if (rule.description.trimmed().isEmpty()) wrong("description", R.string.listing_editor_missing)
        else if (rule.description.trimmed().length > MAX_DESCRIPTION) {
            wrong("description", R.string.listing_editor_too_long, MAX_DESCRIPTION)
        }
    }
    return found
}

private fun HoursDraft.problems(add: (String, Int, Int, Int, Int) -> Unit) {
    val name = zone.trimmed()
    if (name.length > 100 || ZoneId.getAvailableZoneIds().none { it.equals(name, ignoreCase = true) }) {
        add("hours.zone", R.string.service_editor_timezone, R.string.service_editor_bad_timezone, 0, 0)
    }
    weekly.forEachIndexed { index, (_, hours) ->
        fun wrong(part: String, message: Int) =
            add("weekly.$index.$part", R.string.service_editor_weekly, message, index + 1, 0)
        val start = minutes(hours.start)?.takeIf { it < 1440 }
        val end = closingMinutes(hours.end)
        if (start == null) wrong("start", R.string.service_editor_bad_time)
        if (end == null) wrong("end", R.string.service_editor_bad_time)
        else if (start == end) wrong("end", R.string.service_editor_same_time)
    }
    val seen = mutableSetOf<String>()
    dates.forEachIndexed { index, entry ->
        fun wrong(part: String, message: Int) =
            add("date.$index.$part", R.string.service_editor_date, message, index + 1, 0)
        val date = isoDate(entry.date)
        if (date == null) wrong("date", R.string.service_editor_bad_date)
        else if (!seen.add(date)) wrong("date", R.string.service_editor_same_date)
        entry.intervals.forEachIndexed { at, hours ->
            val start = minutes(hours.start)
            val end = closingMinutes(hours.end)
            if (start == null) wrong("$at.start", R.string.service_editor_bad_time)
            if (end == null) wrong("$at.end", R.string.service_editor_bad_time)
            else if (start != null && start >= end) wrong("$at.end", R.string.service_editor_backwards)
        }
    }
}

/** Android's JSON has no equality, so values are compared as these. */
private fun plain(value: Any?, without: Set<String>): Any? = when (value) {
    is JSONObject -> value.keys().asSequence().filter { it !in without }.associateWith { plain(value.get(it), without) }
    is JSONArray -> value.items().map { plain(it, without) }
    is Number -> value.toDouble()
    else -> value
}

/** What a confirmation is about: a value and its source, without when or whether it was confirmed. */
private val confirmation = setOf("confirmedAt", "expiresAt", "reviewStatus")

private fun content(assertion: JSONObject): Any? {
    val evidence = assertion.optJSONObject("evidence")
    return listOf(plain(assertion, setOf("evidence")), evidence?.opt("sourceUrl"), evidence?.opt("sourceName"))
}

/**
 * The profile the server will store for [next], worked out as confirmProviderProfile in services/api does: a detail
 * that is new, changed or reconfirmed is confirmed now, and every other one keeps the evidence it had in [previous].
 */
fun confirmedProfile(next: JSONObject, previous: String?, reconfirm: Set<String>, now: Instant): JSONObject {
    val profile = JSONObject(next.toString())
    val published = previous?.let { JSONObject(it) }?.optJSONArray("services")?.items().orEmpty()
        .filterIsInstance<JSONObject>()
    profile.getJSONArray("services").items().filterIsInstance<JSONObject>().forEach { service ->
        val prior = published.firstOrNull { it.opt("id") == service.opt("id") }
        val force = service.opt("id") in reconfirm
        fun settle(assertion: JSONObject, old: JSONObject?) {
            if (!force && old != null && content(assertion) == content(old)) {
                assertion.put("evidence", old.opt("evidence"))
            } else {
                assertion.put("evidence", (assertion.optJSONObject("evidence") ?: JSONObject())
                    .put("reviewStatus", "reviewed").put("confirmedAt", now.toString())
                    .put("expiresAt", now.plus(30, ChronoUnit.DAYS).toString()))
            }
        }
        (ServiceField.entries.map { it.wire } + "hours").forEach { key ->
            service.optJSONObject(key)?.let { settle(it, prior?.optJSONObject(key)) }
        }
        val rules = prior?.optJSONArray("eligibility")?.items().orEmpty().filterIsInstance<JSONObject>()
        service.optJSONArray("eligibility")?.items().orEmpty().filterIsInstance<JSONObject>().forEach { rule ->
            settle(rule, rules.firstOrNull { content(it) == content(rule) })
        }
    }
    return profile
}

/** A service that the steward and someone else both changed. A null side removed it. */
data class Clash(val id: String, val mine: ServiceDraft?, val theirs: ServiceDraft?)

data class Rebase(val draft: ServicesDraft, val clashes: List<Clash>)

/**
 * Carries the steward's changes to [base] over to [theirs], one whole service at a time: a service only one side
 * changed takes that side, and one both changed takes what [keepMine] says. Nothing is merged inside a service.
 * Null when the published details cannot be edited here.
 */
fun rebase(base: String?, mine: ServicesDraft, theirs: String?, keepMine: Map<String, Boolean>): Rebase? {
    val was = ServicesDraft.of(base) ?: return null
    val now = ServicesDraft.of(theirs) ?: return null
    fun byId(draft: ServicesDraft) = draft.services.associateBy { it.id }
    fun said(service: ServiceDraft?) = service?.raw?.let { plain(parsed(it), confirmation) }
    val before = byId(was)
    val kept = byId(mine)
    val published = byId(now)
    val clashes = mutableListOf<Clash>()
    val services = (published.keys + kept.keys + before.keys).mapNotNull { id ->
        val old = before[id]
        val ours = kept[id]
        val other = published[id]
        when {
            ours == old -> other
            said(other) == said(old) -> ours
            ours == null && other == null -> null
            else -> {
                clashes += Clash(id, ours, other)
                if (keepMine[id] == false) other else ours
            }
        }
    }
    return Rebase(ServicesDraft(if (mine.organization == was.organization) now.organization else mine.organization,
        services), clashes)
}
