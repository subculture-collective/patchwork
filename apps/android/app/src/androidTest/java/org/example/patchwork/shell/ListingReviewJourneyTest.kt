package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.example.patchwork.shell.auth.*
import org.example.patchwork.shell.listingreview.*
import org.example.patchwork.shell.member.*
import org.example.patchwork.shell.moderation.DeviceLock
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The listing reviewers' screens with a fixture server and a stand-in for the phone's unlock prompt. */
class ListingReviewJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int) = app.getString(id)

    private val server = MockWebServer().apply { start() }
    private val api = MemberApi(server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {})
    private val session = object : AccountSession { override fun signInAgain(notice: String) = Unit }
    private var unlocks = 0
    private val lock = object : DeviceLock {
        override val secure = true
        override fun ask(answer: (Boolean) -> Unit): () -> Unit { unlocks++; answer(true); return {} }
    }
    // The evidence in the fixtures is current on this day.
    private val now = Instant.parse("2026-12-15T12:00:00Z")
    private val screen = MemberScreen("listingReview", R.string.review_title, listingReviewScreen.shown) { ListingReviewScreen(it, lock) { now } }
    private fun member(role: String) = checkNotNull(null.after(
        AuthState(AuthPhase.READY, "did:plc:fictionalreviewer", role = role, signedInAt = Instant.now())) { Member(it, api, session) })
    private var current: Member? = null

    private val corrections = fixture("listing-review-corrections")
    private val claims = fixture("listing-review-claims")
    private val evidence = fixture("listing-review-evidence")
    private val requests = fixture("listing-review-requests")
    private val decided = fixture("listing-review-decided")
    private val refusals = fixture("listing-review-refusals")
    private val reason = "The fictional page confirms it."

    @After fun stop() {
        compose.runOnUiThread { current?.clear() }
        server.shutdown()
    }

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(name: String) = refusals.getJSONObject(name).let {
        answer(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }
    private fun open(member: Member) {
        current = member
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { MemberArea(member, true, listOf(screen), screen, {}) {} }
            }
        }
    }
    private fun sent() = checkNotNull(server.takeRequest(10, TimeUnit.SECONDS))
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(what: SemanticsMatcher) =
        compose.waitUntil(10_000) { compose.onAllNodes(what).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitTag(tag: String) = await(hasTestTag(tag))
    private fun awaitItem() = await(hasTestTag("review.look") and isEnabled())
    private fun click(tag: String) = node(tag).performScrollTo().performClick()
    private fun openItem(index: Int, answer: JSONObject) {
        answer(answer)
        click("review.open.$index")
        awaitItem()
    }
    private fun show(part: Part, answer: JSONObject) {
        answer(answer)
        click("review.part")
        node("review.part.$part").performClick()
        awaitTag("review.open.0")
    }
    private fun choose(choice: Choice) {
        click("review.choice")
        node("review.choice.$choice").performClick()
    }
    private fun decide(choice: Choice) {
        choose(choice)
        node("review.reason").performScrollTo().performTextReplacement(reason)
        click("review.save")
    }
    private fun confirm() = node("review.question.confirm").performClick()

    @Test fun aCorrectionIsAppliedAfterAConfirmationAndTheListKeepsItsPlace() {
        answer(corrections)
        open(member("moderator"))
        awaitTag("review.open.2")
        openItem(2, corrections)
        node("review.save").performScrollTo().assertIsNotEnabled()
        answer(fixture("listing-detail"))
        choose(CorrectionChoice.APPLY)
        click("review.loadListing")
        awaitTag("review.published")
        node("review.reason").performScrollTo().performTextInput(reason)
        click("review.save")
        node("review.question.choice").assertTextEquals(text(R.string.corrections_status_applied))
        node("review.question.effect").assertTextEquals(text(R.string.review_apply_effect))
        assertEquals(3, server.requestCount)
        answer(decided.getJSONObject("correction"))
        answer(JSONObject(corrections.toString()).apply { getJSONArray("items").remove(2) })
        confirm()
        awaitTag("review.recorded")
        assertEquals(1, unlocks)
        repeat(3) { sent() }
        val body = JSONObject(sent().body.readUtf8())
        val expected = requests.getJSONObject("providerAnswerApplied")
        assertEquals(expected.getJSONObject("patch").toString(), body.getJSONObject("patch").toString())
        assertEquals(expected.getString("expectedUpdatedAt"), body.getString("expectedUpdatedAt"))
        // The opened row is gone. The message stands where it was, at the end of what is left.
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("review.open.2")).fetchSemanticsNodes().isEmpty() }
        node("review.recorded").assertIsDisplayed()
    }

    @Test fun aClaimDecidedBySomeoneElseMustBeReadAgain() {
        answer(corrections)
        open(member("admin"))
        awaitTag("review.open.0")
        show(Part.CLAIMS, claims)
        // The second claim is from the reviewer's own organization.
        openItem(1, claims)
        node("review.noChoices").performScrollTo().assertTextEquals(text(R.string.review_independent_claim))
        node("review.save").assertDoesNotExist()
        answer(claims)
        click("review.close")
        awaitTag("review.open.0")
        openItem(0, claims)
        decide(ClaimChoice.APPROVE)
        refuse("claimDecided")
        answer(JSONObject(claims.toString()).apply { getJSONArray("claims").getJSONObject(0).put("status", "denied") })
        confirm()
        awaitTag("review.notice.CHANGED")
        awaitItem()
        node("review.noChoices").performScrollTo().assertTextEquals(text(R.string.review_claim_closed))
        node("review.sendAgain").assertDoesNotExist()
    }

    @Test fun aServiceIsReviewedFactByFactAndARefusedSelfReviewIsExplained() {
        answer(corrections)
        open(member("moderator"))
        awaitTag("review.open.0")
        show(Part.SERVICES, fixture("listing-review-services"))
        answer(evidence)
        click("review.open.0")
        awaitTag("review.fact.fictional-meals:hours")
        node("review.collector.fictional-meals:hours").performScrollTo()
            .assertTextEquals(app.getString(R.string.review_collected_source, "fictional-import"))
        node("review.missing").performScrollTo().assertIsDisplayed()
        node("review.source.fictional-meals:hours").performScrollTo().assertIsDisplayed()
        // Each fact has its own button, and there is none for all of them.
        node("review.open.5").performScrollTo().assertIsDisplayed()
        openItem(2, evidence)
        node("review.acceptNote").performScrollTo().assertTextEquals(text(R.string.review_accept_blocked))
        click("review.choice")
        node("review.choice.ACCEPT").assertDoesNotExist()
        node("review.choice.REJECT").performClick()
        answer(evidence)
        click("review.close")
        awaitTag("review.open.4")
        openItem(4, evidence)
        decide(FactChoice.ACCEPT)
        refuse("independent")
        confirm()
        awaitTag("review.refusal")
        node("review.refusal").performScrollTo().assertTextEquals(text(R.string.review_independent_fact))
        node("review.reason").performScrollTo().assertTextContains(reason)
    }

    @Test fun aMemberWithoutTheRoleDoesNotSeeTheEntry() {
        var shown by mutableStateOf(member("user"))
        var opened by mutableStateOf<MemberScreen?>(null)
        compose.setContent {
            MaterialTheme { Column { MemberArea(shown, true, listOf(screen), opened, { opened = it }) { Text("account") } } }
        }
        node("member.listingReview").assertDoesNotExist()
        compose.runOnIdle { shown = member("moderator").also { current = it } }
        node("member.listingReview").assertIsDisplayed()
        compose.runOnIdle { shown = member("user").also { current = it }; opened = screen }
        node("review.denied").assertTextEquals(text(R.string.moderation_denied))
        assertEquals(0, server.requestCount)
    }

    /** On a narrow phone, with large text, in Spanish. The server also says that this person is no reviewer after all. */
    @Test fun aNarrowSpanishScreenReachesEveryControl() {
        val spanish = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val context = app.createConfigurationContext(spanish)
        answer(corrections)
        val reviewer = member("moderator").also { current = it }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides spanish,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        MemberArea(reviewer, true, listOf(screen), screen, {}) {}
                    }
                }
            }
        }
        awaitTag("review.open.0")
        openItem(0, corrections)
        choose(CorrectionChoice.APPLY)
        for (tag in listOf("review.look", "review.choice", "review.loadListing", "review.field", "review.value.NAME",
            "review.sourceUrl", "review.reason", "review.save")) node(tag).performScrollTo().assertIsDisplayed()
        node("review.save").assertTextEquals(context.getString(R.string.review_save))
        refuse("notReviewer")
        click("review.look")
        awaitTag("review.denied")
        node("review.denied").assertTextEquals(context.getString(R.string.moderation_denied))
    }
}
