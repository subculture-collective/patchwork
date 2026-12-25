package org.example.patchwork.shell.scheduling

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.posting.contract
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Every answer here is one the server's own test produced, or a small change to it. */
class SchedulingTest {
    private val server = MockWebServer()
    private var refusedSessions = 0
    private val member = MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, { refusedSessions++ })
    private val owner = "did:plc:fictionalowner"
    private val helper = "did:plc:fictionalhelper"
    private val id = contract("scheduling-proposed").getJSONObject("window").getString("connectionId")
    private val newYork = ZoneId.of("America/New_York")
    private val madrid = ZoneId.of("Europe/Madrid")
    private var phone = newYork
    private var clock = Instant.parse("2026-12-01T12:00:00Z")

    // Unconfined runs every step, requests included, before the action returns.
    private fun model(did: String = owner) = SchedulingViewModel(SchedulingApi(member, did),
        CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { phone }, { clock })

    @After fun stop() = server.shutdown()

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(status: Int, code: String) = answer(JSONObject().put("error", JSONObject().put("code", code)), status)
    private fun refuse(name: String) = contract("scheduling-refusals").getJSONObject(name)
        .let { refuse(it.getInt("status"), it.getString("code")) }
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun RecordedRequest.key() = getHeader("Idempotency-Key")
    private fun RecordedRequest.json() = JSONObject(body.clone().readUtf8())
    private fun sent() = requests().filter { it.method == "POST" }
    private fun JSONObject.fields() = keys().asSequence().associateWith { get(it) }

    private fun none() = JSONObject().put("windows", JSONArray())
    private fun listed(change: JSONObject.() -> Unit = {}) =
        contract("scheduling-windows").apply { getJSONArray("windows").getJSONObject(0).change() }
    private fun SchedulingViewModel.show(windows: JSONObject = contract("scheduling-windows")): SchedulingViewModel {
        answer(windows)
        reload()
        requests()
        return this
    }
    private fun SchedulingViewModel.window() = state.window(id)!!
    private fun SchedulingViewModel.pick(start: String, end: String, startLater: Boolean? = null, endLater: Boolean? = null) =
        edit(id, Draft(PickedTime(start, startLater), PickedTime(end, endLater)))

    @Test fun readsTheServersAnswers() {
        val model = model()
        answer(contract("scheduling-windows"))
        model.reload()
        assertEquals("/api/coordination/windows", requests().single().path)
        val window = model.window()
        assertEquals(WindowStatus.PROPOSED, window.status)
        assertEquals(1, window.version)
        assertEquals(helper, window.proposer)
        assertEquals("America/New_York", window.timezone)
        assertEquals(Instant.parse("2099-11-01T05:30:00Z"), window.start)
        for (private in listOf<Any>(model.state, window)) assertFalse(private.toString().contains("fictional"))
        for ((name, status) in listOf("scheduling-confirmed" to WindowStatus.CONFIRMED,
            "scheduling-cancelled" to WindowStatus.CANCELLED)) {
            val shown = model().show(JSONObject().put("windows", JSONArray().put(contract(name).getJSONObject("window"))))
            assertEquals(status, shown.window().status)
        }
    }

    @Test fun aWindowIsShownInBothZonesWithoutChangingIt() {
        val window = model().show().window()
        // New York repeats 01:30 that night, so only the offset tells the two apart.
        assertTrue(zonedText(window.start, newYork, Locale.US).contains("1:30"))
        assertTrue(zonedText(window.end, newYork, Locale.US).contains("1:30"))
        assertTrue(zonedText(window.start, newYork, Locale.US).endsWith("(UTC-04:00)"))
        assertTrue(zonedText(window.end, newYork, Locale.US).endsWith("(UTC-05:00)"))
        assertTrue(zonedText(window.start, madrid, Locale.US).endsWith("(UTC+01:00)"))
        assertTrue(zonedText(window.start, madrid, Locale.US).contains("6:30"))
        assertTrue(zonedText(window.start, madrid, Locale.forLanguageTag("es-ES")).endsWith("(UTC+01:00)"))
        assertEquals("2099-11-01T06:30:00+01:00", wireTime(window.start, madrid))
        // A bare offset is not a name the server knows.
        assertEquals("UTC", named(ZoneId.of("GMT+02:00")).id)
        assertEquals(madrid, named(madrid))
        assertNull(zoneNamed("Fiction/Nowhere"))
    }

    @Test fun aWindowAcrossAClockChangeCarriesEachTimesOwnOffset() {
        val model = model().show(none())
        // Spring forward: 01:30 to 03:30 on the clock is one hour.
        model.pick("2099-03-08T01:30", "2099-03-08T03:30")
        answer(contract("scheduling-proposed"), 201)
        answer(contract("scheduling-windows"))
        model.propose(id)
        assertEquals(mapOf("connectionId" to id, "startAt" to "2099-03-08T01:30:00-05:00",
            "endAt" to "2099-03-08T03:30:00-04:00", "timezone" to "America/New_York"), sent().single().json().fields())
        assertEquals(R.string.scheduling_sent, model.state.notice?.text)
        assertTrue(model.state.drafts.isEmpty())
    }

    @Test fun aTimeThatDoesNotHappenIsNotSent() {
        val model = model().show(none())
        model.pick("2099-03-08T02:30", "2099-03-08T04:00")
        model.propose(id)
        assertEquals(R.string.scheduling_skipped, model.state.notice?.text)
        assertTrue(PickedTime("2099-03-08T02:30").offsets(newYork).isEmpty())
        assertEquals(0, requests().size)
    }

    @Test fun aTimeThatHappensTwiceHasToBeChosen() {
        val model = model().show(none())
        model.pick("2099-11-01T01:30", "2099-11-01T01:30")
        model.propose(id)
        assertEquals(R.string.scheduling_repeated, model.state.notice?.text)
        assertEquals(0, requests().size)
        // The later one first would end before it starts.
        model.pick("2099-11-01T01:30", "2099-11-01T01:30", startLater = true, endLater = false)
        model.propose(id)
        assertEquals(R.string.scheduling_problem_order, model.state.notice?.text)
        model.pick("2099-11-01T01:30", "2099-11-01T01:30", startLater = false, endLater = true)
        answer(contract("scheduling-proposed"), 201)
        answer(contract("scheduling-windows"))
        model.propose(id)
        val body = sent().single().json()
        // The same hour the server's test proposed.
        assertEquals("2099-11-01T01:30:00-04:00", body.getString("startAt"))
        assertEquals("2099-11-01T01:30:00-05:00", body.getString("endAt"))
    }

    @Test fun whatCannotBeAWindowIsSaidBeforeSending() {
        val model = model().show(none())
        for ((times, text) in listOf(("" to "2099-05-01T10:00") to R.string.scheduling_problem_missing,
            ("2099-05-01T10:00" to "2099-05-01T10:00") to R.string.scheduling_problem_order,
            ("2020-05-01T10:00" to "2020-05-01T11:00") to R.string.scheduling_problem_past,
            ("2099-05-01T10:00" to "2099-05-09T10:00") to R.string.scheduling_problem_long)) {
            model.pick(times.first, times.second)
            model.propose(id)
            assertEquals(text, model.state.notice?.text)
        }
        assertEquals(0, requests().size)
    }

    @Test fun timesStayInTheZoneTheyWerePickedIn() {
        val model = model().show(none())
        model.pick("2099-05-01T10:00", "2099-05-01T11:00")
        phone = madrid
        model.show(none())
        assertEquals(madrid, model.state.zone)
        assertEquals(newYork, model.state.drafts[id]?.zone)
        answer(contract("scheduling-proposed"), 201)
        answer(contract("scheduling-windows"))
        model.propose(id)
        val body = sent().single().json()
        assertEquals("2099-05-01T10:00:00-04:00", body.getString("startAt"))
        assertEquals("America/New_York", body.getString("timezone"))
        // Cleared times are picked anew, in the phone's zone.
        val next = model().show(none())
        next.pick("2099-05-01T10:00", "")
        next.edit(id, Draft())
        assertNull(next.state.drafts[id]?.zone)
        next.pick("2099-05-01T10:00", "")
        assertEquals(madrid, next.state.drafts[id]?.zone)
    }

    @Test fun answeringFromAnotherZoneSendsNoTimes() {
        phone = madrid
        val model = model().show()
        answer(contract("scheduling-confirmed"))
        answer(listed { put("status", "confirmed").put("version", 2) })
        model.decide(id, Decision.ACCEPT, 1)
        val made = sent().single()
        assertEquals("/api/coordination/window-decisions", made.path)
        assertEquals(mapOf<String, Any>("connectionId" to id, "action" to "accept", "expectedVersion" to 1),
            made.json().fields())
        assertEquals(R.string.scheduling_accepted, model.state.notice?.text)
        assertEquals("America/New_York", model.window().timezone)
        // Pressed again for the window that was there before: nothing is sent.
        model.decide(id, Decision.ACCEPT, 1)
        model.decide(id, Decision.DECLINE, 2)
        assertEquals(0, requests().size)
        answer(contract("scheduling-cancelled"))
        answer(listed { put("status", "cancelled").put("version", 3) })
        model.decide(id, Decision.CANCEL, 2)
        assertEquals(R.string.scheduling_cancelled, model.state.notice?.text)
    }

    @Test fun aCounterProposalNamesTheVersionAndOnlyTheRecipientMakesOne() {
        phone = madrid
        val model = model().show()
        model.pick("2099-05-01T10:00", "2099-05-01T11:00")
        refuse("stale")
        answer(listed { put("version", 2) })
        model.propose(id)
        val body = sent().single().json()
        assertEquals(1, body.getInt("expectedVersion"))
        assertEquals("Europe/Madrid", body.getString("timezone"))
        assertEquals("2099-05-01T10:00:00+02:00", body.getString("startAt"))
        assertEquals(R.string.offers_changed, model.state.notice?.text)
        // What was picked is still there to send against the window as it now is.
        assertEquals("2099-05-01T10:00", model.state.drafts[id]?.start?.local)
        val proposer = model(helper).show(listed { put("canPropose", false) })
        proposer.pick("2099-05-01T10:00", "2099-05-01T11:00")
        proposer.propose(id)
        proposer.decide(id, Decision.ACCEPT, 1)
        assertEquals(0, requests().size)
    }

    @Test fun aWindowThatClosedLetsTheOneTheServerNamesProposeAgain() {
        for (status in listOf("declined", "cancelled", "expired")) {
            val waiting = model().show(listed { put("status", status).put("version", 3).put("canPropose", false) })
            waiting.pick("2099-05-01T10:00", "2099-05-01T11:00")
            waiting.propose(id)
            assertEquals(status, 0, requests().size)
            val model = model().show(listed { put("status", status).put("version", 3) })
            model.pick("2099-05-01T10:00", "2099-05-01T11:00")
            answer(contract("scheduling-proposed"), 201)
            answer(contract("scheduling-windows"))
            model.propose(id)
            assertEquals(status, 3, sent().single().json().getInt("expectedVersion"))
            assertEquals(status, R.string.scheduling_sent, model.state.notice?.text)
        }
    }

    @Test fun aLostAnswerRepeatsItsKeyAndNeverCountsAsDone() {
        val model = model().show()
        drop()
        answer(contract("scheduling-windows"))
        model.decide(id, Decision.ACCEPT, 1)
        assertEquals(R.string.offers_unconfirmed, model.state.notice?.text)
        assertEquals(WindowStatus.PROPOSED, model.window().status)
        val first = sent().single()
        // This time it went through, though the answer got lost again.
        drop()
        answer(listed { put("status", "confirmed").put("version", 2) })
        model.decide(id, Decision.ACCEPT, 1)
        assertEquals(first.key(), sent().single().key())
        assertEquals(R.string.scheduling_accepted, model.state.notice?.text)
    }

    @Test fun aProposalThatArrivedIsRecognisedOnALaterRead() {
        val model = model().show(none())
        model.pick("2099-05-01T10:00", "2099-05-01T11:00")
        drop()
        drop()
        model.propose(id)
        assertEquals(R.string.offers_unconfirmed, model.state.notice?.text)
        assertNull(model.state.windows)
        assertEquals(R.string.member_offline, model.state.loadFailure)
        requests()
        model.show(listed {
            put("proposerDid", owner).put("recipientDid", helper)
            put("startAt", "2099-05-01T14:00:00.000Z").put("endAt", "2099-05-01T15:00:00.000Z")
        })
        assertEquals(R.string.scheduling_sent, model.state.notice?.text)
        assertTrue(model.state.drafts.isEmpty())
    }

    @Test fun aLostProposalRepeatsItsKeyUntilTheTimesChange() {
        val model = model().show(none())
        fun send(): String? {
            drop()
            answer(none())
            model.propose(id)
            return sent().single().key()
        }
        model.pick("2099-05-01T10:00", "2099-05-01T11:00")
        val first = send()
        assertEquals(first, send())
        model.pick("2099-05-01T10:00", "2099-05-01T12:00")
        assertNotEquals(first, send())
    }

    @Test fun everyRefusalSaysWhyAndUsesANewKeyNextTime() {
        for ((name, text) in listOf("conflict" to R.string.scheduling_refused_conflict,
            "expired" to R.string.scheduling_refused_expired, "stale" to R.string.offers_changed,
            "notPending" to R.string.offers_changed, "notRecipient" to R.string.offers_refused_forbidden,
            "notActive" to R.string.inbox_refused_not_active, "notParticipant" to R.string.inbox_gone,
            "blocked" to R.string.offers_refused_blocked, "otherDeactivated" to R.string.offers_refused_deactivated,
            "underReview" to R.string.offers_refused_moderation)) {
            val model = model().show()
            val keys = List(2) {
                refuse(name)
                answer(contract("scheduling-windows"))
                model.decide(id, Decision.ACCEPT, 1)
                assertEquals(name, text, model.state.notice?.text)
                sent().single().key()
            }
            assertNotEquals(name, keys[0], keys[1])
        }
        for ((name, text) in listOf("offsetMismatch" to R.string.scheduling_refused_offset,
            "unknownZone" to R.string.scheduling_refused_zone, "past" to R.string.scheduling_refused_interval,
            "notYourTurn" to R.string.offers_refused_forbidden, "notProposable" to R.string.offers_changed)) {
            val model = model().show()
            model.pick("2099-05-01T10:00", "2099-05-01T11:00")
            refuse(name)
            answer(contract("scheduling-windows"))
            model.propose(id)
            assertEquals(name, text, model.state.notice?.text)
            requests()
        }
        assertEquals(R.string.offers_changed, schedulingRefusalText("SCHEDULE_NOT_CONFIRMED"))
    }

    @Test fun aListThatFailsOrASessionThatEndsLeavesNothingShown() {
        val failed = model().show()
        refuse(500, "INTERNAL_ERROR")
        failed.reload()
        assertNull(failed.state.windows)
        assertEquals(R.string.member_failed, failed.state.loadFailure)
        // Nothing can be sent against what is no longer shown.
        failed.pick("2099-05-01T10:00", "2099-05-01T11:00")
        failed.propose(id)
        assertEquals(0, sent().size)
        val model = model().show()
        refusedSessions = 0
        refuse(401, "AUTHENTICATION_REQUIRED")
        model.reload()
        assertNull(model.state.windows)
        assertEquals(R.string.auth_expired, model.state.loadFailure)
        assertEquals(1, refusedSessions)
    }

    @Test fun someoneElsesWindowAndUnknownStatusesAreNotActedOn() {
        val stranger = model("did:plc:fictionalstranger").show()
        assertNull(stranger.state.windows)
        assertEquals(R.string.member_failed, stranger.state.loadFailure)
        val model = model().show(listed { put("status", "paused") })
        assertEquals(WindowStatus.UNKNOWN, model.window().status)
        model.pick("2099-05-01T10:00", "2099-05-01T11:00")
        model.propose(id)
        Decision.entries.forEach { model.decide(id, it, 1) }
        assertEquals(0, requests().size)
    }
}
