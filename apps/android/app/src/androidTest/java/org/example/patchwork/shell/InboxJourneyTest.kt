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
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.inbox.*
// The shell's own decoder has a Connection too.
import org.example.patchwork.shell.inbox.Connection
import org.example.patchwork.shell.member.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The inbox journey: the real screen and requests, answered from the shared wire fixtures. */
class InboxJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val me = "did:plc:fictionalowner"
    private val post = "at://$me/app.patchwork.aid.post/groceries"

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int) = instrumentation.targetContext.getString(id)
    private fun json(body: JSONObject, status: Int = 200) =
        MockResponse().setResponseCode(status).setBody(body.toString())

    @Volatile private var status = "active"
    @Volatile private var signedOut = false
    @Volatile private var read = false
    private val changes = CopyOnWriteArrayList<String>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                return when {
                    signedOut -> json(JSONObject().put("error", JSONObject().put("code", "AUTHENTICATION_REQUIRED")), 401)
                    path == "/api/coordination/connections" -> {
                        changes += request.body.readUtf8()
                        status = "completed"
                        json(fixture("inbox-connection-completed"))
                    }
                    path == "/api/inbox/read" -> {
                        changes += request.body.readUtf8()
                        read = true
                        json(fixture("inbox-read"))
                    }
                    path == "/api/outcomes/mine" -> json(JSONObject().put("feedback", org.json.JSONArray()))
                    path == "/api/coordination/mine" -> json(fixture("inbox-mine").apply {
                        getJSONArray("connections").getJSONObject(0).put("status", status)
                    })
                    path.startsWith("/api/inbox") -> json(fixture("inbox").apply {
                        if (read) {
                            getJSONArray("items").getJSONObject(0).put("readAt", "2026-12-01T13:00:00.000Z")
                            put("unread", 1)
                        }
                    })
                    path.startsWith("/api/identity/handles") -> json(JSONObject().put("handles",
                        JSONObject().put("did:plc:fictionalhelper", "helper.example.test")))
                    path.startsWith("/api/query/aid-post") -> json(fixture("coordination-post"))
                    else -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
            }
        }
        start()
    }
    private val member = Member(me, MemberApi(
        server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {}))
    private val opened = mutableListOf<String>()

    @After fun stop() {
        compose.runOnUiThread { member.viewModelStore.clear() }
        server.shutdown()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun nodes(tag: String) = compose.onAllNodesWithTag(tag)
    private fun await(matcher: SemanticsMatcher) =
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitTag(tag: String) = await(hasTestTag(tag))
    private fun click(tag: String) = node(tag).performScrollTo().performClick()

    @Test fun inboxJourneyReadsMarksCompletesAndClearsWhenTheSessionEnds() {
        compose.setContent {
            var open by remember { mutableStateOf<MemberScreen?>(null) }
            CompositionLocalProvider(LocalMemberLinks provides MemberLinks(openPost = { opened += it })) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        MemberArea(member, true, listOf(inboxScreen), open, { open = it }) {}
                    }
                }
            }
        }
        click("member.inbox")
        awaitTag("inbox.entry")
        nodes("inbox.entry").assertCountEquals(2)
        compose.onNodeWithText("Connection completed").assertExists()

        // Marking read is the member's choice, and the server's answer is what shows.
        nodes("inbox.read").assertCountEquals(2)
        assertTrue(changes.isEmpty())
        nodes("inbox.read")[0].performScrollTo().performClick()
        compose.waitUntil(10_000) { nodes("inbox.read").fetchSemanticsNodes().size == 1 }
        await(hasText(text(R.string.inbox_marked_read)))

        // An entry about a post leaves for the offers screen.
        nodes("inbox.open")[1].performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(post), opened) }

        click("inbox.connection")
        await(hasText("Groceries needed"))
        compose.onNodeWithText("@helper.example.test", substring = true).assertExists()
        // Asked before anything changes.
        click("inbox.complete")
        node("inbox.keep").performClick()
        compose.runOnIdle { assertEquals(1, changes.size) }
        click("inbox.complete")
        node("inbox.confirm").performClick() // In a dialog, which does not scroll.
        awaitTag("outcomes.send")
        node("inbox.complete").assertDoesNotExist()
        node("inbox.cancel").assertDoesNotExist()
        assertEquals("complete", JSONObject(changes.last()).getString("action"))

        // Back in front, the screen reads again, and an ended session leaves nothing behind.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        signedOut = true
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        await(hasText(text(R.string.auth_expired)))
        node("inbox.title").assertDoesNotExist()
        compose.onNodeWithText("helper.example.test", substring = true).assertDoesNotExist()
    }

    private val connection = Connection("connection-1", "offer-1", post, "request", "active",
        "did:plc:fictionalhelper", true, "2026-12-01T12:00:00.000Z", null)
    private val entry = Entry("entry-1", "offer", "New offer on your request", "A fictional summary",
        "/inbox?uri=$post", post, null, "2026-12-01T12:00:00.000Z", true)
    private val data = Inbox(listOf(entry), 1, Connections(listOf(connection), emptyMap()))

    private var state by mutableStateOf(InboxState())
    private val done = mutableListOf<String>()
    private val actions = object : InboxActions {
        override fun reload() { done += "reload" }
        override fun unreadOnly(value: Boolean) { done += "unreadOnly $value" }
        override fun open(id: String?) { done += "open $id" }
        override fun markRead(entry: Entry) { done += "read ${entry.id}" }
        override fun change(connection: Connection, step: Step) { done += "$step ${connection.id}" }
    }
    @Composable private fun Panel() = InboxPanel(state, actions) { done += "go" }
    private fun now(next: InboxState) = compose.runOnIdle { state = next }

    @Test fun loadingEmptyErrorPausedAndUnknownAreDistinct() {
        state = InboxState(loading = true)
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { Panel() } } }
        node("inbox.loading").assertExists()
        node("inbox.empty").assertDoesNotExist()
        now(InboxState(data = Inbox(emptyList(), 0, Connections(emptyList(), emptyMap()))))
        node("inbox.empty").assertExists()
        node("inbox.connections.none").assertExists()
        now(InboxState(loadFailure = R.string.member_offline, paused = true))
        node("inbox.error").assertExists()
        node("inbox.paused").assertExists()
        node("inbox.empty").assertDoesNotExist()
        click("inbox.refresh")
        compose.runOnIdle { assertEquals(listOf("reload"), done) }
        now(InboxState(data = data, busy = true))
        node("inbox.read").assertIsNotEnabled()
        node("inbox.refresh").assertIsNotEnabled()
        now(InboxState(data = Inbox(emptyList(), 0, Connections(listOf(Connection("connection-2", "offer-2", post,
            "future", "paused", "did:plc:fictionalhelper", false, "2026-12-01T12:00:00.000Z", null)), emptyMap())),
            open = "connection-2"))
        node("inbox.unknown").assertExists()
        node("inbox.complete").assertDoesNotExist()
        node("inbox.cancel").assertDoesNotExist()
        now(InboxState(data = data, open = "gone"))
        node("inbox.gone").assertExists()
    }

    @Test fun aQuestionLeftOpenGoesAwayWithTheConnection() {
        state = InboxState(data = data, open = connection.id)
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { Panel() } } }
        click("inbox.cancel")
        node("inbox.confirm").assertExists()
        now(InboxState(loadFailure = R.string.auth_expired, open = connection.id))
        node("inbox.confirm").assertDoesNotExist()
        compose.runOnIdle { assertTrue(done.isEmpty()) }
    }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val context = instrumentation.targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        state = InboxState(data = data)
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
        for (tag in listOf("inbox.refresh", "inbox.offers", "inbox.posts", "inbox.connection", "inbox.unreadOnly",
            "inbox.open", "inbox.read")) node(tag).performScrollTo().assertIsDisplayed()
        // A screen reader hears which entry the button is for.
        node("inbox.read").assertContentDescriptionEquals(
            spanish.getString(R.string.inbox_mark_read_for, entry.title))
        now(InboxState(data = data, open = connection.id))
        for (tag in listOf("inbox.back", "inbox.refresh", "inbox.post", "inbox.complete", "inbox.cancel"))
            node(tag).performScrollTo().assertIsDisplayed()
        click("inbox.complete")
        node("inbox.confirm").assertIsDisplayed()
        node("inbox.keep").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(done.isEmpty()) }
    }
}
