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
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.inbox.inboxScreen
import org.example.patchwork.shell.member.*
import org.example.patchwork.shell.scheduling.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The schedule journey: the real screens and requests, answered from the shared wire fixtures. */
class SchedulingJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val me = "did:plc:fictionalowner"

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int) = instrumentation.targetContext.getString(id)
    private fun json(body: JSONObject, status: Int = 200) =
        MockResponse().setResponseCode(status).setBody(body.toString())
    private fun refusal(name: String) = fixture("scheduling-refusals").getJSONObject(name).let {
        json(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }
    private fun listed(name: String) = JSONObject().put("windows", JSONArray().put(fixture(name).getJSONObject("window")))

    @Volatile private var window: String? = "scheduling-proposed"
    @Volatile private var conflict = true
    @Volatile private var signedOut = false
    private val changes = CopyOnWriteArrayList<JSONObject>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                return when {
                    signedOut -> json(JSONObject().put("error", JSONObject().put("code", "AUTHENTICATION_REQUIRED")), 401)
                    path == "/api/coordination/window-decisions" -> {
                        val body = JSONObject(request.body.readUtf8())
                        changes += body
                        if (body.getString("action") == "accept" && conflict) {
                            conflict = false
                            return refusal("conflict")
                        }
                        window = if (body.getString("action") == "accept") "scheduling-confirmed" else "scheduling-cancelled"
                        json(fixture(window!!))
                    }
                    path == "/api/coordination/windows" && request.method == "POST" -> {
                        changes += JSONObject(request.body.readUtf8())
                        window = "scheduling-proposed"
                        json(fixture("scheduling-proposed"), 201)
                    }
                    path == "/api/coordination/windows" ->
                        json(window?.let(::listed) ?: JSONObject().put("windows", JSONArray()))
                    path == "/api/coordination/mine" -> json(fixture("inbox-mine"))
                    path.startsWith("/api/inbox") -> json(fixture("inbox"))
                    path.startsWith("/api/identity/handles") -> json(JSONObject().put("handles",
                        JSONObject().put("did:plc:fictionalhelper", "helper.example.test")))
                    path.startsWith("/api/query/aid-post") -> json(fixture("coordination-post"))
                    else -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
            }
        }
        start()
    }
    private val api = MemberApi(server.url("/api").newBuilder().host("127.0.0.1").build().toString(),
        { "s".repeat(43) }, {})
    private val member = Member(me, api)
    private val connectionId = fixture("scheduling-proposed").getJSONObject("window").getString("connectionId")
    private val newYork = ZoneId.of("America/New_York")

    @After fun stop() {
        compose.runOnUiThread { member.viewModelStore.clear() }
        server.shutdown()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(matcher: SemanticsMatcher) =
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitTag(tag: String) = await(hasTestTag(tag))
    private fun awaitText(@StringRes id: Int) = await(hasText(text(id)))
    private fun click(tag: String) = node(tag).performScrollTo().performClick()

    @Test fun scheduleJourneyAcceptsAfterAConflictCancelsAndClearsWhenTheSessionEnds() {
        compose.setContent {
            var open by remember { mutableStateOf<MemberScreen?>(null) }
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MemberArea(member, true, listOf(inboxScreen), open, { open = it }) {}
                }
            }
        }
        click("member.inbox")
        awaitTag("inbox.connection")
        click("inbox.connection")
        awaitTag("scheduling.status")
        node("scheduling.status").assertTextEquals(text(R.string.scheduling_status_proposed))
        node("scheduling.startsAt").assertExists()

        click("scheduling.accept")
        awaitText(R.string.scheduling_refused_conflict)
        node("scheduling.status").assertTextEquals(text(R.string.scheduling_status_proposed))
        click("scheduling.accept")
        awaitText(R.string.scheduling_accepted)
        node("scheduling.accept").assertDoesNotExist()
        node("scheduling.propose").assertDoesNotExist()

        // Asked before the confirmed window goes.
        click("scheduling.cancel")
        node("scheduling.keep").performClick()
        compose.runOnIdle { assertEquals(2, changes.size) }
        click("scheduling.cancel")
        node("scheduling.confirm").performClick() // In a dialog, which does not scroll.
        awaitText(R.string.scheduling_cancelled)
        // The one who cancelled may propose another time.
        node("scheduling.theirTurn").assertDoesNotExist()
        node("scheduling.propose").assertTextEquals(text(R.string.scheduling_propose))
        compose.runOnIdle {
            assertEquals(listOf("accept", "accept", "cancel"), changes.map { it.getString("action") })
            assertEquals(2, changes.last().getInt("expectedVersion"))
        }

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        signedOut = true
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitText(R.string.auth_expired)
        node("scheduling.section").assertDoesNotExist()
    }

    @Test fun aProposalIsPickedAndSentWithItsZone() {
        window = null
        val model = SchedulingViewModel(SchedulingApi(api, me), phoneZone = { newYork },
            now = { Instant.parse("2026-12-01T12:00:00Z") })
        var next = "2099-11-01T01:30"
        compose.setContent {
            LaunchedEffect(Unit) { model.reload() }
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SchedulingPanel(connectionId, true, me, model.state, model) { _, picked -> picked(next) }
                }
            }
        }
        awaitTag("scheduling.none")
        click("scheduling.start")
        click("scheduling.end")
        // 01:30 happens twice that night, so nothing goes until both are chosen.
        click("scheduling.propose")
        awaitTag("scheduling.notice")
        compose.runOnIdle { assertTrue(changes.isEmpty()) }
        click("scheduling.start.earlier")
        click("scheduling.end.later")
        click("scheduling.propose")
        awaitText(R.string.scheduling_sent)
        node("scheduling.status").assertExists()
        compose.runOnIdle {
            val sent = changes.single()
            assertEquals("2099-11-01T01:30:00-04:00", sent.getString("startAt"))
            assertEquals("2099-11-01T01:30:00-05:00", sent.getString("endAt"))
            assertEquals("America/New_York", sent.getString("timezone"))
        }
    }

    private val madrid = ZoneId.of("Europe/Madrid")
    private val proposed = Window(connectionId, "did:plc:fictionalhelper", me, Instant.parse("2099-11-01T05:30:00Z"),
        Instant.parse("2099-11-01T06:30:00Z"), "America/New_York", WindowStatus.PROPOSED, 1, true)
    private var state by mutableStateOf(SchedulingState(madrid))
    private var active by mutableStateOf(true)
    private val done = mutableListOf<String>()
    private val actions = object : SchedulingActions {
        override fun reload() { done += "reload" }
        override fun edit(connectionId: String, draft: Draft) {
            state = state.copy(drafts = mapOf(connectionId to draft.copy(zone = draft.zone ?: state.zone)))
        }
        override fun propose(connectionId: String) { done += "propose" }
        override fun decide(connectionId: String, decision: Decision, version: Int) { done += "$decision $version" }
    }
    private var picked = ""
    @Composable private fun Panel() =
        SchedulingPanel(connectionId, active, me, state, actions) { _, use -> use(picked) }
    private fun now(next: SchedulingState) = compose.runOnIdle { state = next }
    private fun show() = compose.setContent {
        MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { Panel() } }
    }

    @Test fun loadingEmptyErrorClosedAndUnknownAreDistinct() {
        state = SchedulingState(madrid, loading = true)
        show()
        node("scheduling.loading").assertExists()
        node("scheduling.none").assertDoesNotExist()
        node("scheduling.propose").assertDoesNotExist()
        now(SchedulingState(madrid, loadFailure = R.string.member_failed))
        node("scheduling.error").assertExists()
        click("scheduling.retry")
        compose.runOnIdle { assertEquals(listOf("reload"), done) }
        now(SchedulingState(madrid, emptyList()))
        node("scheduling.none").assertExists()
        node("scheduling.propose").assertExists()
        // The window is shown here and where it was proposed.
        now(SchedulingState(madrid, listOf(proposed)))
        node("scheduling.zone").assertTextContains("Europe/Madrid", substring = true)
        node("scheduling.startsAt").assertTextContains("UTC+01:00", substring = true)
        node("scheduling.proposedZone").assertTextContains("America/New_York", substring = true)
        node("scheduling.proposedStartsAt").assertTextContains("UTC-04:00", substring = true)
        node("scheduling.proposedEndsAt").assertTextContains("UTC-05:00", substring = true)
        node("scheduling.accept").assertIsEnabled()
        now(SchedulingState(madrid, listOf(proposed), sending = connectionId))
        node("scheduling.accept").assertIsNotEnabled()
        node("scheduling.decline").assertIsNotEnabled()
        node("scheduling.propose").assertIsNotEnabled()
        for (status in listOf(WindowStatus.DECLINED, WindowStatus.EXPIRED, WindowStatus.UNKNOWN)) {
            now(SchedulingState(madrid, listOf(Window(connectionId, me, "did:plc:fictionalhelper", proposed.start,
                proposed.end, "Fiction/Nowhere", status, 2, canPropose = status == WindowStatus.EXPIRED))))
            node(when (status) {
                WindowStatus.UNKNOWN -> "scheduling.unknown"
                WindowStatus.EXPIRED -> "scheduling.propose"
                else -> "scheduling.theirTurn"
            }).assertExists()
            if (status != WindowStatus.EXPIRED) node("scheduling.propose").assertDoesNotExist()
            node("scheduling.accept").assertDoesNotExist()
            node("scheduling.cancel").assertDoesNotExist()
            node("scheduling.proposedStartsAt").assertDoesNotExist()
        }
        // A connection that has ended keeps only what was last said about it.
        compose.runOnIdle {
            active = false
            state = SchedulingState(madrid, listOf(proposed), notice = Notice(connectionId, R.string.inbox_refused_expired))
        }
        node("scheduling.notice").assertExists()
        node("scheduling.section").assertDoesNotExist()
        now(SchedulingState(madrid, listOf(proposed), notice = Notice(connectionId, R.string.scheduling_accepted, true)))
        node("scheduling.notice").assertDoesNotExist()
    }

    @Test fun aClockChangeIsSaidWhereTheTimeIsPicked() {
        state = SchedulingState(newYork, emptyList())
        show()
        picked = "2099-03-08T02:30"
        click("scheduling.start")
        node("scheduling.start.skipped").assertExists()
        picked = "2099-11-01T01:30"
        click("scheduling.end")
        node("scheduling.end.repeated").assertExists()
        node("scheduling.end.earlier").assertIsNotSelected()
        click("scheduling.end.later")
        node("scheduling.end.later").assertIsSelected()
        // The phone moved to another zone. The times stay as picked until cleared.
        compose.runOnIdle { state = state.copy(zone = madrid) }
        node("scheduling.entryZone").assertTextContains("America/New_York", substring = true)
        node("scheduling.zoneChanged").assertTextContains("Europe/Madrid", substring = true)
        click("scheduling.clear")
        node("scheduling.end.repeated").assertDoesNotExist()
    }

    @Test fun aQuestionLeftOpenGoesAwayWhenTheWindowChanges() {
        state = SchedulingState(madrid, listOf(proposed))
        show()
        click("scheduling.decline")
        node("scheduling.confirm").assertExists()
        now(SchedulingState(madrid, listOf(Window(connectionId, proposed.proposer, me, proposed.start, proposed.end,
            proposed.timezone, WindowStatus.PROPOSED, 2, true))))
        node("scheduling.confirm").assertDoesNotExist()
        click("scheduling.decline")
        node("scheduling.confirm").performClick()
        compose.runOnIdle { assertEquals(listOf("DECLINE 2"), done) }
    }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val context = instrumentation.targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        state = SchedulingState(madrid, listOf(proposed),
            drafts = mapOf(connectionId to Draft(PickedTime("2099-10-25T02:30"), zone = madrid)))
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) { Panel() }
                    }
                }
            }
        }
        for (tag in listOf("scheduling.accept", "scheduling.decline", "scheduling.start", "scheduling.start.earlier",
            "scheduling.start.later", "scheduling.end", "scheduling.clear", "scheduling.propose"))
            node(tag).performScrollTo().assertIsDisplayed()
        // A screen reader hears which end the button sets.
        node("scheduling.end").assertContentDescriptionEquals(
            "${spanish.getString(R.string.scheduling_end)}: ${spanish.getString(R.string.scheduling_time_unset)}")
        click("scheduling.decline")
        node("scheduling.confirm").assertIsDisplayed()
        node("scheduling.keep").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(done.isEmpty()) }
    }
}
