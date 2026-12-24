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
import org.example.patchwork.shell.member.*
import org.example.patchwork.shell.moderation.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The moderators' screens with a fixture server and a stand-in for the phone's unlock prompt. */
class ModerationJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int) = app.getString(id)

    private val server = MockWebServer().apply { start() }
    private val api = MemberApi(server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {})
    private var signedOut: String? = null
    private val session = object : AccountSession { override fun signInAgain(notice: String) { signedOut = notice } }
    private var unlocks = 0
    private val lock = object : DeviceLock {
        override val secure = true
        override fun ask(answer: (Boolean) -> Unit): () -> Unit { unlocks++; answer(true); return {} }
    }
    private val screen = MemberScreen("moderation", R.string.moderation_title, moderationScreen.shown) { ModerationScreen(it, lock) }
    private fun member(role: String, signedInAt: Instant = Instant.now()) = checkNotNull(null.after(
        AuthState(AuthPhase.READY, "did:example:fictional-moderator", role = role, signedInAt = signedInAt)) { Member(it, api, session) })
    private var current: Member? = null

    private val queue = fixture("moderation-queue")
    private val post = queue.getJSONArray("results").getJSONObject(0)
    private val nothing = JSONObject("""{"total":0,"results":[]}""")

    @After fun stop() {
        compose.runOnUiThread { current?.clear() }
        server.shutdown()
    }

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun open(member: Member) {
        current = member
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { MemberArea(member, true, listOf(screen), screen, {}) {} }
            }
        }
    }
    private fun openPost() {
        answer(queue)
        open(member("moderator"))
        awaitTag("moderation.open.0")
        answer(JSONObject().put("item", post)); answer(nothing)
        click("moderation.open.0")
        awaitIdleCase()
        repeat(3) { sent() }
    }
    private fun sent() = checkNotNull(server.takeRequest(10, TimeUnit.SECONDS))
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun awaitTag(tag: String) =
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitIdleCase() = compose.waitUntil(10_000) {
        compose.onAllNodes(hasTestTag("moderation.look") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }
    private fun click(tag: String) = node(tag).performScrollTo().performClick()

    @Test fun aCaseIsDecidedWithAReasonAfterAConfirmation() {
        openPost()
        node("moderation.action.DELIST").performScrollTo().assertIsNotEnabled()
        node("moderation.action.RESTORE").assertDoesNotExist()
        node("moderation.reason").performScrollTo().performTextInput("Fictional reason")
        click("moderation.action.DELIST")
        node("moderation.question.case").assertTextEquals("Fictional request: https://example.org/ride")
        node("moderation.question.action").assertTextEquals(text(R.string.moderation_delist))
        node("moderation.question.effect").assertTextEquals(text(R.string.moderation_delist_effect))
        assertEquals(3, server.requestCount)
        answer(fixture("moderation-decided"))
        answer(fixture("moderation-decided")); answer(fixture("moderation-audit"))
        node("moderation.question.confirm").performClick()
        awaitTag("moderation.notice.RECORDED")
        assertEquals(1, unlocks)
        val body = JSONObject(sent().body.readUtf8())
        assertEquals("delist", body.getString("action"))
        assertEquals("Fictional reason", body.getString("reason"))
        awaitTag("moderation.action.RESTORE")
        compose.onNodeWithText("Fictional reason: it asks for payment first", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun aCaseSomeoneElseDecidedShowsTheirDecision() {
        openPost()
        node("moderation.reason").performScrollTo().performTextInput("Fictional reason")
        click("moderation.action.SUSPEND")
        val conflict = fixture("moderation-conflict")
        answer(conflict.getJSONObject("body"), conflict.getInt("status"))
        answer(fixture("moderation-decided")); answer(fixture("moderation-audit"))
        node("moderation.question.confirm").performClick()
        awaitTag("moderation.notice.DECIDED_BY_OTHER")
        node("moderation.other").performScrollTo().assert(hasAnyDescendant(hasText(text(R.string.moderation_delist))))
        node("moderation.sendAgain").assertDoesNotExist()
        assertEquals(6, server.requestCount)
    }

    @Test fun aMemberWithoutTheRoleDoesNotSeeTheEntry() {
        var shown by mutableStateOf(member("user"))
        var opened by mutableStateOf<MemberScreen?>(null)
        compose.setContent {
            MaterialTheme { Column { MemberArea(shown, true, listOf(screen), opened, { opened = it }) { Text("account") } } }
        }
        node("member.moderation").assertDoesNotExist()
        compose.runOnIdle { shown = member("moderator").also { current = it } }
        node("member.moderation").assertIsDisplayed()
        // Someone who loses the role while the screen is open.
        compose.runOnIdle { shown = member("user").also { current = it }; opened = screen }
        node("moderation.denied").assertTextEquals(text(R.string.moderation_denied))
        assertEquals(0, server.requestCount)
    }

    /** On a narrow phone, with large text, in Spanish. */
    @Test fun aPauseNeedsAConfirmationAndShowsWhatTheServerSays() {
        val spanish = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val context = app.createConfigurationContext(spanish)
        answer(queue)
        val moderator = member("admin", Instant.now().minusSeconds(3600)).also { current = it }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides spanish,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        MemberArea(moderator, true, listOf(screen), screen, {}) {}
                    }
                }
            }
        }
        awaitTag("moderation.open.0")
        for (tag in listOf("moderation.status", "moderation.priority", "moderation.appeal", "moderation.type", "moderation.open.2"))
            node(tag).performScrollTo().assertIsDisplayed()
        answer(fixture("service-status-running"))
        click("moderation.pause")
        awaitTag("pause.ask")
        node("pause.state").assertTextEquals(context.getString(R.string.moderation_pause_running))
        // The sign-in is an hour old, and the screen says so before anything is typed.
        click("pause.signInAgain")
        assertEquals(SIGN_IN_AGAIN_SERVICE, signedOut)
        node("pause.ask").performScrollTo().assertIsNotEnabled()
        click("pause.reason.INTEGRITY")
        click("pause.ask")
        assertEquals(2, server.requestCount)
        // The server is what counts: here it accepts, and only its next answer is shown as the state.
        answer(fixture("service-status-paused")); answer(fixture("service-status-paused"))
        node("pause.question.confirm").performClick()
        awaitTag("pause.resume")
        node("pause.state").performScrollTo().assertTextEquals(context.getString(R.string.moderation_pause_active))
        repeat(2) { sent() }
        assertEquals("/api/maintenance/declare", sent().path)
        assertEquals("/api/maintenance", sent().path)
    }
}
