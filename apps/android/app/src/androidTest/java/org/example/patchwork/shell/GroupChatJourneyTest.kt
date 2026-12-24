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
import org.example.patchwork.shell.chat.*
// The shell has a Message too.
import org.example.patchwork.shell.chat.Message
import org.example.patchwork.shell.groups.GroupsScreen
import org.example.patchwork.shell.inbox.inboxScreen
import org.example.patchwork.shell.member.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The group-chat journey: rooms and join requests, answered from the shared wire fixtures. */
class GroupChatJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val me = "did:plc:alice"
    private val crew = "22222222-2222-4222-8222-222222222222"
    private val room = "55555555-5555-4555-8555-555555555555"
    private val roomChat = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val ownRequest = "77777777-7777-4777-8777-777777777777"
    private val ownChat = "88888888-8888-4888-8888-888888888888"
    // Someone else's request, to a group this member may decide for.
    private val tools = "44444444-4444-4444-8444-444444444444"
    private val theirRequest = "99999999-9999-4999-8999-999999999999"
    private val theirChat = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int, vararg values: Any) = instrumentation.targetContext.getString(id, *values)
    private fun json(body: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(body.toString())
    private fun lost() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    private class Change(val path: String, val key: String?, val body: JSONObject)
    private val changes = CopyOnWriteArrayList<Change>()
    private val reads = CopyOnWriteArrayList<String>()
    private val sent = CopyOnWriteArrayList<JSONObject>()
    private fun changed(path: String) = changes.filter { it.path == "/api/chat/$path" }

    // What the server says at the moment. A refusal is for the open conversation.
    @Volatile private var refused: JSONObject? = null
    @Volatile private var groups = fixture("group-mine")
    @Volatile private var requests = fixture("group-join-requests")
    @Volatile private var entry = Pair(roomChat, "group")
    private val conversations = fixture("chat-group-conversations").apply {
        getJSONArray("conversations").let { rows ->
            rows.put(JSONObject(rows.getJSONObject(1).toString()).put("id", theirChat).put("joinRequestId", theirRequest)
                .put("groupId", tools).put("title", "Fictional tool library"))
        }
    }

    /** What the server answers when it lists only these requests. */
    private fun only(vararg ids: String) = JSONObject().put("requests", JSONArray(fixture("group-join-requests").getJSONArray("requests").let { all ->
        List(all.length()) { all.getJSONObject(it) }.filter { it.getString("id") in ids }
    }))
    private fun toolsAs(role: String) = fixture("group-admin-mine").apply {
        getJSONArray("groups").getJSONObject(0).put("id", tools).put("name", "Fictional tool library").put("actorRole", role)
        put("outgoingInvitations", JSONArray())
    }

    private fun chat(request: RecordedRequest): MockResponse {
        val path = request.path!!.substringBefore('?')
        val refusal = refused?.let {
            json(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
        }
        if (request.method == "GET") {
            reads += request.path!!
            // As on the server, the list leaves out what the member cannot open.
            if (path == "/api/chat/conversations")
                return json(if (refused == null) conversations else JSONObject().put("conversations", JSONArray()))
            if (refusal != null) return refusal
            val id = request.requestUrl!!.queryParameter("conversationId")!!
            val messages = fixture("chat-room-messages").getJSONArray("messages")
            sent.forEach { messages.put(it) }
            repeat(messages.length()) { messages.getJSONObject(it).put("conversationId", id) }
            return json(JSONObject().put("messages", messages).put("nextCursor", JSONObject.NULL))
        }
        val change = Change(path, request.getHeader("Idempotency-Key"), JSONObject(request.body.readUtf8()))
        changes += change
        if (refusal != null) return refusal
        return when (path) {
            "/api/chat/conversations" -> json(fixture("chat-room-opened"), 201)
            "/api/chat/read" -> json(fixture("chat-read"))
            "/api/chat/messages" -> {
                val message = fixture("chat-room-messages").getJSONArray("messages").getJSONObject(2)
                    .put("id", change.key).put("sequence", 5 + sent.size).put("body", change.body.getString("body"))
                    .put("deliveryState", "delivered").put("conversationId", change.body.getString("conversationId"))
                sent += message
                json(JSONObject().put("message", message).put("created", true), 201)
            }
            else -> lost()
        }
    }

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                return when {
                    path.startsWith("/api/chat/") -> chat(request)
                    path == "/api/groups" -> json(groups)
                    path == "/api/groups/join-requests" -> json(requests)
                    path == "/api/coordination/mine" -> json(JSONObject("""{"offers":[],"connections":[]}"""))
                    path.startsWith("/api/inbox") -> json(fixture("inbox").apply {
                        getJSONArray("items").getJSONObject(1).put("type", "chat").put("title", "New message")
                            .put("actionUrl", "/chat?conversation=${entry.first}")
                            .put("metadata", JSONObject().put("conversationId", entry.first).put("kind", entry.second))
                    })
                    path.startsWith("/api/identity/handles") -> json(JSONObject().put("handles",
                        JSONObject().put("did:plc:carol", "carol.example.test").put("did:plc:dana", "dana.example.test")))
                    path.startsWith("/api/query/aid-post") -> json(fixture("coordination-post"))
                    else -> lost()
                }
            }
        }
        start()
    }
    private val member = Member(me, MemberApi(
        server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {}))

    @After fun stop() {
        compose.runOnUiThread { member.viewModelStore.clear() }
        server.shutdown()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun until(condition: () -> Boolean) = compose.waitUntil(10_000, condition)
    private fun await(matcher: SemanticsMatcher) = until { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitTag(tag: String) = await(hasTestTag(tag))
    /** Waits until it can be pressed: the groups screen reads again after a conversation. */
    private fun click(tag: String) {
        await(hasTestTag(tag) and isEnabled())
        node(tag).performScrollTo().performClick()
    }
    private fun type(value: String) = node("chat.text").performScrollTo().performTextReplacement(value)
    private fun secure() = compose.runOnIdle {
        compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    private fun open(screen: String) {
        compose.setContent {
            var open by remember { mutableStateOf<MemberScreen?>(null) }
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MemberArea(member, true, listOf(MemberScreen("groups", R.string.groups_title) { GroupsScreen(it) }, inboxScreen),
                        open, { open = it }) {}
                }
            }
        }
        click("member.$screen")
    }

    /** Every refusal in [kind] takes the messages and the unsent text away, and says the same thing. */
    private fun losesEverything(kind: String) {
        val refusals = fixture("chat-group-refusals").getJSONObject(kind)
        for (name in refusals.keys()) {
            type("Text that nobody should find here later.")
            refused = refusals.getJSONObject(name)
            click("chat.refresh")
            await(hasText(text(R.string.chat_unavailable)))
            for (tag in listOf("chat.message", "chat.text", "chat.send", "chat.trust", "chat.kind", "chat.readers"))
                node(tag).assertDoesNotExist()
            node("chat.title").assertTextEquals(text(R.string.chat_messages))
            refused = null
            click("chat.refresh")
            awaitTag("chat.text")
            compose.onNodeWithText("Text that nobody should find here later.").assertDoesNotExist()
        }
    }

    @Test fun aMemberUsesARoomUntilTheyAreNoLongerInTheGroup() {
        open("groups")
        click("groups.open.$crew")
        assertFalse(secure())
        click("groups.chat.$room")
        awaitTag("chat.message")
        assertTrue(secure())
        assertEquals(room, changed("conversations").single().body.getString("roomId"))
        node("chat.title").assertTextEquals("Fictional pantry crew — General")
        node("chat.kind").assertTextEquals(text(R.string.chat_room))
        node("chat.readers").assertTextEquals(text(R.string.chat_room_readers))
        node("chat.trust").assertTextEquals(text(R.string.chat_trust))
        // Each message says who wrote it, also when that person has left or closed their account.
        await(hasText("@carol.example.test"))
        for (name in listOf(text(R.string.chat_someone), "@carol.example.test", text(R.string.chat_you)))
            compose.onNodeWithText(name).assertExists()
        compose.onNodeWithText(text(R.string.chat_message_removed)).assertExists()
        compose.onNodeWithText(text(R.string.chat_read_all), substring = true).assertExists()

        type("See you at the fictional library.")
        click("chat.send")
        await(hasText(text(R.string.chat_sent)))
        assertEquals(roomChat, changed("messages").single().body.getString("conversationId"))
        // Someone else's message can only be reported, and the button says whose it is.
        compose.onNodeWithContentDescription("Report the message from @carol", substring = true).assertExists()

        losesEverything("room")
        refused = fixture("chat-group-refusals").getJSONObject("room").getJSONObject("removed")
        groups = JSONObject().put("groups", JSONArray()).put("invitations", JSONArray()).put("outgoingInvitations", JSONArray())
        click("chat.refresh")
        await(hasText(text(R.string.chat_unavailable)))
        click("chat.back")
        // The groups were read again, so the room is no longer offered.
        awaitTag("groups.none")
        node("groups.chat.$room").assertDoesNotExist()
        assertFalse(secure())
    }

    @Test fun anApplicantUsesTheConversationUntilTheRequestIsDecided() {
        open("groups")
        click("groups.requestChat.$ownRequest")
        awaitTag("chat.message")
        assertTrue(secure())
        // The conversation came with the request, so nothing is made.
        assertTrue(changed("conversations").isEmpty())
        assertTrue(reads.any { it.contains("conversationId=$ownChat") })
        node("chat.title").assertTextEquals("Fictional garden")
        node("chat.kind").assertTextEquals(text(R.string.chat_application))
        node("chat.readers").assertTextEquals(text(R.string.groups_join_privacy))
        node("chat.trust").assertTextEquals(text(R.string.chat_application_trust))
        losesEverything("joinRequest")
        refused = fixture("chat-group-refusals").getJSONObject("joinRequest").getJSONObject("declined")
        requests = only(ownRequest).apply {
            getJSONArray("requests").getJSONObject(0).put("status", "declined").put("conversationId", JSONObject.NULL)
        }
        click("chat.refresh")
        await(hasText(text(R.string.chat_unavailable)))
        click("chat.back")
        await(hasText(text(R.string.groups_application_declined)))
        node("groups.requestChat.$ownRequest").assertDoesNotExist()
    }

    @Test fun aModeratorLosesTheApplicantsConversationWithTheRole() {
        groups = toolsAs("moderator")
        requests = only(theirRequest)
        open("groups")
        click("groups.open.$tools")
        await(hasText(text(R.string.chat_open_application, "@dana.example.test")))
        click("groups.requestChat.$theirRequest")
        awaitTag("chat.message")
        assertTrue(reads.any { it.contains("conversationId=$theirChat") })
        node("chat.title").assertTextEquals("Fictional tool library")
        type("A private answer.")
        refused = fixture("chat-group-refusals").getJSONObject("joinRequest").getJSONObject("roleLost")
        groups = toolsAs("member")
        requests = only()
        // Sending finds out as well, and the text is not kept for another try.
        click("chat.send")
        await(hasText(text(R.string.chat_unavailable)))
        node("chat.message").assertDoesNotExist()
        node("chat.text").assertDoesNotExist()
        click("chat.back")
        await(hasTestTag("groups.role") and hasText(text(R.string.groups_role_member), substring = true))
        node("groups.requestChat.$theirRequest").assertDoesNotExist()
        node("groups.request.$theirRequest").assertDoesNotExist()
    }

    @Test fun anOrdinaryMemberIsNotToldAboutAnApplication() {
        // Even an answer that names someone else's request does not show it.
        groups = toolsAs("member")
        requests = only(theirRequest).apply { getJSONArray("requests").getJSONObject(0).put("canDecide", false) }
        open("groups")
        click("groups.open.$tools")
        awaitTag("groups.role")
        until { compose.onAllNodesWithTag("groups.loading").fetchSemanticsNodes().isEmpty() }
        node("groups.chat.$room").assertExists()
        node("groups.requestChat.$theirRequest").assertDoesNotExist()
        compose.onNodeWithText("Another fictional applicant", substring = true).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.groups_requests)).assertDoesNotExist()
    }

    @Test fun anInboxEntryOpensARoom() = opensFromTheInbox(roomChat, "group", "Fictional pantry crew — General")

    @Test fun anInboxEntryOpensAConversationAboutAJoinRequest() = opensFromTheInbox(theirChat, "join-request", "Fictional tool library")

    private fun openEntry() {
        until { compose.onAllNodes(hasTestTag("inbox.open") and isEnabled()).fetchSemanticsNodes().size > 1 }
        compose.onAllNodesWithTag("inbox.open")[1].performScrollTo().performClick()
    }

    private fun opensFromTheInbox(id: String, kind: String, title: String) {
        entry = id to kind
        open("inbox")
        awaitTag("inbox.entry")
        openEntry()
        awaitTag("chat.message")
        node("chat.title").assertTextEquals(title)
        click("chat.back")
        awaitTag("inbox.entry")
        // An old entry outlives the access. It leads to nothing, and does not say what it was about.
        refused = fixture("chat-group-refusals").getJSONObject("joinRequest").getJSONObject("ordinaryMember")
        openEntry()
        await(hasText(text(R.string.chat_unavailable)))
        node("chat.title").assertTextEquals(text(R.string.chat_messages))
        node("chat.kind").assertDoesNotExist()
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val configuration = Configuration(instrumentation.targetContext.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = instrumentation.targetContext.createConfigurationContext(configuration)
        val shown = { kind: ChatKind ->
            ChatState(ChatTarget.Conversation("c1"), Conversation("c1", kind, "s1", "Despensa ficticia del barrio — Sala general", null, 1),
                mapOf("did:plc:carol" to "carol.with.a.long.name.example.test"), listOf(
                    Message("m1", 1, "did:plc:carol", false, "Voy en camino.", null, "2026-12-01T12:00:00.000Z"),
                    Message("m2", 2, null, false, null, null, "2026-12-01T12:01:00.000Z"),
                    Message("m3", 3, me, true, "Una nota ficticia.", "read", "2026-12-01T12:02:00.000Z")),
                outgoing = Outgoing("Nos vemos en la biblioteca ficticia."))
        }
        var state by mutableStateOf(shown(ChatKind.ROOM))
        val actions = object : ChatActions {
            override fun close() {}
            override fun reload() {}
            override fun older() {}
            override fun write(text: String) {}
            override fun send() {}
            override fun remove(message: Message) {}
            override fun report(message: Message) {}
            override fun shown(message: Message) {}
            override fun moved() {}
        }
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
        for ((kind, name) in listOf(ChatKind.ROOM to R.string.chat_room, ChatKind.JOIN_REQUEST to R.string.chat_application)) {
            compose.runOnIdle { state = shown(kind) }
            node("chat.kind").assertTextEquals(spanish.getString(name))
            for (tag in listOf("chat.title", "chat.kind", "chat.readers", "chat.trust", "chat.readable", "chat.text", "chat.send"))
                node(tag).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("@carol.with.a.long.name.example.test").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(spanish.getString(R.string.chat_someone)).assertExists()
            repeat(2) { compose.onAllNodesWithTag("chat.act")[it].performScrollTo().assertIsDisplayed() }
        }
    }
}
