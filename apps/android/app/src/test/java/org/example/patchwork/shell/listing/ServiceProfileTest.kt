package org.example.patchwork.shell.listing

import java.io.File
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServiceProfileTest {
    private val now = Instant.parse("2026-11-16T18:00:00Z")
    private fun fixture(name: String) = File(System.getProperty("patchwork.contracts"), "$name.json").readText()
    private fun evidence(vararg changes: Pair<String, String>) = JSONObject()
        .put("sourceUrl", "https://provider.example.test/hours").put("sourceName", "Fictional provider")
        .put("confirmedAt", "2026-09-01T00:00:00Z").put("expiresAt", "2027-09-01T00:00:00Z").put("reviewStatus", "reviewed")
        .also { json -> changes.forEach { json.put(it.first, it.second) } }
    private fun rule(change: JSONObject.() -> Unit = {}) = JSONObject().put("question", "ageYears").put("operator", "at-least")
        .put("value", 18).put("description", "Age 18 or older").put("evidence", evidence()).apply(change)
    private fun service(change: JSONObject.() -> Unit) = JSONObject().put("id", "fictional").put("name", "Fictional service")
        .put("eligibility", JSONArray()).apply(change)
    private fun profile(vararg services: Any) = JSONObject().put("serviceProfile",
        JSONObject().put("version", 1).put("services", JSONArray(services.toList())))
    private fun decode(row: JSONObject) = ServiceProfileDecoder.decode(row)!!
    private fun one(change: JSONObject.() -> Unit) = decode(profile(service(change))).services.single()
    private fun monday(change: JSONObject.() -> Unit = {}) = JSONObject().put("evidence", evidence()).put("value",
        JSONObject().put("timezone", "America/Chicago")
            .put("weekly", JSONArray().put(JSONObject().put("day", 1).put("start", 540).put("end", 1020)))
            .put("exceptions", JSONArray()).apply(change))

    /** The expected values come from packages/shared; resource-profile.mobile-cases.test.ts checks them there. */
    @Test fun everySharedCaseMatchesTheWebApp() {
        val cases = JSONArray(fixture("service-details-cases"))
        assertTrue(cases.length() > 100)
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val name = case.getString("name")
            val at = Instant.parse(case.getString("now"))
            val decoded = decode(profile(case.getJSONObject("service")))
            val service = decoded.services.single()
            assertFalse(name, service.incomplete)
            val answers = case.getJSONObject("answers").let { json ->
                json.keys().asSequence().associate { wire ->
                    val value = json.get(wire)
                    Question.entries.first { it.wire == wire } to (if (value is Number) value.toDouble() else value)
                }
            }
            val expected = case.getJSONObject("expected")
            fun strings(key: String) = expected.getJSONArray(key).let { array -> (0 until array.length()).map(array::getString) }
            assertEquals(name, expected.getString("schedule"), when (service.scheduleAt(at, at)) {
                Schedule.OPEN -> "scheduled-open"; Schedule.CLOSED -> "scheduled-closed"; Schedule.UNKNOWN -> "unknown"
            })
            assertEquals(name, expected.opt("nextOpening").takeUnless { it == JSONObject.NULL }
                ?.let { Instant.parse(it as String) }, service.nextOpening(at))
            val match = service.evaluate(answers, at)
            assertEquals(name, expected.getString("match"), when (match.status) {
                MatchStatus.POTENTIAL_MATCH -> "potential-match"; MatchStatus.NOT_MET -> "requirement-not-met"
                MatchStatus.MORE_INFORMATION -> "more-information"
            })
            assertEquals(name, strings("rules"), match.rules.map {
                when (it) { RuleStatus.MET -> "met"; RuleStatus.NOT_MET -> "not-met"; RuleStatus.UNKNOWN -> "unknown" }
            })
            assertEquals(name, strings("questions"), decoded.questions(at).map { it.wire })
            assertEquals(name, strings("notCurrent"),
                FactKey.entries.filter { service.facts[it]?.evidence?.currentAt(at) == false }.map { it.wire } +
                    listOfNotNull("applicationUrl".takeIf { service.application?.evidence?.currentAt(at) == false },
                        "hours".takeIf { service.hours?.evidence?.currentAt(at) == false }))
        }
    }

    @Test fun theServerAnswerCarriesTheProvidersOwnProfileOrTheReviewedOne() {
        val row = JSONObject(fixture("listing-detail-services")).getJSONArray("results").getJSONObject(0)
        val own = decode(row)
        assertFalse(own.fromWebsite)
        assertEquals("Fictional Community Kitchen", own.organizationName)
        val pantry = own.services.single()
        assertFalse(pantry.incomplete)
        assertEquals("America/Chicago", pantry.hours?.value?.zoneName)
        assertEquals(listOf("required"), pantry.facts[FactKey.APPOINTMENT]?.values)
        assertEquals(listOf("https://resources.example.test/apply"), pantry.application?.values)
        assertEquals(listOf(Question.AGE_YEARS, Question.STATE), own.questions(now))

        val reviewed = JSONObject(fixture("listing-detail-reviewed-services")).getJSONArray("results").getJSONObject(0)
        assertTrue(decode(reviewed).fromWebsite)
        assertNull(ServiceProfileDecoder.decode(JSONObject()))
    }

    @Test fun rulesFromANewerServerNeverPass() {
        val changes: List<JSONObject.() -> Unit> = listOf(
            { put("question", "residency") }, { put("operator", "not-equals") }, { put("value", "eighteen") },
            { put("unless", "veteran") }, { remove("value") })
        for (change in changes) {
            val service = one { put("eligibility", JSONArray().put(rule()).put(rule(change))) }
            assertTrue(service.incomplete)
            val match = service.evaluate(mapOf(Question.AGE_YEARS to 40.0), now)
            assertEquals(listOf(RuleStatus.MET, RuleStatus.UNKNOWN), match.rules)
            assertEquals(MatchStatus.MORE_INFORMATION, match.status)
        }
        // A rule in a shape of its own, a requirement kind of its own and a value that is not an object.
        for (added in listOf<JSONObject.() -> Unit>(
            { put("eligibility", JSONArray().put(rule()).put("new")) },
            { put("eligibility", JSONArray().put(rule()).put(JSONObject().put("kind", "residency"))) },
            { put("eligibility", JSONArray().put(rule())).put("waitlist", JSONObject()) })) {
            val service = one(added)
            assertEquals(MatchStatus.MORE_INFORMATION, service.evaluate(mapOf(Question.AGE_YEARS to 40.0), now).status)
        }
    }

    @Test fun unreadableValuesAreUnknownAndNeverOpen() {
        val odd = one {
            put("appointment", JSONObject().put("value", "lottery").put("evidence", evidence()))
            put("languages", JSONObject().put("value", "English").put("evidence", evidence()))
            put("cost", JSONObject().put("value", "Free").put("evidence", evidence("reviewStatus" to "retracted")))
            put("applicationUrl", JSONObject().put("value", "javascript:alert(1)").put("evidence", evidence()))
        }
        assertTrue(odd.incomplete)
        assertNull(odd.facts[FactKey.APPOINTMENT]?.values)
        assertNull(odd.facts[FactKey.LANGUAGES]?.values)
        assertFalse(odd.facts.getValue(FactKey.COST).evidence.currentAt(now))
        assertNull(odd.application?.values)

        // A value this app cannot read does not change what the rules say.
        val oddFact = one {
            put("eligibility", JSONArray().put(rule()))
            put("appointment", JSONObject().put("value", "lottery").put("evidence", evidence()))
        }
        assertTrue(oddFact.incomplete)
        assertEquals(MatchStatus.POTENTIAL_MATCH, oddFact.evaluate(mapOf(Question.AGE_YEARS to 40.0), now).status)

        val open = one { put("hours", monday()) }
        assertEquals(Schedule.OPEN, open.scheduleAt(now, now))
        val changes: List<JSONObject.() -> Unit> = listOf(
            { put("timezone", "Mars/Olympus") }, { put("everyOtherWeek", true) }, { remove("exceptions") },
            { getJSONArray("weekly").getJSONObject(0).put("monthly", 1) }, { getJSONArray("weekly").getJSONObject(0).put("day", 7) })
        for (change in changes) {
            val service = one { put("hours", monday(change)) }
            assertTrue(service.incomplete)
            assertEquals(Schedule.UNKNOWN, service.scheduleAt(now, now))
            assertNull(service.nextOpening(now))
        }
    }

    @Test fun aProfileThisAppCannotReadSaysSoAndOfferNoQuestions() {
        for (value in listOf<Any>(JSONObject().put("version", 2).put("services", JSONArray()), "new",
            JSONObject().put("version", 1))) {
            val read = decode(JSONObject().put("serviceProfile", value))
            assertTrue(read.unreadable)
            assertTrue(read.services.isEmpty())
            assertTrue(read.questions(now).isEmpty())
        }
        assertTrue(decode(profile("new")).unreadable)
    }

    @Test fun todaysOwnHoursAreMarkedOnlyWhileTheyAreCurrent() {
        val closed: JSONObject.() -> Unit = {
            put("exceptions", JSONArray().put(JSONObject().put("date", "2026-11-16").put("intervals", JSONArray())))
        }
        assertTrue(one { put("hours", monday(closed)) }.changedToday(now))
        assertFalse(one { put("hours", monday()) }.changedToday(now))
        assertFalse(one { put("hours", monday(closed).put("evidence", evidence("reviewStatus" to "pending"))) }.changedToday(now))
    }

    @Test fun onlyWholeAnswersCount() {
        assertEquals(1500.5, Question.ANNUAL_INCOME.answer(" 1500.5 "))
        for (text in listOf("", "-1", "1,500", "1e3", "NaN", "Infinity", "twelve", "9".repeat(400)))
            assertNull(text, Question.AGE_YEARS.answer(text))
        assertEquals("IL", Question.STATE.answer("il"))
        for (text in listOf("", "I", "ILL", "1L")) assertNull(text, Question.STATE.answer(text))
        assertEquals(false, Question.VETERAN.answer("false"))
        assertNull(Question.VETERAN.answer(""))
    }
}
