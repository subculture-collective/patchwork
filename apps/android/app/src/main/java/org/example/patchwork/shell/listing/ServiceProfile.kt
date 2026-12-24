package org.example.patchwork.shell.listing

import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import org.json.JSONArray
import org.json.JSONObject

// The rules of packages/shared/src/resource-profile.ts. The case table in
// packages/mobile-contracts/fixtures/service-details-cases.json runs against both.
// Anything a newer server adds is read as unknown: never as open and never as a pass.

data class Evidence(val sourceName: String, val sourceUrl: String, val confirmedAt: Instant?, val expiresAt: Instant?,
    val reviewed: Boolean) {
    fun currentAt(now: Instant) = reviewed && confirmedAt != null && !confirmedAt.isAfter(now) &&
        expiresAt != null && expiresAt.isAfter(now)
}

/** One published value. [values] is null when this app cannot read it. */
data class Fact(val values: List<String>?, val evidence: Evidence)

/** Minutes after midnight. A weekly interval that ends before it starts runs into the next day. */
data class Interval(val start: Int, val end: Int)

/** [day] counts from Sunday, which is 0. */
data class WeeklyInterval(val day: Int, val interval: Interval)

/** [zone] is null for a time zone this phone does not know. */
data class Hours(val zoneName: String, val zone: ZoneId?, val weekly: List<WeeklyInterval>,
    val exceptions: Map<LocalDate, List<Interval>>)

data class HoursFact(val value: Hours?, val evidence: Evidence)

enum class AnswerKind { NUMBER, STATE, YES_NO }

enum class Question(val wire: String, val kind: AnswerKind) {
    AGE_YEARS("ageYears", AnswerKind.NUMBER), HOUSEHOLD_SIZE("householdSize", AnswerKind.NUMBER),
    ANNUAL_INCOME("annualIncome", AnswerKind.NUMBER), STATE("state", AnswerKind.STATE),
    VETERAN("veteran", AnswerKind.YES_NO), PREGNANT("pregnantOrPostpartum", AnswerKind.YES_NO);

    /** What typed or chosen text means: a Double, a two-letter String or a Boolean. Null is a skipped question. */
    fun answer(text: String): Any? = when (kind) {
        AnswerKind.NUMBER -> text.trim().takeIf { Regex("[0-9]+(\\.[0-9]+)?").matches(it) }?.toDouble()
            ?.takeIf { it.isFinite() }
        AnswerKind.STATE -> text.takeIf { Regex("[A-Za-z]{2}").matches(it) }?.uppercase(java.util.Locale.ROOT)
        AnswerKind.YES_NO -> text.toBooleanStrictOrNull()
    }
}

enum class Operator(val wire: String) { EQUALS("equals"), AT_MOST("at-most"), AT_LEAST("at-least") }

/** What an answer is compared with. */
data class RuleTest(val question: Question, val operator: Operator, val value: Any)

/** [test] is null for a rule this app cannot read. */
data class Rule(val description: String, val test: RuleTest?, val evidence: Evidence)

enum class FactKey(val wire: String) {
    DELIVERY("delivery"), SERVICE_AREA("serviceArea"), ELIGIBILITY_NOTES("eligibilityNotes"), COST("cost"),
    LANGUAGES("languages"), ACCESSIBILITY("accessibility"), DOCUMENTS("documents"), APPOINTMENT("appointment")
}

/**
 * [incomplete] is set when some of what the server published cannot be shown. [moreRequirements] is set
 * when part of that could be a requirement this app does not know about.
 */
data class Service(val id: String, val name: String, val facts: Map<FactKey, Fact> = emptyMap(),
    val hours: HoursFact? = null, val application: Fact? = null, val rules: List<Rule> = emptyList(),
    val incomplete: Boolean = false, val moreRequirements: Boolean = false)

/** [fromWebsite] marks facts a reviewer copied from the provider's website. */
data class ServiceProfile(val organizationName: String, val services: List<Service>, val fromWebsite: Boolean,
    val unreadable: Boolean = false) {
    /** The questions that current rules ask, in the order the services list them. */
    fun questions(now: Instant): List<Question> = services.flatMap { it.rules }
        .filter { it.evidence.currentAt(now) }.mapNotNull { it.test?.question }.distinct()
}

enum class Schedule { OPEN, CLOSED, UNKNOWN }
enum class RuleStatus { MET, NOT_MET, UNKNOWN }
enum class MatchStatus { POTENTIAL_MATCH, NOT_MET, MORE_INFORMATION }
data class Match(val status: MatchStatus, val rules: List<RuleStatus>)

