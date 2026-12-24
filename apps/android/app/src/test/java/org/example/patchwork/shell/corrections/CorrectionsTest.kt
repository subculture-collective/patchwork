package org.example.patchwork.shell.corrections

import java.io.File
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
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Runs what it was given only when told to, so that a request stays on its way. */
private class Held : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
    fun release() { while (queue.isNotEmpty()) queue.removeFirst().run() }
}

class CorrectionsTest {
    private val server = MockWebServer()
    // One address, not "localhost": after a dropped connection the client would otherwise try the other one.
    private val base = "http://127.0.0.1:${server.port}/api"
    private val session = "s".repeat(43)
    private var refusedSession = 0
    private val anyone = CorrectionsApi(base)
    private val member = CorrectionsApi(base, MemberApi(base, { session }, { refusedSession++ }))

    private fun model(api: CorrectionsApi = anyone, io: CoroutineDispatcher = Dispatchers.Unconfined) =
        CorrectionsViewModel(api, CoroutineScope(Dispatchers.Unconfined), io)

    private fun fixture(name: String) =
        JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())
    private val submit = fixture("correction-requests").getJSONObject("submit")
    private val answer = fixture("correction-requests").getJSONObject("respond")
    private val uri = submit.getString("resourceUri")
    private val receipt = submit.getString("receipt")
    private val words = CorrectionText(submit.getString("explanation"), submit.getString("sourceUrl"))
    private val waiting = fixture("correction-status").getJSONObject("correction").getString("id")

    private fun reply(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun reply(name: String) = reply(fixture(name))
    private fun refuse(name: String) {
        val refusal = fixture("correction-refusals").getJSONObject(name)
        reply(JSONObject().put("error", JSONObject().put("code", refusal.getString("code"))), refusal.getInt("status"))
    }
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun RecordedRequest.json() = JSONObject(body.clone().readUtf8())
    private fun CorrectionsViewModel.report() = state.report(uri)
    private fun CorrectionsViewModel.fill(text: CorrectionText = words) = editReport(uri, "hours", text)

    private fun assertSameJson(expected: JSONObject, actual: JSONObject) {
        assertEquals(expected.keys().asSequence().toSet(), actual.keys().asSequence().toSet())
        expected.keys().forEach { assertEquals(it, expected.get(it).toString(), actual.get(it).toString()) }
    }
    private fun assertNoSession(request: RecordedRequest) {
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Cookie"))
    }

    @After fun stop() = server.shutdown()

    @Test fun sendsTheSharedRequestsAndDecodesTheSharedResponses() {
        reply("correction-submitted")
        anyone.submit(receipt, uri, "hours", words.copy(explanation = "  ${words.explanation}\n"))
        assertSameJson(submit, requests().single().also(::assertNoSession).json())

        reply("correction-status")
        val checked = anyone.status(receipt)
        assertEquals("needs-information" to 2, checked.status to checked.revision)
        assertEquals("Which hours does it keep on Saturdays?", checked.response)
        assertEquals(emptyList<Any>(), checked.changes)
        requests().single().let { assertNoSession(it); assertEquals("/api/resource-corrections/status", it.path) }

        reply("correction-responded")
        anyone.respond(receipt, checked, CorrectionText(answer.getString("explanation")))
        requests().single().let { assertNoSession(it); assertSameJson(answer, it.json()) }

        reply("correction-mine")
        val page = member.mine(1)
        assertEquals(listOf("applied", "needs-information"), page.items.map { it.status })
        assertFalse(page.hasNext)
        requests().single().let {
            assertEquals("/api/resource-corrections?page=1", it.path)
            assertEquals("Bearer $session", it.getHeader("Authorization"))
        }
    }

    @Test fun aMemberSendsTheirSessionWhereItNamesThem() {
        reply("correction-submitted")
        member.submit(receipt, uri, "hours", words)
        assertEquals("Bearer $session", requests().single().getHeader("Authorization"))

        reply("correction-status")
        val checked = member.status(receipt)
        assertNoSession(requests().single())

        reply("correction-responded")
        member.respond(null, checked, CorrectionText(answer.getString("explanation")))
        requests().single().let {
            assertEquals("Bearer $session", it.getHeader("Authorization"))
            assertEquals(waiting, it.json().getString("id"))
            assertFalse(it.json().has("receipt"))
        }
        // Signed out, there is nothing to list or answer without a receipt, and nothing is asked.
        assertEquals("AUTHENTICATION_REQUIRED", assertThrows(MemberFailure::class.java) { anyone.mine(1) }.code)
        assertTrue(requests().isEmpty())
    }

    @Test fun providerChangesAndUnknownStatesAreReadWithoutLookingKnown() {
        val body = fixture("correction-status")
        body.getJSONObject("correction").put("status", "archived").put("response", JSONObject.NULL)
            .put("provider_answer", JSONObject().put("patch", JSONObject().put("openHours", "Sat 10-2")
                .put("contact", JSONObject().put("url", "https://example.org"))))
        reply(body)
        val checked = anyone.status(receipt)
        assertEquals("archived", checked.status)
        assertEquals("", checked.response)
        assertEquals(listOf("openHours" to "Sat 10-2", "url" to "https://example.org", "phone" to ""), checked.changes)
        reply(JSONObject().put("correction", JSONObject().put("id", "only")))
        assertEquals("INVALID_RESPONSE", assertThrows(MemberFailure::class.java) { anyone.status(receipt) }.code)
    }

    @Test fun aSecondTapWhileSendingMakesNoSecondRequest() {
        val held = Held()
        val model = model(io = held)
        model.fill()
        reply("correction-submitted")
        model.submit(uri)
        model.submit(uri)
        assertTrue(model.report().busy)
        // What is on its way cannot be edited.
        model.fill(CorrectionText("Something else entirely."))
        held.release()
        assertEquals(1, requests().size)
        assertTrue(model.report().sent)
        assertEquals(words, model.report().text)
        model.submit(uri)
        held.release()
        assertTrue(requests().isEmpty())
    }

    @Test fun aRetryAfterALostAnswerUsesTheSameReceipt() {
        val model = model()
        model.fill()
        drop()
        model.submit(uri)
        assertTrue(model.report().unanswered)
        assertEquals(R.string.member_offline, model.report().message)
        val first = model.report().receipt!!
        assertTrue(isReceipt(first))
        assertEquals(first, model.state.lookup(uri).receipt)
        // A refusal of the retry says nothing about the first try, so the receipt stays.
        reply(JSONObject(), 429)
        model.submit(uri)
        assertEquals(first, model.report().receipt)
        assertEquals(R.string.corrections_rate_limited, model.report().message)
        reply("correction-submitted")
        model.submit(uri)
        assertTrue(model.report().sent)
        assertEquals(listOf(first, first, first), requests().map { it.json().getString("receipt") })
        model.forget(uri)
        assertNull(model.report().receipt)
        assertEquals("", model.state.lookup(uri).receipt)
    }

    @Test fun changedWordsAfterALostAnswerCannotBecomeASecondReport() {
        val model = model()
        model.fill()
        drop()
        model.submit(uri)
        model.fill(CorrectionText("It opens on Sundays too."))
        refuse("conflict")
        model.submit(uri)
        val sent = requests()
        assertEquals(sent[0].json().getString("receipt"), sent[1].json().getString("receipt"))
        assertTrue(model.report().sent)
        assertEquals(R.string.corrections_conflict, model.report().message)
    }

    @Test fun aClearRefusalDropsTheReceiptAndTheNextSendMakesANewOne() {
        val model = model()
        model.fill()
        refuse("listing")
        model.submit(uri)
        assertNull(model.report().receipt)
        assertEquals(R.string.corrections_listing_unavailable, model.report().message)
        model.fill(CorrectionText(words.explanation))
        assertNull(model.report().message)
        refuse("invalid")
        model.submit(uri)
        val receipts = requests().map { it.json().getString("receipt") }
        assertEquals(2, receipts.toSet().size)
    }

    @Test fun incompleteWordsAreNotSent() {
        val model = model()
        listOf(CorrectionText("too short"), CorrectionText("x".repeat(2001)),
            CorrectionText(words.explanation, "example.org"), CorrectionText(words.explanation, "ftp://example.org"))
            .forEach { model.fill(it); model.submit(uri) }
        assertTrue(requests().isEmpty())
        assertTrue(CorrectionText(words.explanation).complete)
    }

    @Test fun aReceiptShowsItsReportAndAnswersTheReviewer() {
        val model = model()
        model.editReceipt("", "not a receipt")
        model.check("")
        assertTrue(requests().isEmpty())

        model.editReceipt("", " $receipt\n")
        refuse("receipt")
        model.check("")
        assertNull(model.state.lookup("").correction)
        assertEquals(R.string.corrections_receipt_unavailable, model.state.lookup("").message)

        reply("correction-status")
        model.check("")
        val correction = model.state.lookup("").correction!!
        requests()

        model.editFollowUp(correction.id, CorrectionText(answer.getString("explanation")))
        drop()
        model.respond(correction, "")
        assertEquals(R.string.corrections_followup_unanswered, model.state.followUp(correction.id).message)
        assertEquals(answer.getString("explanation"), model.state.followUp(correction.id).text.explanation)
        assertEquals(1, requests().size)

        // The first try arrived after all: the server says the report moved on, and it is read again.
        refuse("changed")
        val pending = fixture("correction-status").apply { getJSONObject("correction").put("status", "pending") }
        reply(pending)
        model.respond(correction, "")
        assertEquals(R.string.corrections_changed, model.state.followUp(correction.id).message)
        assertEquals("pending", model.state.lookup("").correction!!.status)
        requests().forEach(::assertNoSession)

        model.editReceipt("", "")
        assertNull(model.state.lookup("").correction)
    }

    @Test fun aMemberAnswersFromTheirListAndItIsReadAgain() {
        val model = model(member)
        reply("correction-mine")
        model.load(1)
        val correction = model.state.mine.items!!.first { it.status == "needs-information" }
        model.editFollowUp(correction.id, CorrectionText(answer.getString("explanation")))
        reply("correction-responded")
        reply("correction-mine")
        model.respond(correction, null)
        assertEquals(R.string.corrections_followup_sent, model.state.followUp(correction.id).message)
        assertEquals("", model.state.followUp(correction.id).text.explanation)
        assertEquals(listOf("GET", "POST", "GET"), requests().map { it.method })
    }

    @Test fun offlineKeepsTheListAndARefusedSessionDoesNot() {
        val model = model(member)
        reply("correction-mine")
        model.load(1)
        drop()
        model.load(1)
        assertEquals(2, model.state.mine.items!!.size)
        assertEquals(R.string.member_offline, model.state.mine.failure)
        reply(JSONObject().put("error", JSONObject().put("code", "AUTHENTICATION_REQUIRED")), 401)
        model.load(1)
        assertNull(model.state.mine.items)
        assertEquals(1, refusedSession)
    }

    @Test fun nothingPrivateReachesTextThatCouldBeLogged() {
        val model = model()
        model.fill()
        drop()
        model.submit(uri)
        val secret = model.report().receipt!!
        reply("correction-status")
        model.check(uri)
        val all = listOf(model.state, model.report(), model.state.lookup(uri), model.state.lookup(uri).correction,
            words).joinToString()
        assertFalse(all.contains(secret))
        assertFalse(all.contains("Saturdays"))
    }
}
