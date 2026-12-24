package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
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

/** Changes from public sources, with a fixture server and a stand-in for the phone's unlock prompt. */
class SourceReviewJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })

    private val server = MockWebServer().apply { start() }
    private val api = MemberApi(server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {})
    private val session = object : AccountSession { override fun signInAgain(notice: String) = Unit }
    private var unlocks = 0
    private val lock = object : DeviceLock {
        override val secure = true
        override fun ask(answer: (Boolean) -> Unit): () -> Unit { unlocks++; answer(true); return {} }
    }
    private val opened = mutableListOf<String>()
    private val links = object : UriHandler { override fun openUri(uri: String) { opened += uri } }
    private val now = Instant.parse("2026-12-15T12:00:00Z")
    private val screen = MemberScreen("listingReview", R.string.review_title, listingReviewScreen.shown) { ListingReviewScreen(it, lock) { now } }
    private val member = checkNotNull(null.after(AuthState(AuthPhase.READY, "did:plc:fictionalreviewer", role = "moderator",
        signedInAt = Instant.now())) { Member(it, api, session) })
    private val pending = fixture("source-review-pending")
    private val decided = fixture("source-review-decided")

    @After fun stop() {
        compose.runOnUiThread { member.clear() }
        server.shutdown()
    }

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(name: String) = fixture("source-review-refusals").getJSONObject(name).let {
        answer(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(what: SemanticsMatcher) =
        compose.waitUntil(10_000) { compose.onAllNodes(what).fetchSemanticsNodes().isNotEmpty() }
    private fun click(tag: String) = node(tag).performScrollTo().performClick()
    private fun openItem(index: Int) {
        answer(pending)
        click("review.open.$index")
        await(hasTestTag("review.look") and isEnabled())
    }
    private fun showSources() {
        await(hasTestTag("review.open.0"))
        answer(pending)
        click("review.part")
        node("review.part.SOURCES").performClick()
        await(hasTestTag("review.open.3"))
    }
    private fun without(index: Int) = JSONObject(pending.toString()).apply { getJSONArray("items").remove(index) }

    @Test fun aReviewerComparesAppliesAndDismissesOneChangeAtATime() {
        answer(fixture("listing-review-corrections"))
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides links) {
                MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MemberArea(member, true, listOf(screen), screen, {}) {} } }
            }
        }
        showSources()
        openItem(0)
        node("review.compare.phone").performScrollTo()
        compose.onNodeWithText("202-555-0100", substring = true).assertExists()
        compose.onNodeWithText("202-555-0199", substring = true).assertExists()
        // The page opens only after a question.
        click("review.evidence")
        assertTrue(opened.isEmpty())
        node("review.leave.confirm").performClick()
        assertEquals(listOf("https://resources.example.test/source"), opened)

        click("review.choice")
        node("review.choice.APPLY").performClick()
        node("review.reason").assertDoesNotExist()
        click("review.save")
        node("review.effect.phone").assertTextContains("202-555-0199", substring = true)
        node("review.effect.website").assertExists()
        refuse("listingChanged")
        answer(pending)
        node("review.question.confirm").performClick()
        await(hasTestTag("review.refusal"))
        node("review.refusal").performScrollTo().assertTextEquals(app.getString(R.string.source_refused_listing))
        await(hasTestTag("review.look") and isEnabled())
        answer(pending)
        click("review.close")
        await(hasTestTag("review.open.3"))

        openItem(1)
        node("review.applyNote").performScrollTo().assertTextEquals(app.getString(R.string.source_apply_none))
        click("review.choice")
        node("review.choice.APPLY").assertDoesNotExist()
        node("review.choice.DISMISS").performClick()
        node("review.save").performScrollTo().assertIsNotEnabled()
        node("review.reason").performScrollTo().performTextInput("The fictional page confirms it.")
        click("review.save")
        answer(decided.getJSONObject("dismissed"))
        answer(without(1))
        node("review.question.confirm").performClick()
        await(hasTestTag("review.recorded"))
        // Back in the list. The next change is not open.
        node("review.look").assertDoesNotExist()
        assertEquals(1, unlocks)
    }

    /** On a narrow phone, with large text, in Spanish. */
    @Test fun aNarrowSpanishScreenReachesEveryControl() {
        val spanish = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val context = app.createConfigurationContext(spanish)
        answer(fixture("listing-review-corrections"))
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides spanish,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) { MemberArea(member, true, listOf(screen), screen, {}) {} }
                }
            }
        }
        showSources()
        openItem(1)
        click("review.rest")
        for (tag in listOf("review.compare.phone", "review.why.2", "review.evidence", "review.service.0", "review.choice", "review.reason",
            "review.save")) node(tag).performScrollTo().assertIsDisplayed()
        node("review.applyNote").assertTextEquals(context.getString(R.string.source_apply_none))
    }
}
