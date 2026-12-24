package org.example.patchwork.shell.outcomes

import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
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
class OutcomesTest {
    private val server = MockWebServer()
    private var refusedSessions = 0
    private val member = MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, { refusedSessions++ })
    private val id = contract("outcome-recorded").getJSONObject("feedback").getString("connectionId")
    private val draft = Draft(Outcome.PARTIALLY, 3, "  Half of the fictional groceries arrived.  ", true)

    // Unconfined runs every step, requests included, before the action returns.
    private fun model(io: CoroutineDispatcher = Dispatchers.Unconfined) =
        OutcomesViewModel(OutcomesApi(member), CoroutineScope(Dispatchers.Unconfined), io)

    @After fun stop() = server.shutdown()

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(status: Int, code: String) = answer(JSONObject().put("error", JSONObject().put("code", code)), status)
    private fun refuse(name: String) = contract("outcome-refusals").getJSONObject(name)
        .let { refuse(it.getInt("status"), it.getString("code")) }
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    private fun none() = answer(JSONObject().put("feedback", JSONArray()))
    private fun mine() = answer(contract("outcomes-mine"))
    private fun recorded() = answer(contract("outcome-recorded"), 201)
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun sent() = requests().filter { it.method == "POST" }
    private fun RecordedRequest.key() = getHeader("Idempotency-Key")

    /** A screen with nothing recorded and [typed] filled in. */
    private fun filled(typed: Draft = draft): OutcomesViewModel = model().apply {
        none()
        reload()
        edit(id, typed)
        requests()
    }

    @Test fun readsAndSendsTheServersShapes() {
        val model = model()
        mine()
        model.reload()
        val record = model.state.record(id)!!
        assertEquals(Outcome.PARTIALLY, record.outcome)
        assertEquals(3, record.rating)
        assertEquals("Half of the fictional groceries arrived.", record.comment)
        assertTrue(record.unsafe)
        assertEquals(listOf("/api/outcomes/mine"), requests().map { it.path })
        for (private in listOf<Any>(model.state, record, draft)) assertFalse(private.toString().contains("fictional"))

        val sending = filled()
        recorded()
        mine()
        sending.send(id)
        val made = requests()
        assertEquals(listOf("POST /api/outcomes", "GET /api/outcomes/mine"), made.map { "${it.method} ${it.path}" })
        val body = JSONObject(made[0].body.readUtf8())
        assertEquals(setOf("connectionId", "outcome", "rating", "comment", "tags"), body.keys().asSequence().toSet())
        assertEquals("partially-successful", body.getString("outcome"))
        assertEquals("Half of the fictional groceries arrived.", body.getString("comment"))
        assertEquals("""["safety-concern"]""", body.getJSONArray("tags").toString())
        assertEquals(R.string.outcomes_recorded_safety, sending.state.notice?.text)
        assertTrue(sending.state.drafts.isEmpty())
        assertNotNull(sending.state.record(id))
        // It is recorded, so nothing more is sent.
        sending.edit(id, draft)
        sending.send(id)
        assertEquals(0, requests().size)
    }

    @Test fun anEmptyCommentIsNullAndNoFlagIsNoTag() {
        val model = filled(Draft(Outcome.NO_RESPONSE, 1, "   "))
        drop()
        none()
        model.send(id)
        val body = JSONObject(sent().single().body.readUtf8())
        assertTrue(body.has("comment") && body.isNull("comment"))
        assertEquals(0, body.getJSONArray("tags").length())
    }

    @Test fun nothingIsSentUntilTheAnswersAreComplete() {
        for ((typed, problem) in listOf(Draft() to R.string.outcomes_choose_both,
            Draft(outcome = Outcome.SUCCESSFUL) to R.string.outcomes_choose_both,
            Draft(rating = 5) to R.string.outcomes_choose_both,
            Draft(Outcome.SUCCESSFUL, 5, "x".repeat(MAX_COMMENT + 1)) to R.string.outcomes_shorten)) {
            val model = filled(typed)
            model.send(id)
            assertEquals(problem, model.state.notice?.text)
            assertEquals(0, requests().size)
        }
        // Spaces around the words do not count, as on the server.
        val model = filled(Draft(Outcome.SUCCESSFUL, 5, " ${"x".repeat(MAX_COMMENT)} "))
        drop()
        none()
        model.send(id)
        assertEquals(1, sent().size)
    }

    @Test fun aLostAnswerKeepsTheWordsAndRepeatsTheKey() {
        val model = filled()
        drop()
        none()
        model.send(id)
        assertEquals(R.string.outcomes_unconfirmed, model.state.notice?.text)
        assertEquals(draft, model.state.drafts[id])
        val first = sent().single().key()
        drop()
        none()
        model.send(id)
        assertEquals(first, sent().single().key())
        // Changed words are a different outcome.
        model.edit(id, draft.copy(rating = 4))
        drop()
        none()
        model.send(id)
        assertNotEquals(first, sent().single().key())
    }

    @Test fun theListSaysWhetherALostAnswerArrived() {
        val model = filled()
        drop()
        mine()
        model.send(id)
        assertEquals(R.string.outcomes_recorded_safety, model.state.notice?.text)
        assertTrue(model.state.drafts.isEmpty())

        val offline = filled()
        drop()
        drop()
        offline.send(id)
        assertEquals(R.string.outcomes_unconfirmed, offline.state.notice?.text)
        assertNull(offline.state.records)
        assertEquals(R.string.member_offline, offline.state.loadFailure)
        assertEquals(draft, offline.state.drafts[id])
        mine()
        offline.reload()
        assertEquals(R.string.outcomes_recorded_safety, offline.state.notice?.text)
        assertTrue(offline.state.drafts.isEmpty())
    }

    @Test fun everyRefusalSaysWhyKeepsTheWordsAndUsesANewKey() {
        for ((name, text) in listOf("notCompleted" to R.string.outcomes_refused_not_completed,
            "cancelled" to R.string.outcomes_refused_not_completed,
            "invalid" to R.string.outcomes_refused_invalid,
            "notParticipant" to R.string.offers_refused_forbidden,
            "missing" to R.string.inbox_gone,
            "blocked" to R.string.offers_refused_blocked,
            "otherDeactivated" to R.string.offers_refused_deactivated,
            "alreadyRecorded" to R.string.outcomes_refused_already)) {
            val model = filled()
            val keys = List(2) {
                refuse(name)
                none()
                model.send(id)
                assertEquals(name, text, model.state.notice?.text)
                sent().single().key()
            }
            assertNotEquals(name, keys[0], keys[1])
            assertEquals(name, draft, model.state.drafts[id])
        }
    }

    @Test fun aSecondOutcomeShowsTheOneTheServerHas() {
        // Recorded on the website while this form was open.
        val model = filled(Draft(Outcome.SUCCESSFUL, 5))
        refuse("alreadyRecorded")
        mine()
        model.send(id)
        assertEquals(R.string.outcomes_refused_already, model.state.notice?.text)
        assertEquals(3, model.state.record(id)?.rating)
        assertTrue(model.state.drafts.isEmpty())
    }

    @Test fun losingAccessClearsWhatWasShown() {
        for ((status, code, text) in listOf(Triple(401, "AUTHENTICATION_REQUIRED", R.string.auth_expired),
            Triple(403, "ACCOUNT_DEACTIVATED", R.string.auth_expired),
            Triple(403, "CURRENT_POLICY_CONSENT_REQUIRED", R.string.member_consent_required))) {
            val model = model()
            mine()
            model.reload()
            refusedSessions = 0
            refuse(status, code)
            model.reload()
            assertNull(code, model.state.records)
            assertEquals(code, text, model.state.loadFailure)
            assertEquals(code, 1, refusedSessions)
            requests()
        }
    }

    @Test fun anUnknownOutcomeStillCountsAsRecorded() {
        val model = model()
        answer(contract("outcomes-mine").apply { getJSONArray("feedback").getJSONObject(0).put("outcome", "future") })
        model.reload()
        assertNull(model.state.record(id)!!.outcome)
        model.edit(id, draft)
        model.send(id)
        assertEquals(1, requests().size)
    }

    @Test fun anAnswerAboutAnotherConnectionIsNotBelieved() {
        val model = filled()
        answer(contract("outcome-recorded").apply { getJSONObject("feedback").put("connectionId", "another") }, 201)
        none()
        model.send(id)
        assertEquals(R.string.outcomes_unconfirmed, model.state.notice?.text)
        assertEquals(draft, model.state.drafts[id])
    }

    @Test fun nothingChangesWhileItIsSentAndAnOlderReadIsNeverShown() {
        val io = HeldDispatcher()
        val model = model(io)
        none()
        model.reload()
        io.run()
        model.edit(id, draft)
        // A read is under way when the member sends.
        model.reload()
        model.send(id)
        model.send(id)
        model.edit(id, Draft())
        model.reload()
        assertEquals(draft, model.state.drafts[id])
        assertEquals(id, model.state.sending)
        recorded()
        mine()
        io.runNewest()
        assertNull(model.state.sending)
        assertNotNull(model.state.record(id))
        // The older read answers afterwards with what was true before.
        none()
        io.run()
        assertNotNull(model.state.record(id))
        assertEquals(1, sent().size)
    }
}

/** Runs nothing until asked, so a test decides which request answers first. */
private class HeldDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
    fun run() { while (queue.isNotEmpty()) queue.removeFirst().run() }
    /** Runs the last thing started, and what follows from it, leaving what waited before it. */
    fun runNewest() {
        val waiting = queue.size - 1
        while (queue.size > waiting) queue.removeLast().run()
    }
}
