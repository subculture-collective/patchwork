package org.example.patchwork.shell.inbox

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
import org.example.patchwork.shell.chat.ChatTarget
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.offers.OffersApi
import org.example.patchwork.shell.posting.contract
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Every answer here is one the server's own test produced, or a small change to it. */
class InboxTest {
    private val server = MockWebServer()
    private var refusedSessions = 0
    private val member = MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, { refusedSessions++ })
    // Each send ends one wait between two reads.
    private val ticks = Channel<Unit>()
    private val owner = "did:plc:fictionalowner"
    private val helper = "did:plc:fictionalhelper"
    private val post = "at://$owner/app.patchwork.aid.post/groceries"

    // Unconfined runs every step, requests included, before the action returns.
    private fun model(did: String = owner, io: CoroutineDispatcher = Dispatchers.Unconfined) = InboxViewModel(
        InboxApi(member, did), OffersApi(member, did), CoroutineScope(Dispatchers.Unconfined), io, { ticks.receive() })

    @After fun stop() = server.shutdown()

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(status: Int, code: String) = answer(JSONObject().put("error", JSONObject().put("code", code)), status)
    private fun refuse(name: String) = contract("coordination-refusals").getJSONObject(name)
        .let { refuse(it.getInt("status"), it.getString("code")) }
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun RecordedRequest.key() = getHeader("Idempotency-Key")
    private fun sent() = requests().filter { it.method == "POST" }

    private fun mine(status: String = "active") = contract("inbox-mine").apply {
        getJSONArray("connections").getJSONObject(0).put("status", status)
    }
    private fun entries(change: JSONArray.() -> Unit = {}) = contract("inbox").apply { getJSONArray("items").change() }
    private fun names() = JSONObject().put("handles", JSONObject().put(helper, "helper.example.test"))
    /** What one read asks for. The post is only asked for while its connection is open. */
    private fun answerRead(mine: JSONObject = mine(), inbox: JSONObject = entries(), open: Boolean = false) {
        answer(mine)
        answer(inbox)
        answer(names())
        if (open) answer(contract("coordination-post"))
    }
    private fun InboxViewModel.show(mine: JSONObject = mine()): InboxViewModel {
        answerRead(mine)
        watch()
        requests()
        return this
    }
    private val connectionId get() = contract("inbox-mine").getJSONArray("connections").getJSONObject(0).getString("id")
    private fun InboxViewModel.showConnection(): InboxViewModel {
        show()
        answerRead(open = true)
        open(connectionId)
        requests()
        return this
    }
    private fun InboxViewModel.connection() = state.data!!.arrangements.single()

    @Test fun readsTheServersAnswers() {
        val model = model()
        answerRead()
        model.watch()
        assertEquals(listOf("/api/coordination/mine", "/api/inbox?unread=false", "/api/identity/handles?dids=did%3Aplc%3Afictionalhelper"),
            requests().map { it.path })
        val data = model.state.data!!
        assertEquals(2, data.unread)
        assertEquals(listOf("outcome", "offer"), data.entries.map { it.type })
        assertEquals("Connection completed", data.entries[0].title)
        assertTrue(data.entries.all { it.unread })
        val connection = data.arrangements.single()
        assertTrue(connection.active && connection.ownPost)
        assertEquals(helper, connection.counterpart)
        assertEquals("helper.example.test", data.handles[helper])
        assertEquals(Place.Arrangement(connection.id), data.place(data.entries[0]))
        assertEquals(Place.Post(post), data.place(data.entries[1]))
        for (private in listOf<Any>(model.state, data, data.entries[0], connection)) {
            assertFalse(private.toString().contains("fictional"))
        }
    }

    @Test fun followsOnlyTheAddressesItKnows() {
        val data = model().show().state.data!!
        fun place(url: String, post: String? = null, offer: String? = null) =
            data.place(Entry("id", "future", "", "", url, post, offer, "", false))
        assertEquals(Place.Groups, place("/groups"))
        assertEquals(Place.Organizations, place("/organizations"))
        // The server says what kind of conversation it is. The app has no group conversations yet.
        fun chat(kind: String?, url: String = "/chat?conversation=fictional") =
            data.place(Entry("id", "chat", "", "", url, null, null, "", false, kind))
        assertEquals(Place.Chat(ChatTarget.Conversation("fictional")), chat("direct"))
        for (kind in listOf("group", "join-request", "future", null)) assertEquals(Place.Website, chat(kind))
        assertEquals(Place.Website, chat("direct", "/chat"))
        assertEquals(Place.Website, place("/verification"))
        assertEquals(Place.Arrangement(connectionId), place("/scheduling?connection=$connectionId"))
        // A moderation notice and a closed pickup name the post or the offer beside the address.
        assertEquals(Place.Post(post), place("/inbox", post = post))
        assertEquals(Place.Post(post), place("/inbox", offer = data.arrangements.single().offerId))
        // A connection that is no longer listed falls back to its post.
        assertEquals(Place.Post(post), place("/inbox?connection=gone", post = post))
        for (other in listOf("https://elsewhere.example.test/inbox?uri=$post", "//elsewhere.example.test/groups",
            "/settings", "/inbox", "/inbox?connection=gone", "/inbox?uri=https://elsewhere.example.test")) {
            assertNull(other, place(other))
        }
    }

    @Test fun emptyFailedAndSomeoneElsesAreDistinct() {
        val model = model().show()
        answer(mine().put("connections", JSONArray()).put("offers", JSONArray()))
        answer(JSONObject().put("items", JSONArray()).put("unread", 0))
        model.reload()
        assertEquals(emptyList<Entry>(), model.state.data?.entries)
        assertNull(model.state.loadFailure)
        requests()
        drop()
        model.reload()
        assertNull(model.state.data)
        assertEquals(R.string.member_offline, model.state.loadFailure)
        // A connection that does not name this member is never shown.
        val stranger = model("did:plc:fictionalstranger")
        answer(mine())
        stranger.watch()
        assertNull(stranger.state.data)
        assertEquals(R.string.member_failed, stranger.state.loadFailure)
        // Names are a convenience, so the lists stay without them.
        answer(mine())
        answer(entries())
        refuse(503, "UNAVAILABLE")
        model.reload()
        assertEquals(emptyMap<String, String>(), model.state.data?.handles)
    }

    @Test fun aRefusedSessionOrAccessClearsTheOpenConnection() {
        for ((status, code, text) in listOf(Triple(401, "AUTHENTICATION_REQUIRED", R.string.auth_expired),
            Triple(403, "ACCOUNT_DEACTIVATED", R.string.auth_expired),
            Triple(403, "CURRENT_POLICY_CONSENT_REQUIRED", R.string.member_consent_required))) {
            val model = model().showConnection()
            assertEquals("Groceries needed", model.state.post?.title)
            refusedSessions = 0
            refuse(status, code)
            model.reload()
            assertNull(code, model.state.data)
            assertNull(code, model.state.post)
            assertEquals(code, text, model.state.loadFailure)
            assertEquals(code, 1, refusedSessions)
            requests()
        }
    }

    @Test fun aConnectionTheServerNoLongerListsIsNotShownFromMemory() {
        val model = model().showConnection()
        answerRead(mine().put("connections", JSONArray()))
        model.reload()
        assertNull(model.state.data!!.arrangement(model.state.open))
        assertNull(model.state.post)
    }

    @Test fun refreshesAreBoundedAndStopOutOfSight() {
        val model = model()
        answerRead()
        model.watch()
        repeat(REFRESH_LIMIT) {
            assertFalse(model.state.paused)
            answerRead()
            assertTrue(ticks.trySend(Unit).isSuccess)
        }
        assertTrue(model.state.paused)
        assertFalse(ticks.trySend(Unit).isSuccess)
        assertEquals(3 * (REFRESH_LIMIT + 1), requests().size)
        // Refresh starts over.
        answerRead()
        model.reload()
        assertFalse(model.state.paused)
        requests()
        model.rest()
        assertFalse(ticks.trySend(Unit).isSuccess)
        assertEquals(0, requests().size)
        // Coming back reads at once.
        answerRead()
        model.watch()
        assertEquals(3, requests().size)
    }

    @Test fun anOlderReadIsNeverShown() {
        val io = HeldDispatcher()
        val model = model(io = io)
        answerRead()
        model.watch()
        io.run()
        val entry = model.state.data!!.entries[0]
        requests()
        // A refresh is under way when the member marks an entry read.
        assertTrue(ticks.trySend(Unit).isSuccess)
        model.markRead(entry)
        val read = entries { getJSONObject(0).put("readAt", "2026-12-01T13:00:00.000Z") }.put("unread", 1)
        answer(contract("inbox-read"))
        answerRead(inbox = read)
        io.runNewest()
        assertEquals(R.string.inbox_marked_read, model.state.notice)
        assertEquals(1, model.state.data?.unread)
        // The older refresh answers afterwards with what was true before.
        answerRead()
        io.run()
        assertEquals(1, model.state.data?.unread)
    }

    @Test fun theUnreadFilterNeverShowsTheOtherFiltersEntries() {
        val model = model().show()
        drop()
        model.unreadOnly(true)
        assertNull(model.state.data)
        requests()
        answerRead(inbox = entries { remove(1) }.put("unread", 1))
        model.reload()
        assertTrue(requests().any { it.path == "/api/inbox?unread=true" })
        assertEquals(1, model.state.data?.entries?.size)
    }

    @Test fun markingReadRepeatsItsKeyAndBelievesOnlyTheServer() {
        val model = model().show()
        val entry = model.state.data!!.entries[0]
        drop()
        answerRead()
        model.markRead(entry)
        assertEquals(R.string.offers_unconfirmed, model.state.notice)
        assertTrue(model.state.data!!.entries[0].unread)
        val first = sent().single()
        assertEquals(entry.id, JSONObject(first.body.readUtf8()).getString("itemId"))
        answer(contract("inbox-read"))
        answerRead(inbox = entries { getJSONObject(0).put("readAt", "2026-12-01T13:00:00.000Z") }.put("unread", 1))
        model.markRead(entry)
        assertEquals(first.key(), sent().single().key())
        assertEquals(R.string.inbox_marked_read, model.state.notice)
        assertFalse(model.state.data!!.entries[0].unread)
        // A refusal settles that try, so the next one is new.
        refuse("notYourEntry")
        answerRead()
        model.markRead(entry)
        assertEquals(R.string.inbox_refused_entry, model.state.notice)
        val refused = sent().single().key()
        refuse("notYourEntry")
        answerRead()
        model.markRead(entry)
        assertNotEquals(refused, sent().single().key())
    }

    @Test fun completingAsksTheServerFirstAndReadsItAgain() {
        val model = model().showConnection()
        answer(mine())
        answer(contract("inbox-connection-completed"))
        answerRead(mine("completed"), open = true)
        model.change(model.connection(), Step.COMPLETE)
        val made = requests()
        assertEquals(listOf("GET", "POST"), made.take(2).map { it.method })
        assertEquals("/api/coordination/mine", made[0].path)
        val body = JSONObject(made[1].body.readUtf8())
        assertEquals(setOf("connectionId", "action"), body.keys().asSequence().toSet())
        assertEquals("complete", body.getString("action"))
        assertEquals(connectionId, body.getString("connectionId"))
        assertEquals(R.string.inbox_completed, model.state.notice)
        assertEquals("completed", model.connection().status)
        // There is nothing left to change.
        model.change(model.connection(), Step.CANCEL)
        assertEquals(0, requests().size)
    }

    @Test fun aStaleScreenSendsNothing() {
        val model = model().showConnection()
        val connection = model.connection()
        // Cancelled on another device while the dialog was open.
        answer(mine("cancelled"))
        answerRead(mine("cancelled"), open = true)
        model.change(connection, Step.COMPLETE)
        assertEquals(0, sent().size)
        assertEquals(R.string.offers_changed, model.state.notice)
        assertEquals("cancelled", model.connection().status)
        // The server cannot be asked, so nothing is sent.
        val offline = model().showConnection()
        drop()
        drop()
        offline.change(offline.connection(), Step.CANCEL)
        assertEquals(0, sent().size)
        assertEquals(R.string.member_offline, offline.state.notice)
        assertNull(offline.state.data)
    }

    @Test fun aLostAnswerRepeatsItsKeyAndNeverCountsAsDone() {
        val model = model().showConnection()
        answer(mine())
        drop()
        answerRead(open = true)
        model.change(model.connection(), Step.CANCEL)
        assertEquals(R.string.offers_unconfirmed, model.state.notice)
        assertTrue(model.connection().active)
        val first = sent().single()
        // This time it went through, though the answer got lost again.
        answer(mine())
        drop()
        answerRead(mine("cancelled"), open = true)
        model.change(model.connection(), Step.CANCEL)
        assertEquals(first.key(), sent().single().key())
        assertEquals(R.string.inbox_cancelled, model.state.notice)
    }

    @Test fun everyRefusalSaysWhyAndUsesANewKeyNextTime() {
        for ((name, text) in listOf("notActive" to R.string.inbox_refused_not_active,
            "connectionExpired" to R.string.inbox_refused_expired,
            "notParticipant" to R.string.offers_refused_forbidden, "blocked" to R.string.offers_refused_blocked)) {
            val model = model().showConnection()
            val keys = List(2) {
                answer(mine())
                refuse(name)
                answerRead(open = true)
                model.change(model.connection(), Step.COMPLETE)
                assertEquals(name, text, model.state.notice)
                sent().single().key()
            }
            assertNotEquals(name, keys[0], keys[1])
        }
    }

    @Test fun anUnknownStatusAllowsNothing() {
        val model = model().show(mine("paused"))
        model.change(model.connection(), Step.COMPLETE)
        assertEquals(0, requests().size)
    }
}

/** Runs nothing until asked, so a test decides which request answers first. */
private class HeldDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
    fun run() { while (queue.isNotEmpty()) queue.removeFirst().run() }
    /** Runs the last thing started, and what follows from it, leaving what waited before it. */
    fun runNewest() {
        val waiting = queue.size - 1
        while (queue.size > waiting) queue.removeLast().run()
    }
}
