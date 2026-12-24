package org.example.patchwork.shell.safety

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.PublicApi
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.posting.contract
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Every answer here is one the server's own tests produced, or a small change to it. */
class SafetyTest {
    private val server = MockWebServer()
    private val base = "http://127.0.0.1:${server.port}/api"
    private var refusedSessions = 0
    private var startedOver = 0
    private val me = "did:plc:fictionalviewer"
    private val requests = contract("safety-requests")
    private val answers = contract("safety-answers")
    private val uri = requests.getJSONObject("report").getString("subjectUri")
    private val details = requests.getJSONObject("report").getString("details")
    private val other = requests.getJSONObject("block").getString("subjectDid")

    // Unconfined runs every step, requests included, before the action returns.
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val model = SafetyViewModel(SafetyApi(MemberApi(base, { "s".repeat(43) }, { refusedSessions++ })), me,
        { startedOver++ }, scope, Dispatchers.Unconfined)

    @After fun stop() = server.shutdown()

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(status: Int, code: String) = answer(JSONObject().put("error", JSONObject().put("code", code)), status)
    private fun refuse(name: String) = contract("safety-refusals").getJSONObject(name)
        .let { refuse(it.getInt("status"), it.getString("code")) }
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    private fun sent(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
    private fun RecordedRequest.key() = getHeader("Idempotency-Key")
    private fun RecordedRequest.json() = body.readUtf8()
    private val report get() = model.state.report!!
    private val block get() = model.state.block!!

    private fun write() {
        model.startReport(uri)
        model.edit(ReportReason.ABUSE, details)
    }

    @Test fun aReportSendsWhatTheServerTakesAndForgetsTheWords() {
        answer(answers.getJSONObject("reported"), 201)
        write()
        model.report()
        val request = sent()
        assertEquals("POST /api/reports", "${request.method} ${request.path}")
        val body = JSONObject(request.json())
        assertEquals(requests.getJSONObject("report").toString(),
            JSONObject().put("subjectUri", body["subjectUri"]).put("reason", body["reason"]).put("details", body["details"]).toString())
        assertEquals(3, body.length())
        assertEquals(Progress(done = true, message = R.string.safety_reported), report.progress)
        assertEquals("", report.details)
        assertNull(report.reason)
        assertEquals(0, startedOver)
    }

    @Test fun aReportNeedsAReasonAndLeavesOutEmptyDetails() {
        model.startReport(uri)
        model.report()
        assertEquals(0, server.requestCount)
        answer(answers.getJSONObject("reported").put("created", false))
        model.edit(ReportReason.SPAM, "   ")
        model.report()
        assertFalse(JSONObject(sent().json()).has("details"))
        assertEquals(R.string.safety_reported_already, report.progress.message)
        model.startReport(uri)
        model.edit(ReportReason.OTHER, "x".repeat(DETAILS_MAX + 5))
        assertEquals(DETAILS_MAX, report.details.length)
    }

    @Test fun onlyARecordCanBeReported() {
        assertEquals(other, author(uri))
        for (value in listOf(other, "", "at://$other", "at://$other/app.patchwork.aid.post", "https://example.test/a/b",
            "at://handle.example/a/b")) {
            assertNull(author(value))
            model.startReport(value)
            assertNull(model.state.report)
        }
    }

    @Test fun aRefusedReportKeepsTheWordsToCorrectAndALostAnswerKeepsTheSameReport() {
        refuse("reportSubject")
        write()
        model.report()
        assertEquals(Progress(message = R.string.safety_report_refused), report.progress)
        assertEquals(details, report.details)
        refuse(429, "RATE_LIMITED")
        model.report()
        assertEquals(R.string.safety_too_many, report.progress.message)
        drop()
        model.report()
        assertEquals(Progress(unconfirmed = true, message = R.string.safety_report_unconfirmed), report.progress)
        // The first try may have arrived, so the retry says exactly the same.
        model.edit(ReportReason.SPAM, "Something else")
        assertEquals(details, report.details)
        answer(answers.getJSONObject("reported"), 201)
        model.report()
        val tries = List(4) { sent() }
        assertEquals(1, tries.map { it.key() }.toSet().size)
        assertEquals(1, tries.map { it.json() }.toSet().size)
        assertTrue(report.progress.done)
    }

    @Test fun anotherReportGetsItsOwnKeyAndClosingForgetsTheWords() {
        repeat(2) { answer(answers.getJSONObject("reported"), 201) }
        write()
        model.report()
        model.close()
        assertEquals(SafetyState(), model.state)
        write()
        model.report()
        assertNotEquals(sent().key(), sent().key())
    }

    @Test fun anEndedSessionIsPassedOnAndAnUnreadableAnswerIsNotASuccess() {
        refuse("signedOut")
        write()
        model.report()
        assertEquals(1, refusedSessions)
        assertEquals(R.string.auth_expired, report.progress.message)
        for (body in listOf(JSONObject(), JSONObject().put("blockId", "1"), JSONObject().put("created", true))) {
            answer(body)
            model.startBlock(other, null)
            model.block()
            assertEquals(Progress(unconfirmed = true, message = R.string.safety_block_unconfirmed), block.progress)
        }
        assertTrue(model.state.blocked.isEmpty())
    }

    @Test fun aBlockIsAskedFirstAndThenClearsTheScreens() {
        answer(answers.getJSONObject("blocked"), 201)
        model.startBlock(other, "@helper.example.test")
        assertEquals(0, server.requestCount)
        assertEquals(0, startedOver)
        model.block()
        val request = sent()
        assertEquals("POST /api/blocks", "${request.method} ${request.path}")
        assertEquals(requests.getJSONObject("block").toString(), request.json())
        assertEquals(1, startedOver)
        assertEquals(setOf(other), model.state.blocked)
        assertEquals(Progress(done = true, message = R.string.safety_blocked), block.progress)
        // A finished question sends nothing more.
        model.block()
        assertEquals(1, server.requestCount)
        answer(answers.getJSONObject("blockedAgain"))
        model.startBlock(other, null)
        model.block()
        assertEquals(R.string.safety_blocked_already, block.progress.message)
        assertNotEquals(request.key(), sent().key())
    }

    @Test fun aLostAnswerToABlockClearsTheScreensAndKeepsItsKeyAfterClosing() {
        drop()
        model.startBlock(other, null)
        model.block()
        assertTrue(block.progress.unconfirmed)
        assertEquals(1, startedOver)
        assertTrue(model.state.blocked.isEmpty())
        model.close()
        model.startBlock(other, null)
        assertEquals(R.string.safety_block_unconfirmed, block.progress.message)
        answer(answers.getJSONObject("blocked"), 201)
        model.block()
        assertEquals(sent().key(), sent().key())
        assertEquals(setOf(other), model.state.blocked)
    }

    @Test fun aRefusedBlockChangesNothingAndNobodyBlocksThemselves() {
        model.startBlock(me, null)
        assertNull(model.state.block)
        refuse("blockSelf")
        model.startBlock(other, null)
        model.block()
        assertEquals(Progress(message = R.string.safety_block_refused), block.progress)
        assertEquals(0, startedOver)
        assertTrue(model.state.blocked.isEmpty())
    }

    @Test fun nothingPrivateReachesText() {
        write()
        val written = "$report ${model.state}"
        model.startBlock(other, "helper.example.test")
        val shown = written + block + model.state
        for (secret in listOf(details, other, uri, "helper")) assertFalse(shown.contains(secret))
    }

    private fun status() = serviceState(PublicApi(base))

    @Test fun theServiceStatusIsReadAndNeverGuessed() {
        val paused = contract("service-status-paused")
        answer(contract("service-status-running"))
        assertEquals(ServiceState(Service.RUNNING), status())
        answer(paused)
        assertEquals(ServiceState(Service.PAUSED, paused.getJSONObject("maintenance").getString("publicMessage")), status())
        assertNull(sent().getHeader("Authorization"))
        for (active in listOf("false", 0, JSONObject.NULL)) {
            answer(contract("service-status-running").apply { getJSONObject("maintenance").put("active", active) })
            assertEquals(Service.UNCLEAR, status().service)
        }
        answer(JSONObject())
        assertEquals(Service.UNCLEAR, status().service)
        refuse(503, "MAINTENANCE_STATE_UNAVAILABLE")
        assertEquals(Service.UNCLEAR, status().service)
        drop()
        assertEquals(Service.UNREACHABLE, status().service)
    }

    @Test fun aPauseLastsUntilTheServerSaysItIsOver() {
        var next = ServiceState(Service.PAUSED, "Fictional pause")
        val service = ServiceViewModel({ next }, scope, Dispatchers.Unconfined)
        assertEquals(Service.UNCHECKED, service.state.service)
        service.check()
        val paused = service.state
        for (unknown in listOf(Service.UNREACHABLE, Service.UNCLEAR)) {
            next = ServiceState(unknown)
            service.check()
            assertEquals(paused, service.state)
        }
        next = ServiceState(Service.RUNNING)
        service.check()
        assertEquals(ServiceState(Service.RUNNING), service.state)
        next = ServiceState(Service.UNREACHABLE)
        service.check()
        assertEquals(Service.UNREACHABLE, service.state.service)
    }
}
