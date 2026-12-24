package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.corrections.*
import org.example.patchwork.shell.listing.*
import org.example.patchwork.shell.member.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The corrections journeys: the real screens and requests, answered from the shared wire fixtures. */
class CorrectionsJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int) = instrumentation.targetContext.getString(id)
    private fun json(body: JSONObject, status: Int = 200) =
        MockResponse().setResponseCode(status).setBody(body.toString())
    private fun refusal(name: String) = fixture("correction-refusals").getJSONObject(name).let {
        json(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }
    private val offline = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    private val submit = fixture("correction-requests").getJSONObject("submit")
    private val answer = fixture("correction-requests").getJSONObject("respond")
    private val uri = submit.getString("resourceUri")
    private val receipt = submit.getString("receipt")

    @Volatile private var change = offline
    @Volatile private var status = json(fixture("correction-status"))
    @Volatile private var mine = json(fixture("correction-mine"))
    private val sent = LinkedBlockingQueue<Pair<String?, JSONObject>>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.method == "GET" -> mine
                request.path == "/api/resource-corrections/status" -> status
                else -> change.also {
                    sent.add(request.getHeader("Authorization") to JSONObject(request.body.readUtf8()))
                }
            }
        }
        start()
    }
    private val base = server.url("/api").newBuilder().host("127.0.0.1").build().toString()
    private val member = Member("did:example:mobile-fixture", MemberApi(base, { "s".repeat(43) }, {}))

    @After fun stop() {
        compose.runOnUiThread { member.viewModelStore.clear() }
        server.shutdown()
    }

    private fun content(language: String = "en", scale: Float = 1f, body: @Composable () -> Unit) = compose.setContent {
        val configuration = Configuration(LocalConfiguration.current).apply {
            setLocales(LocaleList.forLanguageTags(language))
            fontScale = scale
        }
        CompositionLocalProvider(
            LocalContext provides LocalContext.current.createConfigurationContext(configuration),
            LocalConfiguration provides configuration,
            // A listing asks for the location permission, which needs the activity behind the translated context.
            LocalActivityResultRegistryOwner provides compose.activity,
            LocalDensity provides Density(LocalDensity.current.density, scale)
        ) {
            MaterialTheme {
                Column(Modifier.width(320.dp).fillMaxHeight().verticalScroll(rememberScrollState())) { body() }
            }
        }
    }
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(tag: String) =
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun click(tag: String) = node(tag).performScrollTo().performClick()
    private fun type(tag: String, value: String) = node(tag).performScrollTo().performTextReplacement(value)
    private fun secure() = compose.runOnIdle {
        compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    private fun anonymousReport(language: String = "en", scale: Float = 1f) {
        val model = compose.runOnUiThread { CorrectionsViewModel(CorrectionsApi(base)) }
        content(language, scale) { ReportPanel(uri, model.state, model) }
    }

    @Test fun someoneSignedOutReportsThroughALostConnectionAndCopiesAReceipt() {
        anonymousReport()
        node("corrections.explanation").assertDoesNotExist()
        click("corrections.report.open")
        assertFalse(secure())
        node("corrections.submit").performScrollTo().assertIsNotEnabled()
        type("corrections.explanation", "too short")
        node("corrections.submit").performScrollTo().assertIsNotEnabled()
        click("corrections.category")
        compose.onNodeWithTag("corrections.category.hours").performClick()
        type("corrections.explanation", submit.getString("explanation"))
        type("corrections.source", "example.org")
        node("corrections.submit").performScrollTo().assertIsNotEnabled()
        type("corrections.source", submit.getString("sourceUrl"))

        click("corrections.submit")
        await("corrections.unanswered")
        node("corrections.message").assertTextEquals(text(R.string.member_offline))
        node("corrections.code").performScrollTo().assertIsDisplayed()
        assertTrue(secure())

        change = json(fixture("correction-submitted"))
        click("corrections.submit")
        await("corrections.sent")
        node("corrections.submit").assertDoesNotExist()
        val (first, second) = sent.take() to sent.take()
        assertNull(first.first)
        assertNull(second.first)
        assertEquals("hours", second.second.getString("category"))
        assertEquals(first.second.getString("receipt"), second.second.getString("receipt"))
        node("corrections.code").assertTextEquals(first.second.getString("receipt"))
        node("corrections.copy").performScrollTo().assertIsEnabled().performClick()

        click("corrections.forget")
        node("corrections.code").assertDoesNotExist()
        node("corrections.explanation").performScrollTo().assertIsDisplayed()
        assertFalse(secure())
    }

    @Test fun aReceiptShowsTheDecisionAndAnswersTheReviewer() {
        val model = compose.runOnUiThread { CorrectionsViewModel(CorrectionsApi(base)) }
        content { ReceiptCheckPanel("", model.state, model) }
        node("corrections.check").assertIsNotEnabled()
        type("corrections.receipt", "0123")
        node("corrections.check").performScrollTo().assertIsNotEnabled()
        type("corrections.receipt", receipt)
        assertTrue(secure())

        status = refusal("receipt")
        click("corrections.check")
        await("corrections.lookup.message")
        node("corrections.lookup.message").assertTextEquals(text(R.string.corrections_receipt_unavailable))
        node("corrections.card").assertDoesNotExist()

        status = json(fixture("correction-status"))
        click("corrections.check")
        await("corrections.card")
        node("corrections.status").assertTextEquals(text(R.string.corrections_status_needs_information))
        node("corrections.followup.send").performScrollTo().assertIsNotEnabled()
        type("corrections.followup.explanation", answer.getString("explanation"))
        change = json(fixture("correction-responded"))
        status = json(fixture("correction-status").apply { getJSONObject("correction").put("status", "applied") })
        click("corrections.followup.send")
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(text(R.string.corrections_status_applied)).fetchSemanticsNodes().isNotEmpty()
        }
        node("corrections.followup.send").assertDoesNotExist()
        node("corrections.followup.message").performScrollTo()
            .assertTextEquals(text(R.string.corrections_followup_sent))
        val (session, body) = sent.take()
        assertNull(session)
        assertEquals(receipt, body.getString("receipt"))

        click("corrections.clear")
        node("corrections.card").assertDoesNotExist()
        assertFalse(secure())
    }

    @Test fun aMemberSeesTheirReportsWithoutAReceipt() {
        mine = offline
        content {
            var open by remember { mutableStateOf<MemberScreen?>(null) }
            MemberArea(member, true, listOf(correctionsScreen), open, { open = it }) {}
        }
        click("member.corrections")
        await("corrections.mine.error")
        node("corrections.mine.empty").assertDoesNotExist()

        mine = json(JSONObject("""{"items":[],"page":1,"hasNextPage":false}"""))
        click("corrections.mine.retry")
        await("corrections.mine.empty")

        mine = json(fixture("correction-mine"))
        click("corrections.mine.refresh")
        await("corrections.card")
        compose.onAllNodesWithTag("corrections.card").assertCountEquals(2)
        compose.onNodeWithText(text(R.string.corrections_status_applied)).performScrollTo().assertIsDisplayed()
        node("corrections.code").assertDoesNotExist()
        change = json(fixture("correction-responded"))
        type("corrections.followup.explanation", answer.getString("explanation"))
        click("corrections.followup.send")
        await("corrections.followup.message")
        val (session, body) = sent.take()
        assertEquals("Bearer " + "s".repeat(43), session)
        assertFalse(body.has("receipt"))
    }

    @Test fun theListingOffersAReportExceptForDemonstrations() {
        val card = fixture("listing-detail")
        val listing = ListingDecoder.decode(card, "at://did:plc:patchwork-public-catalog/" +
            "app.patchwork.directory.resource/fictional-community-kitchen", Instant.parse("2026-11-16T12:00:00Z"))
        var shown by mutableStateOf(listing)
        content {
            ListingPanel(ListingState(ListingTarget(shown.uri, "all"), shown), "https://web.example.test", {}, { true }, {},
                { resource -> ReportPanel(resource, CorrectionsState(), NoActions) })
        }
        node("corrections.report.open").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { shown = listing.copy(origin = "synthetic") }
        node("corrections.report.open").assertDoesNotExist()
    }

    @Test fun theFormFitsASmallScreenWithLargeSpanishText() {
        anonymousReport("es", 2f)
        click("corrections.report.open")
        listOf("corrections.category", "corrections.explanation", "corrections.source", "corrections.submit",
            "corrections.receipt", "corrections.check").forEach { node(it).performScrollTo().assertIsDisplayed() }
        compose.onNodeWithText("¿Qué necesita corrección?").assertExists()
    }

    private object NoActions : CorrectionsActions {
        override fun editReport(uri: String, category: String, text: CorrectionText) = Unit
        override fun submit(uri: String) = Unit
        override fun forget(uri: String) = Unit
        override fun editReceipt(place: String, receipt: String) = Unit
        override fun check(place: String) = Unit
        override fun editFollowUp(id: String, text: CorrectionText) = Unit
        override fun respond(correction: Correction, place: String?) = Unit
        override fun load(page: Int) = Unit
    }
}
