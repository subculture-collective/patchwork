package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import android.view.WindowManager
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
import androidx.compose.ui.semantics.SemanticsProperties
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
import org.example.patchwork.shell.chat.*
// The shell has a Message too.
import org.example.patchwork.shell.chat.Message
import org.example.patchwork.shell.inbox.inboxScreen
import org.example.patchwork.shell.member.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The chat journey: from the inbox into one conversation, answered from the shared wire fixtures. */
class ChatJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    // The people in the inbox fixtures.
    private val me = "did:plc:fictionalowner"
    private val other = "did:plc:fictionalhelper"

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() }
            .replace("did:plc:alice", me).replace("did:plc:bob", other))
    private fun text(@StringRes id: Int) = instrumentation.targetContext.getString(id)
    private fun json(body: JSONObject, status: Int = 200) =
        MockResponse().setResponseCode(status).setBody(body.toString())
    private fun lost() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    private fun refusal(name: String) = fixture("chat-refusals").getJSONObject(name)
        .let { json(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status")) }

    private class Change(val path: String, val key: String?, val body: JSONObject)
    private val changes = CopyOnWriteArrayList<Change>()
    private val reads = CopyOnWriteArrayList<String>()
    private val messages = CopyOnWriteArrayList<JSONObject>()
    @Volatile private var refused: String? = null
    @Volatile private var signedOut = false
    @Volatile private var loseTheNextSend = false
    @Volatile private var earlier = false
    private fun changed(path: String) = changes.filter { it.path == "/api/chat/$path" }

    private fun add(id: String, author: String, body: String) {
        messages += fixture("chat-messages").getJSONArray("messages").getJSONObject(2).put("id", id)
            .put("sequence", messages.last().getInt("sequence") + 1).put("authorDid", author).put("body", body)
    }

    private fun chat(request: RecordedRequest): MockResponse {
        val path = request.path!!.substringBefore('?')
        if (request.method == "GET") {
            reads += request.path!!
            refused?.let { return refusal(it) }
            if (path == "/api/chat/conversations") return json(fixture("chat-conversations"))
            return json(when {
                request.path!!.contains("before=") -> JSONObject().put("nextCursor", JSONObject.NULL).put("messages",
                    JSONArray().put(JSONObject(messages[0].toString()).put("id", "message-0").put("sequence", 0)
                        .put("body", "An earlier fictional note.")))
                else -> JSONObject().put("messages", JSONArray(messages)).put("nextCursor", if (earlier) 1 else JSONObject.NULL)
            })
        }
        val change = Change(path, request.getHeader("Idempotency-Key"), JSONObject(request.body.readUtf8()))
        changes += change
        refused?.let { return refusal(it) }
        return when (path) {
            "/api/chat/conversations" -> json(fixture("chat-opened"), 201)
            "/api/chat/read" -> json(fixture("chat-read"))
            "/api/chat/reports" -> json(fixture("chat-reported"), 201)
            "/api/chat/messages/redactions" -> {
                val at = messages.indexOfFirst { it.getString("id") == change.body.getString("messageId") }
                val removed = fixture("chat-removed")
                messages[at] = removed.getJSONObject("message").put("id", messages[at].getString("id"))
                    .put("sequence", messages[at].getInt("sequence"))
                json(removed)
            }
            "/api/chat/messages" -> {
                // As on the server, a message arrives once however often it is sent.
                if (messages.none { it.getString("id") == change.key }) add(change.key!!, me, change.body.getString("body"))
                if (loseTheNextSend) lost().also { loseTheNextSend = false }
                else json(fixture("chat-sent"), 201)
            }
            else -> lost()
        }
    }

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                return when {
                    signedOut -> json(JSONObject().put("error", JSONObject().put("code", "AUTHENTICATION_REQUIRED")), 401)
                    path.startsWith("/api/chat/") -> chat(request)
                    path == "/api/coordination/mine" -> json(fixture("inbox-mine"))
                    path.startsWith("/api/inbox") -> json(fixture("inbox").apply {
                        // The second entry is about a message, with the address the server gives those.
                        getJSONArray("items").getJSONObject(1).put("type", "chat").put("title", "New message")
                            .put("actionUrl", "/chat?conversation=$conversation")
                            .put("metadata", JSONObject().put("conversationId", conversation).put("kind", "direct"))
                    })
                    path.startsWith("/api/identity/handles") -> json(JSONObject().put("handles",
                        JSONObject().put(other, "helper.example.test")))
                    path.startsWith("/api/query/aid-post") -> json(fixture("coordination-post"))
                    else -> lost()
                }
            }
        }
        start()
    }
    private val conversation = "11111111-1111-4111-8111-111111111111"
    private val member = Member(me, MemberApi(
        server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {}))

    @After fun stop() {
        compose.runOnUiThread { member.viewModelStore.clear() }
        server.shutdown()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun nodes(tag: String) = compose.onAllNodesWithTag(tag)
    private fun until(condition: () -> Boolean) = compose.waitUntil(10_000, condition)
    private fun await(matcher: SemanticsMatcher) = until { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitTag(tag: String) = await(hasTestTag(tag))
    private fun click(tag: String) = node(tag).performScrollTo().performClick()
    private fun type(value: String) = node("chat.text").performScrollTo().performTextReplacement(value)
    private fun secure() = compose.runOnIdle {
        compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    private fun openInbox() {
        val rows = fixture("chat-messages").getJSONArray("messages")
        repeat(rows.length()) { messages += rows.getJSONObject(it) }
        compose.setContent {
            var open by remember { mutableStateOf<MemberScreen?>(null) }
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MemberArea(member, true, listOf(inboxScreen), open, { open = it }) {}
                }
            }
        }
        click("member.inbox")
        awaitTag("inbox.entry")
    }

    @Test fun aConnectionsMessagesAreReadSentOnceAndGoneWhenAccessEnds() {
        openInbox()
        assertFalse(secure())
        click("inbox.connection")
        awaitTag("inbox.chat")
        click("inbox.chat")
        awaitTag("chat.message")
        assertTrue(secure())
        node("chat.title").assertTextEquals(instrumentation.targetContext.getString(R.string.chat_with, "@helper.example.test"))
        nodes("chat.message").assertCountEquals(3)
        compose.onNodeWithText(text(R.string.chat_message_removed)).assertExists()
        node("chat.readable").assertTextEquals(text(R.string.chat_readable))
        assertEquals("00000000-0000-4000-8000-000000000002", changed("conversations").single().body.getString("connectionId"))
        // Read only once it has been in front of the member.
        compose.onNodeWithText("On my way.").performScrollTo()
        nodes("chat.act")[1].performScrollTo()
        until { changed("read").any { it.body.getString("throughMessageId") == "33333333-3333-4333-8333-333333333333" } }

        // The answer gets lost. The screen does not call that sent, and nothing goes out again by itself.
        type("See you at the fictional library.")
        loseTheNextSend = true
        click("chat.send")
        awaitTag("chat.unconfirmed")
        node("chat.notice").assertDoesNotExist()
        node("chat.text").assertTextContains("See you at the fictional library.")
        node("chat.send").assertTextEquals(text(R.string.chat_retry))
        assertEquals(1, changed("messages").size)
        click("chat.refresh")
        until { nodes("chat.message").fetchSemanticsNodes().size == 4 }
        node("chat.text").assertTextContains("See you at the fictional library.")
        // The member's own retry repeats the key, so it arrives once.
        click("chat.send")
        await(hasText(text(R.string.chat_sent)))
        assertEquals(1, changed("messages").map { it.key }.toSet().size)
        nodes("chat.message").assertCountEquals(4)
        node("chat.unconfirmed").assertDoesNotExist()
        node("chat.arrived").assertDoesNotExist()

        add("message-new", other, "I am at the door.")
        click("chat.refresh")
        awaitTag("chat.arrived")
        // Only the count is announced, never the messages.
        node("chat.arrived").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        compose.onNodeWithText("I am at the door.", substring = true)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))

        type("Text that nobody should find here later.")
        refused = "blocked"
        click("chat.refresh")
        await(hasText(text(R.string.chat_unavailable)))
        for (tag in listOf("chat.message", "chat.text", "chat.send", "chat.trust")) node(tag).assertDoesNotExist()
        // Even if access comes back, the text does not.
        refused = null
        click("chat.refresh")
        awaitTag("chat.text")
        compose.onNodeWithText("Text that nobody should find here later.").assertDoesNotExist()
        click("chat.back")
        awaitTag("inbox.chat")
        assertFalse(secure())
    }

    @Test fun anInboxEntryOpensItsConversationWhichStopsInTheBackground() {
        earlier = true
        openInbox()
        nodes("inbox.open")[1].performScrollTo().performClick()
        awaitTag("chat.message")
        assertTrue(changed("conversations").isEmpty())
        assertTrue(reads.any { it.contains("conversationId=$conversation") })

        click("chat.older")
        await(hasText("An earlier fictional note."))
        node("chat.older").assertDoesNotExist()

        // Asked before anything changes. The first button belongs to the earlier note.
        nodes("chat.act")[1].performScrollTo().performClick()
        node("chat.keep").performClick()
        assertTrue(changed("messages/redactions").isEmpty())
        nodes("chat.act")[1].performScrollTo().performClick()
        node("chat.confirm").performClick() // In a dialog, which does not scroll.
        await(hasText(text(R.string.chat_removed)))
        compose.onNodeWithText("I am home until five.").assertDoesNotExist()
        nodes("chat.act")[1].performScrollTo().performClick()
        node("chat.confirm").performClick()
        await(hasText(text(R.string.chat_reported)))
        val report = changed("reports").single().body
        assertEquals("33333333-3333-4333-8333-333333333333", report.getString("messageId"))
        assertFalse(report.toString().contains("way"))

        type("Not sent yet")
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        val before = reads.size
        Thread.sleep((CHAT_REFRESH_SECONDS + 2) * 1000L)
        assertEquals(before, reads.size)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        until { reads.size > before }
        node("chat.text").assertTextContains("Not sent yet")

        signedOut = true
        click("chat.refresh")
        await(hasText(text(R.string.auth_expired)))
        node("chat.message").assertDoesNotExist()
        node("chat.text").assertDoesNotExist()
    }

    private val open = Conversation("conversation-1", ChatKind.DIRECT, "connection-1", other, other, 1)
    private val rows = listOf(
        Message("m1", 1, me, true, "Una nota ficticia bastante larga para que ocupe varias líneas.", "read", "2026-12-01T12:00:00.000Z"),
        Message("m2", 2, other, false, null, null, "2026-12-01T12:01:00.000Z"),
        Message("m3", 3, other, false, "Voy en camino.", null, "2026-12-01T12:02:00.000Z"))
    private val shown = ChatState(ChatTarget.Conversation("conversation-1"), open, mapOf(other to "helper.example.test"), rows)
    private var state by mutableStateOf(ChatState())
    private val done = CopyOnWriteArrayList<String>()
    private val actions = object : ChatActions {
        override fun close() { done += "close" }
        override fun reload() { done += "reload" }
        override fun older() { done += "older" }
        override fun write(text: String) { done += "write" }
        override fun send() { done += "send" }
        override fun remove(message: Message) { done += "remove ${message.id}" }
        override fun report(message: Message) { done += "report ${message.id}" }
        override fun shown(message: Message) {}
        override fun moved() {}
    }
    private fun now(next: ChatState) = compose.runOnIdle { state = next }

    @Test fun loadingEmptyFailedAndEverySendingStateAreDistinct() {
        state = ChatState(shown.target, loading = true)
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { ChatPanel(state, actions) } } }
        node("chat.loading").assertExists()
        node("chat.none").assertDoesNotExist()
        node("chat.text").assertDoesNotExist()
        now(ChatState(shown.target, failure = R.string.member_offline))
        node("chat.error").assertExists()
        node("chat.none").assertDoesNotExist()
        click("chat.refresh")
        assertEquals(listOf("reload"), done)
        now(shown.copy(messages = emptyList()))
        node("chat.none").assertExists()
        node("chat.send").assertIsNotEnabled()
        now(shown.copy(outgoing = Outgoing("Hello", "key", sending = true)))
        node("chat.sending").assertExists()
        node("chat.send").assertIsNotEnabled()
        now(shown.copy(outgoing = Outgoing("Hello", "key", unconfirmed = true)))
        node("chat.unconfirmed").assertExists()
        node("chat.sending").assertDoesNotExist()
        node("chat.send").assertIsEnabled()
        now(shown.copy(outgoing = Outgoing("Hello"), notice = Notice(R.string.chat_refused_limit), stale = true, paused = true))
        node("chat.notice").assertTextEquals(text(R.string.chat_refused_limit))
        node("chat.stale").assertExists()
        node("chat.paused").assertExists()
        node("chat.unconfirmed").assertDoesNotExist()
        now(shown.copy(outgoing = Outgoing("x".repeat(MESSAGE_LIMIT + 1))))
        node("chat.send").assertIsNotEnabled()
        // A question about a message goes away with it.
        nodes("chat.act")[1].performScrollTo().performClick()
        node("chat.confirm").assertExists()
        now(ChatState(shown.target, failure = R.string.chat_unavailable))
        node("chat.confirm").assertDoesNotExist()
        assertEquals(listOf("reload"), done)
    }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val context = instrumentation.targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        state = shown.copy(older = 1, arrived = 2, stale = true, paused = true,
            outgoing = Outgoing("Nos vemos en la biblioteca ficticia.", "key", unconfirmed = true))
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) { ChatPanel(state, actions) }
                    }
                }
            }
        }
        for (tag in listOf("chat.back", "chat.title", "chat.refresh", "chat.trust", "chat.older", "chat.arrived", "chat.stale",
            "chat.paused", "chat.readable", "chat.text", "chat.unconfirmed", "chat.send"))
            node(tag).performScrollTo().assertIsDisplayed()
        // Nothing to remove or report where a message was removed.
        nodes("chat.message").assertCountEquals(3)
        nodes("chat.act").assertCountEquals(2)
        nodes("chat.act")[0].performScrollTo().assertIsDisplayed().performClick()
        // A dialog is a window of its own. It has the activity's language and text size, not the ones set above.
        compose.onNodeWithText(text(R.string.chat_remove_question)).assertIsDisplayed()
        node("chat.confirm").assertIsDisplayed()
        node("chat.keep").assertIsDisplayed().performClick()
        assertTrue(done.isEmpty())
        nodes("chat.act")[1].performScrollTo().performClick()
        node("chat.confirm").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("report m3"), done) }
    }
}
