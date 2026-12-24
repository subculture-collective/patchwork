package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.ComponentActivity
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
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.auth.AuthPhase
import org.example.patchwork.shell.auth.AuthState
import org.example.patchwork.shell.inbox.inboxScreen
import org.example.patchwork.shell.member.*
import org.example.patchwork.shell.outcomes.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The outcomes journey: a completed connection in the real screen, answered from the shared wire fixtures. */
class OutcomesJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val me = "did:plc:fictionalowner"

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int) = instrumentation.targetContext.getString(id)
    private fun json(body: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(body.toString())
    private fun refusal(name: String) = fixture("outcome-refusals").getJSONObject(name)
        .let { json(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status")) }
    private val dropped = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    private val connectionId get() = fixture("inbox-mine").getJSONArray("connections").getJSONObject(0).getString("id")
    // The outcome fixtures are about their own connection, so they are moved to the one on screen.
    private fun feedback() = fixture("outcome-recorded").getJSONObject("feedback").put("connectionId", connectionId)

    @Volatile private var recorded = false
    @Volatile private var sessionEnded = false
    /** How the next tries at sending are answered. */
    private val sendAnswers = CopyOnWriteArrayList<() -> MockResponse>()
    private val sends = CopyOnWriteArrayList<Pair<String?, String>>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                return when {
                    sessionEnded -> json(JSONObject().put("error", JSONObject().put("code", "AUTHENTICATION_REQUIRED")), 401)
                    path == "/api/outcomes" -> {
                        sends += request.getHeader("Idempotency-Key") to request.body.readUtf8()
                        sendAnswers.removeAt(0)()
                    }
                    path == "/api/outcomes/mine" -> json(JSONObject().put("feedback",
                        JSONArray().apply { if (recorded) put(feedback()) }))
                    path == "/api/coordination/mine" -> json(fixture("inbox-mine").apply {
                        getJSONArray("connections").getJSONObject(0).put("status", "completed")
                    })
                    path.startsWith("/api/inbox") -> json(fixture("inbox"))
                    path.startsWith("/api/identity/handles") -> json(JSONObject().put("handles", JSONObject()))
                    path.startsWith("/api/query/aid-post") -> json(fixture("coordination-post"))
                    else -> dropped
                }
            }
        }
        start()
    }
    private fun signIn(did: String) = Member(did, MemberApi(
        server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {}))
    private var member: Member? by mutableStateOf(signIn(me))

    @After fun stop() {
        compose.runOnUiThread { member?.viewModelStore?.clear() }
        server.shutdown()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(matcher: SemanticsMatcher) =
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitTag(tag: String) = await(hasTestTag(tag))
    private fun click(tag: String) = node(tag).performScrollTo().performClick()
    private fun comment() = node("outcomes.comment").performScrollTo()

    private fun showApp() = compose.setContent {
        var open by remember { mutableStateOf<MemberScreen?>(null) }
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                MemberArea(member, true, listOf(inboxScreen), open, { open = it }) {}
            }
        }
    }

    private fun openConnection() {
        click("member.inbox")
        awaitTag("inbox.connection")
        click("inbox.connection")
        awaitTag("outcomes.send")
    }

    /** A choice in an open menu is in a popup, which does not scroll. */
    private fun choose(tag: String, choice: String) {
        click(tag)
        node("$tag.$choice").performClick()
    }

    @Test fun outcomeJourneyRecordsOnceAndReadsItBack() {
        sendAnswers += { dropped }
        sendAnswers += {
            recorded = true
            json(fixture("outcome-recorded").put("feedback", feedback()), 201)
        }
        showApp()
        openConnection()
        node("outcomes.readers").assertTextEquals(text(R.string.outcomes_readers))
        node("crisis.911").assertDoesNotExist()

        // Nothing is chosen for the member, and nothing is sent until they have chosen.
        click("outcomes.send")
        await(hasText(text(R.string.outcomes_choose_both)))
        assertTrue(sends.isEmpty())
        choose("outcomes.outcome", "PARTIALLY")
        choose("outcomes.rating", "3")
        comment().performTextInput("Half of the fictional groceries arrived.")
        // Feeling unsafe leads to people who can help now.
        click("outcomes.safety")
        node("crisis.911").performScrollTo().assertIsDisplayed()

        click("outcomes.send")
        await(hasText(text(R.string.outcomes_unconfirmed)))
        comment().assertTextContains("Half of the fictional groceries arrived.")

        click("outcomes.send")
        awaitTag("outcomes.commentIs")
        assertEquals(sends[0], sends[1])
        node("outcomes.send").assertDoesNotExist()
        node("outcomes.comment").assertDoesNotExist()
        node("outcomes.flagged").assertExists()
        node("crisis.911").assertExists()
        await(hasText(text(R.string.outcomes_recorded_safety)))

        // An ended session leaves nothing of it on screen.
        sessionEnded = true
        click("inbox.refresh")
        await(hasText(text(R.string.auth_expired)))
        node("outcomes.section").assertDoesNotExist()
        compose.onNodeWithText("fictional groceries", substring = true).assertDoesNotExist()
    }

    @Test fun aRefusalKeepsTheWordsAndAnotherAccountNeverSeesThem() {
        sendAnswers += { refusal("notCompleted") }
        sendAnswers += {
            recorded = true
            refusal("alreadyRecorded")
        }
        showApp()
        openConnection()
        choose("outcomes.outcome", "SUCCESSFUL")
        choose("outcomes.rating", "5")
        comment().performTextInput("A fictional private note")
        click("outcomes.send")
        await(hasText(text(R.string.outcomes_refused_not_completed)))
        comment().assertTextContains("A fictional private note")

        // Someone else signs in on this phone, and then the first person returns.
        for (did in listOf("did:plc:fictionalhelper", me)) {
            compose.runOnUiThread { member = member.after(AuthState(AuthPhase.READY, did), ::signIn) }
            compose.waitForIdle()
            compose.onNodeWithText("A fictional private note", substring = true).assertDoesNotExist()
        }
        // The open screen belongs to the new member, and starts empty.
        awaitTag("inbox.connection")
        click("inbox.connection")
        awaitTag("outcomes.send")
        compose.onNodeWithText("A fictional private note", substring = true).assertDoesNotExist()

        // One recorded elsewhere cannot be replaced; the recorded one is shown.
        choose("outcomes.outcome", "SUCCESSFUL")
        choose("outcomes.rating", "5")
        click("outcomes.send")
        awaitTag("outcomes.ratingIs")
        await(hasText(text(R.string.outcomes_refused_already)))
        node("outcomes.ratingIs").assertTextContains("3", substring = true)
        node("outcomes.send").assertDoesNotExist()
    }

    private var state by mutableStateOf(OutcomesState())
    private val done = mutableListOf<String>()
    private val actions = object : OutcomeActions {
        override fun reload() { done += "reload" }
        override fun edit(connectionId: String, draft: Draft) { done += "edit $connectionId" }
        override fun send(connectionId: String) { done += "send $connectionId" }
    }
    private fun now(next: OutcomesState) = compose.runOnIdle { state = next }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val context = instrumentation.targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        state = OutcomesState(loading = true)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) {
                            OutcomePanel("connection", state, actions)
                        }
                    }
                }
            }
        }
        node("outcomes.loading").assertExists()
        node("outcomes.send").assertDoesNotExist()
        now(OutcomesState(loadFailure = R.string.member_offline))
        node("outcomes.error").assertExists()
        click("outcomes.retry")

        now(OutcomesState(records = emptyList(), drafts = mapOf("connection" to Draft(unsafe = true))))
        for (tag in listOf("outcomes.once", "outcomes.readers", "outcomes.outcome", "outcomes.rating",
            "outcomes.comment", "outcomes.safety", "outcomes.safetyExplained", "outcomes.help", "crisis.911",
            "crisis.988", "outcomes.send")) node(tag).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(spanish.getString(R.string.outcomes_safety)).assertExists()
        click("outcomes.send")

        now(OutcomesState(records = emptyList(), sending = "connection"))
        for (tag in listOf("outcomes.outcome", "outcomes.rating", "outcomes.comment", "outcomes.safety", "outcomes.send"))
            node(tag).assertIsNotEnabled()

        now(OutcomesState(records = listOf(Feedback("connection", null, 2, "Una nota ficticia", false,
            "2026-12-01T12:00:00.000Z"))))
        for (tag in listOf("outcomes.outcomeIs", "outcomes.ratingIs", "outcomes.commentIs", "outcomes.readers"))
            node(tag).performScrollTo().assertIsDisplayed()
        node("outcomes.send").assertDoesNotExist()
        node("outcomes.flagged").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("reload", "send connection"), done) }
    }
}