fun Service.evaluate(answers: Map<Question, Any>, now: Instant): Match {
    val statuses = rules.map { rule ->
        val test = rule.test
        val answer = test?.let { answers[it.question] }
        if (test == null || !rule.evidence.currentAt(now) || answer == null || answer.javaClass != test.value.javaClass) {
            RuleStatus.UNKNOWN
        } else {
            val met = when (test.operator) {
                Operator.EQUALS -> if (answer is Double) answer == test.value as Double else answer == test.value
                Operator.AT_MOST -> (answer as Double) <= test.value as Double
                Operator.AT_LEAST -> (answer as Double) >= test.value as Double
            }
            if (met) RuleStatus.MET else RuleStatus.NOT_MET
        }
    }
    val status = when {
        RuleStatus.NOT_MET in statuses -> MatchStatus.NOT_MET
        statuses.isEmpty() || RuleStatus.UNKNOWN in statuses || moreRequirements -> MatchStatus.MORE_INFORMATION
        else -> MatchStatus.POTENTIAL_MATCH
    }
    return Match(status, statuses)
}

/** Whether the published hours have the service open at [at], in its own time zone. */
fun Service.scheduleAt(at: Instant, now: Instant): Schedule {
    val fact = hours ?: return Schedule.UNKNOWN
    val value = fact.value ?: return Schedule.UNKNOWN
    val zone = value.zone ?: return Schedule.UNKNOWN
    if (!fact.evidence.currentAt(now) || !fact.evidence.expiresAt!!.isAfter(at)) return Schedule.UNKNOWN
    val local = at.atZone(zone)
    val date = local.toLocalDate()
    val minute = local.hour * 60 + local.minute
    val day = date.dayOfWeek.value % 7
    val open = value.exceptions[date]?.any { minute >= it.start && minute < it.end }
        ?: value.weekly.any { (weekday, hours) ->
            val overnight = hours.start > hours.end
            (weekday == day && minute >= hours.start && (overnight || minute < hours.end)) ||
                // A date with its own hours also ends the night that started before it.
                (date.minusDays(1) !in value.exceptions && weekday == (day + 6) % 7 && overnight && minute < hours.end)
        }
    return if (open) Schedule.OPEN else Schedule.CLOSED
}

/** How far ahead the next opening is looked for. */
private const val OPENING_DAYS = 31

/** When a service that is closed now is next scheduled to open, while its published hours still hold. */
fun Service.nextOpening(now: Instant): Instant? {
    if (scheduleAt(now, now) != Schedule.CLOSED) return null
    val published = hours?.value ?: return null
    if (published.weekly.isEmpty() && published.exceptions.values.all { it.isEmpty() }) return null
    var at = now.truncatedTo(ChronoUnit.MINUTES)
    // Stepping through the minutes follows the status rules exactly, daylight saving changes included.
    repeat(OPENING_DAYS * 24 * 60) {
        at = at.plusSeconds(60)
        when (scheduleAt(at, now)) {
            Schedule.OPEN -> return at
            Schedule.UNKNOWN -> return null
            Schedule.CLOSED -> Unit
        }
    }
    return null
}

/** Set when today, where the service is, has its own hours in place of the weekly ones. */
fun Service.changedToday(now: Instant): Boolean {
    val value = hours?.takeIf { it.evidence.currentAt(now) }?.value ?: return false
    return now.atZone(value.zone ?: return false).toLocalDate() in value.exceptions
}

object ServiceProfileDecoder {
    /** The provider's own profile, or else the reviewed one. Null when the listing has neither. */
    fun decode(row: JSONObject): ServiceProfile? {
        val key = listOf("serviceProfile", "reviewedServiceProfile").firstOrNull { !row.isNull(it) } ?: return null
        val fromWebsite = key == "reviewedServiceProfile"
        val profile = row.optJSONObject(key)
        val services = profile?.takeIf { it.opt("version") == 1 }?.optJSONArray("services")
            ?: return ServiceProfile("", emptyList(), fromWebsite, unreadable = true)
        val decoded = services.items().map { (it as? JSONObject)?.let(::service) }
        return ServiceProfile(profile.text("organizationName"), decoded.filterNotNull(), fromWebsite,
            unreadable = decoded.any { it == null })
    }

    private fun JSONArray.items(): List<Any> = (0 until length()).map { get(it) }

    private fun JSONObject.only(vararg keys: String) = keys().asSequence().all { it in keys }

    private fun time(value: String) = runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()

    private fun evidence(json: JSONObject?) = Evidence(
        json?.text("sourceName").orEmpty(), json?.text("sourceUrl").orEmpty(),
        time(json?.text("confirmedAt").orEmpty()), time(json?.text("expiresAt").orEmpty()),
        json?.text("reviewStatus") == "reviewed")

