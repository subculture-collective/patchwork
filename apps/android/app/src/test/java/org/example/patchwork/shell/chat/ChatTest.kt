package org.example.patchwork.shell.chat

import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.posting.contract
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Every answer here is one the server's own test produced, or a small change to it. */
class ChatTest {
    private val server = MockWebServer()
    private var refusedSessions = 0
    private val member = MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, { refusedSessions++ })
    // Each send ends one wait: between two reads, or before a message on screen counts as read.
    private val ticks = Channel<Unit>()
    private val dwells = Channel<Unit>()
    private val me = "did:plc:alice"
    private val other = "did:plc:bob"
    private val chatId = "11111111-1111-4111-8111-111111111111"
    private val connection = ChatTarget.Connection("00000000-0000-4000-8000-000000000002")

    // Unconfined runs every step, requests included, before the action returns.
    private fun model(io: CoroutineDispatcher = Dispatchers.Unconfined) = ChatViewModel(ChatApi(member, me),
        CoroutineScope(Dispatchers.Unconfined), io, { ticks.receive() }, { dwells.receive() })

    @After fun stop() = server.shutdown()

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(status: Int, code: String) = answer(JSONObject().put("error", JSONObject().put("code", code)), status)
    private fun refuse(name: String) = contract("chat-refusals").getJSONObject(name)
        .let { refuse(it.getInt("status"), it.getString("code")) }
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun RecordedRequest.key() = getHeader("Idempotency-Key")
    private fun RecordedRequest.json() = JSONObject(body.readUtf8())
    private fun tick() = assertTrue(ticks.trySend(Unit).isSuccess)
    private fun dwell() = assertTrue(dwells.trySend(Unit).isSuccess)

    private fun row(sequence: Int, author: String = other, body: String = "Message $sequence") =
        contract("chat-messages").getJSONArray("messages").getJSONObject(2)
            .put("id", "message-$sequence").put("sequence", sequence).put("authorDid", author).put("body", body)
    private fun page(sequences: Iterable<Int>, next: Int? = null, author: (Int) -> String = { other }) = JSONObject()
        .put("messages", JSONArray(sequences.map { row(it, author(it)) })).put("nextCursor", next ?: JSONObject.NULL)
    private fun conversations(readThrough: Int) = contract("chat-conversations").apply {
        getJSONArray("conversations").getJSONObject(0).put("lastReadSequence", readThrough)
    }

    private fun answerOpening(messages: JSONObject = contract("chat-messages"), readThrough: Int = 1) {
        answer(contract("chat-opened"), 201)
        answer(conversations(readThrough))
        answer(JSONObject().put("handles", JSONObject().put(other, "helper.example.test")))
        answer(messages)
    }
    private fun shown(messages: JSONObject = contract("chat-messages"), readThrough: Int = 1, io: CoroutineDispatcher = Dispatchers.Unconfined) =
        model(io).apply {
            answerOpening(messages, readThrough)
            open(connection)
            watch()
            if (io is Held) io.run()
            requests()
        }
    private val ChatViewModel.sequences get() = state.messages!!.map { it.sequence.toInt() }

    @Test fun opensAConnectionAndReadsItsMessages() {
        val model = model()
        answerOpening()
        model.open(connection)
        assertEquals(0, server.requestCount)
        model.watch()
        val made = requests()
        assertEquals(listOf("POST /api/chat/conversations", "GET /api/chat/conversations",
            "GET /api/identity/handles?dids=did%3Aplc%3Abob", "GET /api/chat/messages?conversationId=$chatId&limit=30"),
            made.map { "${it.method} ${it.path}" })
        made[0].json().let {
            assertEquals(setOf("kind", "connectionId"), it.keys().asSequence().toSet())
            assertEquals("direct", it.getString("kind"))
            assertEquals(connection.id, it.getString("connectionId"))
        }
        val state = model.state
        assertEquals(mapOf(other to "helper.example.test"), state.handles)
        assertEquals(other, state.conversation?.counterpart)
        val (own, removed, theirs) = state.messages!!
        assertTrue(own.own && !theirs.own)
        assertEquals("read", own.receipt)
        assertEquals("On my way.", theirs.body)
        assertNull(removed.body)
        assertNull(state.older)
        // The first message not read yet is where the screen goes, and nothing counts as arriving.
        assertEquals("message-2", state.move?.message)
        assertEquals(0, state.arrived)
        for (private in listOf<Any>(state, state.conversation!!, own, state.outgoing, Page(state.messages!!, null))) {
            for (secret in listOf("home", chatId, "alice", "bob")) assertFalse(private.toString().contains(secret))
        }
    }

    @Test fun opensOnlyAConversationTheServerLists() {
        val model = model()
        answer(contract("chat-conversations"))
        answer(JSONObject().put("handles", JSONObject()))
        answer(contract("connection-messages").apply { put("nextCursor", JSONObject.NULL) })
        model.open(ChatTarget.Conversation(chatId))
        model.watch()
        assertEquals("On my way.", model.state.messages?.single()?.body)
        assertTrue(model.state.handles.isEmpty())
        requests()
        answer(contract("chat-conversations"))
        model.open(ChatTarget.Conversation("22222222-2222-4222-8222-222222222222"))
        model.watch()
        assertEquals(1, requests().size)
        assertNull(model.state.messages)
        assertEquals(R.string.chat_unavailable, model.state.failure)
        // A kind from a later version of the server.
        answer(contract("chat-conversations").apply { getJSONArray("conversations").getJSONObject(0).put("kind", "future") })
        model.open(ChatTarget.Conversation(chatId))
        model.watch()
        assertEquals(R.string.chat_unavailable, model.state.failure)
        // The server made one for a room, and lists it as being about something else.
        requests()
        answer(contract("chat-room-opened"), 201)
        answer(contract("chat-group-conversations").apply { getJSONArray("conversations").getJSONObject(0).put("roomId", "elsewhere") })
        model.open(room)
        model.watch()
        assertEquals(2, requests().size)
        assertEquals(R.string.chat_unavailable, model.state.failure)
    }

    private val room = ChatTarget.Room("55555555-5555-4555-8555-555555555555")
    private val roomChat = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val application = ChatTarget.Conversation("88888888-8888-4888-8888-888888888888")
    private val carol = "did:plc:carol"

    private fun answerRoom() {
        answer(contract("chat-room-opened"), 201)
        answer(contract("chat-group-conversations"))
        answer(contract("chat-room-messages"))
        answer(JSONObject().put("handles", JSONObject().put(carol, "carol.example.test")))
    }
    private fun answerApplication() {
        answer(contract("chat-group-conversations"))
        answer(contract("chat-room-messages").apply {
            getJSONArray("messages").let { rows -> repeat(rows.length()) { rows.getJSONObject(it).put("conversationId", application.id) } }
        })
        answer(JSONObject().put("handles", JSONObject()))
    }
    private fun shownIn(target: ChatTarget) = model().apply {
        if (target == room) answerRoom() else answerApplication()
        open(target)
        watch()
        requests()
        assertEquals(4, state.messages?.size)
    }

    @Test fun aRoomNamesEveryoneWhoWrote() {
        val model = model()
        answerRoom()
        model.open(room)
        model.watch()
        val made = requests()
        assertEquals(listOf("POST /api/chat/conversations", "GET /api/chat/conversations",
            "GET /api/chat/messages?conversationId=$roomChat&limit=30",
            "GET /api/identity/handles?dids=did%3Aplc%3Acarol%2Cdid%3Aplc%3Abob"), made.map { "${it.method} ${it.path}" })
        made[0].json().let {
            assertEquals(setOf("kind", "roomId"), it.keys().asSequence().toSet())
            assertEquals("group", it.getString("kind"))
            assertEquals(room.id, it.getString("roomId"))
        }
        val state = model.state
        assertEquals(ChatKind.ROOM, state.conversation?.kind)
        assertEquals("Fictional pantry crew — General", state.conversation?.title)
        assertNull(state.conversation?.counterpart)
        assertEquals(mapOf(carol to "carol.example.test"), state.handles)
        val (closed, left, own, last) = state.messages!!
        assertNull(closed.author)
        assertFalse(closed.own)
        assertEquals(carol, left.author)
        assertTrue(own.own)
        // The first one not read yet.
        assertEquals(last.id, state.move?.message)
        assertFalse(state.toString().contains("pantry") || state.conversation.toString().contains("pantry"))
        // Nobody is looked up twice, with or without a handle.
        answer(contract("chat-room-messages"))
        tick()
        assertEquals(1, requests().size)
    }

    @Test fun aFailedLookupOfNamesFailsNothingElseAndIsTriedAgain() {
        val model = model()
        answer(contract("chat-room-opened"), 201)
        answer(contract("chat-group-conversations"))
        answer(contract("chat-room-messages"))
        refuse(503, "UNAVAILABLE")
        model.open(room)
        model.watch()
        assertEquals(4, model.sequences.size)
        assertNull(model.state.failure)
        assertFalse(model.state.stale)
        answer(contract("chat-room-messages"))
        answer(JSONObject().put("handles", JSONObject().put(carol, "carol.example.test")))
        tick()
        assertEquals(mapOf(carol to "carol.example.test"), model.state.handles)
    }

    @Test fun aConversationAboutAJoinRequestOpensOnlyByItsOwnId() {
        val model = model()
        answerApplication()
        model.open(application)
        model.watch()
        assertEquals(listOf("GET", "GET", "GET"), requests().map { it.method })
        assertEquals(ChatKind.JOIN_REQUEST, model.state.conversation?.kind)
        assertEquals("Fictional garden", model.state.conversation?.title)
    }

    @Test fun everyWayOutOfAGroupClearsItsConversationAtOnce() {
        val refusals = contract("chat-group-refusals")
        for ((target, kind) in listOf(room to "room", application to "joinRequest")) {
            for (name in refusals.getJSONObject(kind).keys()) {
                val refusal = refusals.getJSONObject(kind).getJSONObject(name)
                val changes = listOf<Pair<String, (ChatViewModel) -> Unit>>("refresh" to { tick() }, "send" to { it.send() },
                    "remove" to { it.remove(it.state.messages!![2]) }, "report" to { it.report(it.state.messages!![3]) },
                    "read" to { it.state.messages!!.forEach(it::shown); dwell() })
                for ((change, make) in changes) {
                    val model = shownIn(target)
                    model.write("Private words")
                    refuse(refusal.getInt("status"), refusal.getString("code"))
                    make(model)
                    assertGone("$kind $name $change", model)
                    assertTrue(model.state.handles.isEmpty())
                    // The same words for all of them, so an ordinary member does not learn that there is a request.
                    assertEquals("$kind $name $change", R.string.chat_unavailable, model.state.failure)
                    model.close()
                    requests()
                    // The text does not come back with the access.
                    if (target == room) answerRoom() else answerApplication()
                    model.open(target)
                    model.watch()
                    assertEquals("", model.state.outgoing.text)
                    model.close()
                    requests()
                }
            }
        }
    }

    @Test fun aRoomThatCannotBeOpenedTakesItsTextAlong() {
        val model = shownIn(room)
        model.write("Private words")
        model.close()
        refuse(409, "CHAT_ROOM_CLOSED")
        model.open(room)
        model.watch()
        assertEquals(R.string.chat_unavailable, model.state.failure)
        answerRoom()
        model.reload()
        assertEquals(4, model.sequences.size)
        assertEquals("", model.state.outgoing.text)
    }

    @Test fun unsentTextStaysWithItsOwnConversation() {
        val model = shownIn(room)
        model.write("For the room")
        answerApplication()
        model.open(application)
        model.watch()
        assertEquals("", model.state.outgoing.text)
        // Losing one of them leaves the text for the other.
        refuse(404, "GROUP_NOT_FOUND")
        tick()
        requests()
        answerRoom()
        model.open(room)
        model.watch()
        assertEquals("For the room", model.state.outgoing.text)
    }

    @Test fun anUnknownStatusOrAnotherConversationIsNeverShownAsText() {
        val unknown = page(listOf(2)).apply { getJSONArray("messages").getJSONObject(0).put("status", "held") }
        assertNull(shown(unknown).state.messages!!.single().body)
        val model = model()
        answerOpening(page(listOf(2)).apply { getJSONArray("messages").getJSONObject(0).put("conversationId", "elsewhere") })
        model.open(connection)
        model.watch()
        assertNull(model.state.messages)
        assertEquals(R.string.member_failed, model.state.failure)
    }

    @Test fun olderMessagesFollowTheServersCursorAndSurviveARefresh() {
        val model = shown(page(31..60, next = 31), readThrough = 60)
        assertNull(model.state.move?.message)
        model.moved()
        answer(page(1..30))
        model.older()
        assertEquals("/api/chat/messages?conversationId=$chatId&limit=30&before=31", requests().single().path)
        assertEquals((1..60).toList(), model.sequences)
        assertNull(model.state.older)
        // The reader stays at the message that was the first one.
        assertEquals("message-31", model.state.move?.message)
        model.moved()
        // One new message moves the server's page along; what is above it stays.
        answer(page(2..61, next = 2))
        tick()
        assertTrue(requests().single().path!!.contains("limit=60"))
        assertEquals((1..61).toList(), model.sequences)
        assertNull(model.state.older)
        assertNull(model.state.move)
        assertEquals(1, model.state.arrived)
        // There is nothing older to ask for.
        requests()
        model.older()
        assertEquals(0, requests().size)
    }

    @Test fun aGapIsNeverHidden() {
        val model = shown(page(1..3), readThrough = 3)
        // More arrived than one page holds.
        answer(page(40..69, next = 40))
        tick()
        assertEquals((40..69).toList(), model.sequences)
        assertEquals(40L, model.state.older)
        // A message the server no longer has goes away.
        answer(page((40..69) - 50, next = 40))
        tick()
        assertFalse(50 in model.sequences)
    }

    @Test fun aFailedOlderPageKeepsTheConversationAndCanBeAskedForAgain() {
        val model = shown(page(31..60, next = 31), readThrough = 60)
        drop()
        model.older()
        assertEquals(R.string.chat_older_failed, model.state.notice?.text)
        assertEquals(OLDER, model.state.notice?.about)
        assertEquals(30, model.sequences.size)
        answer(page(1..30))
        model.older()
        assertEquals(60, model.sequences.size)
        assertNull(model.state.notice)
    }

    @Test fun onlyMessagesThatArriveAreCounted() {
        val model = shown(page(1..2), readThrough = 2)
        model.moved()
        answer(page(1..4) { if (it == 3) me else other })
        tick()
        assertEquals(1, model.state.arrived)
        answer(page(1..4) { if (it == 3) me else other })
        tick()
        assertEquals(1, model.state.arrived)
        // The reader is not moved.
        assertNull(model.state.move)
    }

    @Test fun refreshesAreBoundedAndStopOutOfSight() {
        val model = shown()
        repeat(CHAT_REFRESH_LIMIT) {
            assertFalse(model.state.paused)
            answer(contract("chat-messages"))
            tick()
        }
        assertTrue(model.state.paused)
        assertFalse(ticks.trySend(Unit).isSuccess)
        assertEquals(CHAT_REFRESH_LIMIT, requests().size)
        answer(contract("chat-messages"))
        model.reload()
        assertFalse(model.state.paused)
        model.rest()
        assertFalse(ticks.trySend(Unit).isSuccess)
        assertEquals(1, requests().size)
        // Coming back reads at once.
        answer(contract("chat-messages"))
        model.watch()
        assertEquals(1, requests().size)
    }

    @Test fun losingAccessClearsTheMessagesAndTheTextAtOnce() {
        for (name in listOf("blocked", "connectionEnded", "closed", "missing", "deactivated", "underReview")) {
            val model = shown()
            model.write("Private words")
            refuse(name)
            tick()
            // Every reason reads the same, so nobody learns who did what.
            assertEquals(name, R.string.chat_unavailable, model.state.failure)
            assertGone(name, model)
            // It stops asking, and only the member starts it again.
            assertFalse(ticks.trySend(Unit).isSuccess)
            requests()
            answerOpening()
            model.reload()
            assertEquals(name, 3, model.sequences.size)
            assertEquals(name, "", model.state.outgoing.text)
            model.close()
            requests()
        }
        for ((status, code, text) in listOf(Triple(401, "AUTHENTICATION_REQUIRED", R.string.auth_expired),
            Triple(403, "ACCOUNT_DEACTIVATED", R.string.auth_expired),
            Triple(403, "CURRENT_POLICY_CONSENT_REQUIRED", R.string.member_consent_required))) {
            val model = shown()
            model.write("Private words")
            refusedSessions = 0
            refuse(status, code)
            tick()
            assertGone(code, model)
            assertEquals(code, text, model.state.failure)
            assertEquals(code, 1, refusedSessions)
        }
    }
    private fun assertGone(name: String, model: ChatViewModel) {
        assertNull(name, model.state.messages)
        assertNull(name, model.state.conversation)
        assertNull(name, model.state.older)
        assertEquals(name, "", model.state.outgoing.text)
    }

    @Test fun everyChangeNoticesLostAccess() {
        val changes = listOf<Pair<String, (ChatViewModel) -> Unit>>(
            "send" to { it.write("Private words"); it.send() }, "older" to { it.older() },
            "remove" to { it.remove(it.state.messages!!.first { message -> message.own }) },
            "report" to { it.report(it.state.messages!!.first { message -> !message.own }) },
            "read" to { it.shown(it.state.messages!!.last()); dwell() })
        for ((name, change) in changes) {
            val model = shown(page(1..2, next = 1) { if (it == 1) me else other })
            refuse("blocked")
            change(model)
            assertGone(name, model)
            assertEquals(name, R.string.chat_unavailable, model.state.failure)
            requests()
        }
    }

    @Test fun aConnectionThatEndedCannotBeOpenedAndTakesItsTextAlong() {
        val model = shown()
        model.write("Private words")
        model.close()
        refuse("connectionEnded")
        model.open(connection)
        model.watch()
        assertEquals(R.string.chat_unavailable, model.state.failure)
        answerOpening()
        model.reload()
        assertEquals("", model.state.outgoing.text)
    }

    @Test fun anUnreachableServerKeepsWhatIsOnScreenAndSaysThatItIsOld() {
        val model = shown()
        model.write("Not sent yet")
        for (failure in listOf({ drop() }, { refuse(503, "UNAVAILABLE") }, { refuse(429, "RATE_LIMITED") })) {
            failure()
            tick()
            assertTrue(model.state.stale)
            assertEquals(3, model.sequences.size)
            assertEquals("Not sent yet", model.state.outgoing.text)
        }
        answer(contract("chat-messages"))
        tick()
        assertFalse(model.state.stale)
        // With nothing on screen it is a failure, not an empty conversation.
        val offline = model()
        drop()
        offline.open(connection)
        offline.watch()
        assertNull(offline.state.messages)
        assertEquals(R.string.member_offline, offline.state.failure)
    }

    @Test fun sendsOnceAndReadsTheServersCopy() {
        val model = shown()
        model.write("  See you soon.\n")
        answer(contract("chat-sent"), 201)
        answer(page(1..4) { if (it == 4) me else other })
        model.send()
        val (sent, read) = requests()
        val body = sent.json()
        assertEquals(setOf("conversationId", "clientMessageId", "body"), body.keys().asSequence().toSet())
        assertEquals("See you soon.", body.getString("body"))
        assertEquals(sent.key(), body.getString("clientMessageId"))
        assertEquals("GET", read.method)
        assertEquals("", model.state.outgoing.text)
        assertEquals(R.string.chat_sent, model.state.notice?.text)
        assertEquals(4, model.sequences.size)
        assertNotNull(model.state.move)
        assertNull(model.state.move?.message)
        // The next message is a new one.
        model.write("Another")
        assertNull(model.state.notice)
        answer(contract("chat-sent"), 201)
        answer(contract("chat-messages"))
        model.send()
        assertNotEquals(sent.key(), requests()[0].key())
    }

    @Test fun emptyAndOverlongTextIsNotSent() {
        val model = shown()
        for (text in listOf("", " \n ", "x".repeat(MESSAGE_LIMIT + 1))) {
            model.write(text)
            assertFalse(model.state.outgoing.sendable)
            model.send()
        }
        assertEquals(0, requests().size)
        model.write("x".repeat(MESSAGE_LIMIT) + "\n")
        assertTrue(model.state.outgoing.sendable)
    }

    @Test fun aLostAnswerIsNotSentAndItsRetryRepeatsTheKey() {
        val model = shown()
        model.write("See you soon.")
        drop()
        model.send()
        assertTrue(model.state.outgoing.unconfirmed)
        assertEquals("See you soon.", model.state.outgoing.text)
        assertNull(model.state.notice)
        val key = requests().single().key()
        // Nothing is sent again by itself, and a refresh leaves the text alone.
        answer(contract("chat-messages"))
        tick()
        assertEquals(listOf("GET"), requests().map { it.method })
        assertEquals("See you soon.", model.state.outgoing.text)
        // A refusal from before the server looks at the key says nothing about the first try.
        refuse(429, "RATE_LIMITED")
        model.send()
        assertTrue(model.state.outgoing.unconfirmed)
        assertEquals(key, requests().single().key())
        // Nor does leaving the conversation.
        model.close()
        assertEquals("", model.state.outgoing.text)
        answerOpening()
        model.open(connection)
        model.watch()
        requests()
        assertTrue(model.state.outgoing.unconfirmed)
        answer(contract("chat-sent"), 201)
        answer(contract("chat-messages"))
        model.send()
        assertEquals(key, requests()[0].key())
        assertEquals(R.string.chat_sent, model.state.notice?.text)
        assertFalse(model.state.outgoing.unconfirmed)
    }

    @Test fun textChangedAfterALostAnswerCannotBecomeASecondMessage() {
        val model = shown()
        model.write("See you soon.")
        drop()
        model.send()
        val key = requests().single().key()
        model.write("See you at five.")
        refuse("changedText")
        answer(contract("chat-messages"))
        model.send()
        assertEquals(key, requests()[0].key())
        assertEquals(R.string.chat_sent_earlier, model.state.notice?.text)
        assertEquals("See you at five.", model.state.outgoing.text)
        assertFalse(model.state.outgoing.unconfirmed)
        // Sending it now is a decision about a new message.
        answer(contract("chat-sent"), 201)
        answer(contract("chat-messages"))
        model.send()
        assertNotEquals(key, requests()[0].key())
    }

    @Test fun aRefusedMessageSaysWhyAndKeepsItsText() {
        for ((name, text) in listOf("tooMany" to R.string.chat_refused_limit, "invalidMessage" to R.string.chat_refused_invalid)) {
            val model = shown()
            model.write("See you soon.")
            val keys = List(2) {
                refuse(name)
                model.send()
                assertEquals(name, text, model.state.notice?.text)
                assertEquals(name, "See you soon.", model.state.outgoing.text)
                assertFalse(name, model.state.outgoing.unconfirmed || model.state.outgoing.sending)
                requests().single().key()
            }
            assertNotEquals(name, keys[0], keys[1])
            assertEquals(name, 3, model.sequences.size)
        }
    }

    @Test fun oneMessageIsSentAtATimeAndItsAnswerFindsTheRightConversation() {
        val io = Held()
        val model = shown(io = io)
        model.write("See you soon.")
        model.send()
        assertTrue(model.state.outgoing.sending)
        model.send()
        model.write("Changed on the way")
        assertEquals("See you soon.", model.state.outgoing.text)
        // The person leaves before the answer. Nothing is read or shown for a conversation out of sight.
        model.close()
        answer(contract("chat-sent"), 201)
        io.run()
        assertEquals(1, requests().size)
        assertNull(model.state.notice)
        answerOpening()
        model.open(connection)
        model.watch()
        io.run()
        assertEquals("", model.state.outgoing.text)
    }

    @Test fun marksAsReadOnlyWhatWasShown() {
        val model = shown(page(1..5) { if (it == 3) me else other })
        val (_, second, _, fourth, fifth) = model.state.messages!!
        // The second one has not been seen, and the server would mark it along with the fourth.
        model.shown(fourth)
        assertFalse(dwells.trySend(Unit).isSuccess)
        model.shown(second)
        answer(contract("chat-read"))
        dwell()
        val read = requests().single()
        assertEquals("/api/chat/read", read.path)
        assertEquals("message-4", read.json().getString("throughMessageId"))
        dwell() // Nothing more was shown meanwhile.
        assertEquals(0, requests().size)
        // Not while the app is away, and again once it is back.
        model.shown(fifth)
        model.rest()
        assertFalse(dwells.trySend(Unit).isSuccess)
        answer(page(1..5) { if (it == 3) me else other })
        model.watch()
        answer(contract("chat-read"))
        dwell()
        assertEquals("message-5", requests().last().json().getString("throughMessageId"))
    }

    @Test fun unreadMessagesThatAreNotLoadedAreNotMarkedAlong() {
        val model = shown(page(31..60, next = 31), readThrough = 10)
        model.state.messages!!.forEach(model::shown)
        assertFalse(dwells.trySend(Unit).isSuccess)
        answer(page(1..30))
        model.older()
        requests()
        assertFalse(dwells.trySend(Unit).isSuccess)
        model.state.messages!!.forEach(model::shown)
        answer(contract("chat-read"))
        dwell()
        assertEquals("message-60", requests().single().json().getString("throughMessageId"))
    }

    @Test fun removingAMessageLeavesAPlaceholderAndRepeatsItsKey() {
        val model = shown(page(1..3) { if (it == 3) me else other }.apply {
            getJSONArray("messages").getJSONObject(2).put("id", contract("chat-removed").getJSONObject("message").getString("id"))
        })
        val mine = model.state.messages!!.last()
        drop()
        model.remove(mine)
        assertEquals(R.string.chat_change_unconfirmed, model.state.notice?.text)
        assertNotNull(model.state.messages!!.last().body)
        val first = requests().single()
        assertEquals(mine.id, first.json().getString("messageId"))
        answer(contract("chat-removed"))
        model.remove(mine)
        assertEquals(first.key(), requests().single().key())
        assertEquals(R.string.chat_removed, model.state.notice?.text)
        assertEquals(mine.id, model.state.notice?.about)
        assertNull(model.state.messages!!.last().body)
        refuse("notRemovable")
        model.remove(mine)
        assertEquals(R.string.chat_refused_remove, model.state.notice?.text)
    }

    @Test fun anOlderReadNeverBringsARemovedMessageBack() {
        val io = Held()
        val before = page(listOf(3)) { me }.apply {
            getJSONArray("messages").getJSONObject(0).put("id", contract("chat-removed").getJSONObject("message").getString("id"))
        }
        val model = shown(before, io = io)
        tick()
        model.remove(model.state.messages!!.single())
        answer(contract("chat-removed"))
        io.runNewest()
        assertNull(model.state.messages!!.single().body)
        answer(before)
        io.run()
        assertNull(model.state.messages!!.single().body)
    }

    @Test fun reportingNamesTheMessageAndCopiesNothing() {
        val model = shown()
        val theirs = model.state.messages!!.last()
        answer(contract("chat-reported"), 201)
        model.report(theirs)
        val request = requests().single()
        assertEquals("/api/chat/reports", request.path)
        val body = request.json()
        assertEquals(setOf("conversationId", "messageId", "reason"), body.keys().asSequence().toSet())
        assertEquals("other", body.getString("reason"))
        assertEquals(R.string.chat_reported, model.state.notice?.text)
        refuse("notReportable")
        model.report(theirs)
        assertEquals(R.string.chat_refused_report, model.state.notice?.text)
        assertEquals(3, model.sequences.size)
    }

    @Test fun closingForgetsTheMessagesAndKeepsOnlyTheUnsentText() {
        val model = shown()
        model.write("Not sent yet")
        model.close()
        assertNull(model.state.target)
        assertNull(model.state.messages)
        assertFalse(ticks.trySend(Unit).isSuccess)
        answerOpening()
        model.open(connection)
        model.watch()
        assertEquals("Not sent yet", model.state.outgoing.text)
    }
}

/** Runs nothing until asked, so a test decides which request answers first. */
private class Held : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
    fun run() { while (queue.isNotEmpty()) queue.removeFirst().run() }
    /** Runs the last thing started, and what follows from it, leaving what waited before it. */
    fun runNewest() {
        val waiting = queue.size - 1
        while (queue.size > waiting) queue.removeLast().run()
    }
}
