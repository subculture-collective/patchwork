package org.example.patchwork.shell.posting

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class MyPostsTest {
    private val server = MockWebServer()
    private val api = PostsApi(MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, {}), "did:plc:alice")
    // Unconfined runs every step, requests included, before the action returns.
    private val model = MyPostsViewModel(api, ::testGeography, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
    private val post = contract("authoring-post")
    private val uri = post.getString("uri")

    @After fun stop() = server.shutdown()

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(name: String) = answer(refusal(name), contract("post-refusals").getJSONObject(name).getInt("status"))
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    private fun list(name: String = "publication-projected") = contract(name).apply {
        val rows = getJSONArray("requests")
        if (rows.length() > 0) rows.getJSONObject(0).put("uri", uri)
    }
    private fun answerOpen(record: JSONObject.() -> Unit = {}, lifecycle: JSONObject.() -> Unit = {}) {
        answer(list())
        answer(contract("authoring-post").apply { getJSONObject("record").record() })
        answer(contract("post-lifecycle").apply(lifecycle))
    }
    private fun resolved(json: JSONObject) { json.put("currentStatus", "resolved").put("validTransitions", JSONArray(listOf("resolved"))) }
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun open(record: JSONObject.() -> Unit = {}, lifecycle: JSONObject.() -> Unit = {}) {
        answerOpen(record, lifecycle)
        model.open(PostRow(uri, "Fictional", false, "open", "projected"))
        requests()
    }

    @Test fun readsEveryPublicationStateAndAnEmptyList() {
        mapOf("projected" to "projected", "indexing" to "indexing", "sync-pending" to "sync_pending", "failed" to "failed",
            "conflict" to "conflict").forEach { (name, state) ->
            answer(contract("publication-$name"))
            assertEquals(state, api.mine(1).rows.single().publicationState)
        }
        answer(contract("publication-deleted"))
        model.reload()
        assertEquals(emptyList<PostRow>(), model.state.list?.rows)
        drop()
        model.reload()
        assertEquals(R.string.member_offline, model.state.loadFailure)
        assertEquals("/api/account/requests?page=1", requests().last().path)
    }

    @Test fun savesAnEditAgainstTheVersionOnScreenAndKeepsItsCounty() {
        open()
        model.startEdit()
        assertEquals("", model.state.edit?.draft?.postalCode)
        model.edit(model.state.edit!!.draft.copy(title = "Fictional change"))
        answer(post)
        answerOpen()
        model.saveEdit()
        val request = requests().first()
        assertEquals("PUT", request.method)
        val body = JSONObject(request.body.readUtf8())
        assertEquals("bafy-created", body.getString("expectedCid"))
        assertEquals("Fictional change", body.getJSONObject("record").getString("title"))
        assertEquals("17031", body.getJSONObject("record").getJSONObject("location").getString("countyId"))
        assertFalse(body.toString().contains("latitude"))
        assertNull(model.state.edit)
        assertEquals(R.string.posts_saved, model.state.notice)
    }

    @Test fun anUnconfirmedEditStaysAndRepeatsTheSameRequest() {
        open()
        model.startEdit()
        model.edit(model.state.edit!!.draft.copy(title = "Fictional change"))
        drop()
        model.saveEdit()
        assertEquals(R.string.posts_unconfirmed, model.state.notice)
        assertEquals("Fictional change", model.state.edit?.draft?.title)
        refuse("providerUnavailable")
        model.saveEdit()
        val (first, second) = requests().map { it.getHeader("Idempotency-Key") to it.body.readUtf8() }
        assertEquals(first, second)
        model.edit(model.state.edit!!.draft.copy(title = "Fictional second change"))
        refuse("privateDetails")
        model.saveEdit()
        assertNotEquals(first.first, requests().single().getHeader("Idempotency-Key"))
        assertEquals(RefusalPlace.TEXT, model.state.edit?.refusal?.place)
    }

    @Test fun aStaleOrForbiddenEditShowsTheServersVersion() {
        for ((refusal, notice) in listOf("staleEdit" to R.string.posts_changed_elsewhere, "notTheOwner" to R.string.posts_forbidden)) {
            open()
            model.startEdit()
            model.edit(model.state.edit!!.draft.copy(title = "Fictional change"))
            refuse(refusal)
            answerOpen({ put("title", "Fictional newer version") })
            model.saveEdit()
            assertEquals(notice, model.state.notice)
            assertNull(model.state.edit)
            assertEquals("Fictional newer version", model.state.open?.post?.title)
        }
    }

    @Test fun closesInPatchworkFirstAndThenInPublic() {
        open()
        answer(JSONObject())
        answer(post)
        answerOpen({ put("status", "resolved") }, ::resolved)
        model.close()
        val (transition, sync) = requests()
        assertEquals("/api/aid/post/transition", transition.path)
        assertEquals("resolved", JSONObject(transition.body.readUtf8()).getString("targetStatus"))
        assertEquals("/api/at/aid-posts/status/reconcile", sync.path)
        assertEquals("bafy-created", JSONObject(sync.body.readUtf8()).getString("expectedCid"))
        assertEquals(R.string.posts_closed, model.state.notice)
        // A closed post offers neither.
        model.close()
        model.startEdit()
        assertNull(model.state.edit)
        assertEquals(0, requests().size)
    }

    @Test fun aPublicCopyThatDidNotFollowCanBeUpdatedLater() {
        open()
        answer(JSONObject())
        refuse("providerUnavailable")
        answerOpen(lifecycle = { resolved(this); put("publicSyncState", "failed") })
        model.close()
        assertEquals(R.string.posts_public_pending, model.state.notice)
        assertTrue(model.state.open!!.run { lifecycle!!.needsSync(post!!) })
        requests()
        answer(post)
        answerOpen({ put("status", "resolved") }, ::resolved)
        model.sync()
        assertEquals("/api/at/aid-posts/status/reconcile", requests().first().path)
        assertFalse(model.state.open!!.run { lifecycle!!.needsSync(post!!) })
    }

    @Test fun followsTheServersLifecycle() {
        open(lifecycle = { put("currentStatus", "triaged").put("validTransitions", JSONArray(listOf("triaged"))) })
        model.close()
        assertEquals(0, requests().size)
        for ((refusal, notice) in listOf("cannotClose" to R.string.posts_cannot_close, "activeHelpers" to R.string.posts_active_helpers)) {
            open()
            refuse(refusal)
            answerOpen()
            model.close()
            assertEquals(notice, model.state.notice)
            assertEquals("/api/aid/post/transition", requests().first().path)
        }
    }

    @Test fun deletesAndNeverReportsALostAnswerAsDeleted() {
        open()
        drop()
        answerOpen()
        model.delete()
        assertEquals(R.string.posts_unconfirmed, model.state.notice)
        assertNotNull(model.state.open?.post)
        val first = requests().first()
        assertEquals("DELETE", first.method)
        server.enqueue(MockResponse().setResponseCode(204))
        answer(contract("publication-deleted"))
        model.delete()
        assertEquals(first.getHeader("Idempotency-Key"), requests().first().getHeader("Idempotency-Key"))
        assertEquals(R.string.posts_deleted, model.state.notice)
        assertNull(model.state.open)
    }

    @Test fun aPostThatIsGoneLeavesTheList() {
        answer(list())
        model.reload()
        answer(contract("publication-deleted"))
        model.open(model.state.list!!.rows.single())
        assertEquals(R.string.posts_gone, model.state.notice)
        assertNull(model.state.open)
        assertEquals(emptyList<PostRow>(), model.state.list?.rows)
    }

    @Test fun offersNoChangeWithoutBothAnswersAndNoEditOfWhatItDoesNotKnow() {
        open({ put("category", "future") })
        assertNull(model.state.open?.post?.draft)
        model.startEdit()
        assertNull(model.state.edit)
        answer(list())
        answer(post)
        drop()
        model.reload()
        assertNull(model.state.open?.post)
        requests()
        model.delete()
        model.close()
        assertEquals(0, requests().size)
        assertFalse(OwnPost(uri, "cid", post.getJSONObject("record")).toString().contains("Meal"))
    }
}