    private val choices = mapOf(
        FactKey.DELIVERY to setOf("in-person", "remote", "hybrid"),
        FactKey.APPOINTMENT to setOf("required", "recommended", "walk-in"))

    private val lists = setOf(FactKey.LANGUAGES, FactKey.ACCESSIBILITY, FactKey.DOCUMENTS)

    private fun fact(json: JSONObject, read: (Any?) -> List<String>?) =
        Fact(read(json.opt("value")), evidence(json.optJSONObject("evidence")))

    private fun values(key: FactKey, value: Any?): List<String>? = when (key) {
        in lists -> (value as? JSONArray)?.items()?.let { items -> items.filterIsInstance<String>().takeIf { it.size == items.size } }
        in choices -> (value as? String)?.takeIf { it in choices.getValue(key) }?.let(::listOf)
        else -> (value as? String)?.let(::listOf)
    }

    /** One service, also read by the editor to know which of its parts it can offer. */
    internal fun service(json: JSONObject): Service {
        val moreRequirements = !json.only("id", "name", "hours", "applicationUrl", "eligibility",
            *FactKey.entries.map { it.wire }.toTypedArray()) ||
            (!json.isNull("eligibility") && json.optJSONArray("eligibility") == null)
        var incomplete = moreRequirements
        fun part(key: String): JSONObject? = json.optJSONObject(key).also { if (it == null && !json.isNull(key)) incomplete = true }
        val facts = FactKey.entries.mapNotNull { key -> part(key.wire)?.let { key to fact(it) { value -> values(key, value) } } }.toMap()
        val application = part("applicationUrl")?.let { fact(it) { value -> (value as? String)?.let(::webLink)?.let(::listOf) } }
        val hours = part("hours")?.let { HoursFact(hours(it.optJSONObject("value")), evidence(it.optJSONObject("evidence"))) }
        val rules = json.optJSONArray("eligibility")?.items().orEmpty().map { rule(it as? JSONObject) }
        if (facts.values.any { it.values == null } || (application != null && application.values == null) ||
            (hours != null && hours.value?.zone == null) || rules.any { it.test == null }) incomplete = true
        return Service(json.text("id"), json.text("name"), facts, hours, application, rules, incomplete, moreRequirements)
    }

    private fun rule(json: JSONObject?): Rule {
        val question = Question.entries.find { it.wire == json?.opt("question") }
        val operator = Operator.entries.find { it.wire == json?.opt("operator") }
        val value: Any? = when (question?.kind) {
            AnswerKind.NUMBER -> (json?.opt("value") as? Number)?.toDouble()
            AnswerKind.STATE -> json?.opt("value") as? String
            AnswerKind.YES_NO -> json?.opt("value") as? Boolean
            null -> null
        }
        // A key this app does not know could narrow the rule, so such a rule is not applied.
        val test = if (json != null && question != null && operator != null && value != null &&
            (question.kind == AnswerKind.NUMBER || operator == Operator.EQUALS) &&
            json.only("question", "operator", "value", "description", "evidence")) RuleTest(question, operator, value) else null
        return Rule(json?.text("description").orEmpty(), test, evidence(json?.optJSONObject("evidence")))
    }

    /** Null for hours in a shape this app does not know, such as a new kind of repeat. */
    internal fun hours(json: JSONObject?): Hours? = runCatching {
        requireNotNull(json)
        require(json.only("timezone", "weekly", "exceptions"))
        fun minute(row: JSONObject, key: String) = (row.get(key) as Int).also { require(it in 0..1440) }
        val weekly = json.getJSONArray("weekly").items().map {
            val row = it as JSONObject
            require(row.only("day", "start", "end"))
            val day = row.get("day") as Int
            require(day in 0..6)
            WeeklyInterval(day, Interval(minute(row, "start"), minute(row, "end")))
        }
        val exceptions = json.getJSONArray("exceptions").items().associate {
            val row = it as JSONObject
            require(row.only("date", "intervals"))
            LocalDate.parse(row.getString("date")) to row.getJSONArray("intervals").items().map { item ->
                val interval = item as JSONObject
                require(interval.only("start", "end"))
                Interval(minute(interval, "start"), minute(interval, "end"))
            }
        }
        val name = json.getString("timezone")
        Hours(name, zone(name), weekly, exceptions)
    }.getOrNull()

    /** The web accepts a zone name in any letter case. */
    private fun zone(name: String): ZoneId? = runCatching {
        ZoneId.of(ZoneId.getAvailableZoneIds().firstOrNull { it.equals(name, ignoreCase = true) } ?: name)
    }.getOrNull()
}
