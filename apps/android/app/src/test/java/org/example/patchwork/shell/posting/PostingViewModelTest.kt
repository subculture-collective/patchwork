package org.example.patchwork.shell.posting

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberApi
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PostingViewModelTest {
    private val did = "did:plc:alice"
    private val server = MockWebServer()
    // One address, not "localhost": after a dropped connection the client would otherwise try the other one.
    private val api = PostsApi(MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, {}), did)
    @After fun stop() = server.shutdown()
    private val file = MemoryBytes()
    private val drafts = PostDraftStore(file).apply { keepOnly(did) }
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private var pause = CompletableDeferred<Unit>()

    /** Ends the wait for the person to stop typing. */
    private fun elapse() {
        val waiting = pause
        pause = CompletableDeferred()
        waiting.complete(Unit)
    }

    private fun model(writer: CoroutineScope = scope) =
        PostingViewModel(did, api, drafts, ::testGeography, writer, scope, Dispatchers.Unconfined) { pause.await() }

    private fun saved() = drafts.load(did)

    @Test fun savesAfterAPauseAndOffersTheDraftAgain() {
        val model = model()
        model.edit(PostingDraft(title = "Fict"))
        model.edit(PostingDraft(title = "Fictional"))
        assertEquals(0, file.writes)
        elapse()
        assertEquals(1, file.writes)
        val again = model()
        assertTrue(again.state.restored)
        assertEquals("Fictional", again.state.draft.title)
    }

    @Test fun savesAtOnceInTheBackgroundButNeverWithoutAChange() {
        drafts.save(did, fictionalDraft)
        val model = model()
        model.save()
        assertEquals(1, file.writes)
        assertNotNull(model.state.area)
        model.edit(fictionalDraft.copy(title = "Fictional change"))
        model.save()
        assertEquals("Fictional change", saved()?.title)
        model.save()
        elapse()
        assertEquals(2, file.writes)
    }

    @Test fun saysWhenItCouldNotSaveAndTriesAgain() {
        val model = model()
        file.failing = true
        model.edit(fictionalDraft)
        elapse()
        assertTrue(model.state.saveFailed)
        assertEquals(fictionalDraft, model.state.draft)
        file.failing = false
        model.save()
        assertFalse(model.state.saveFailed)
        assertEquals(fictionalDraft, saved())
    }

    @Test fun deletingEmptiesTheFormAndStopsTheWaitingSave() {
        drafts.save(did, fictionalDraft)
        val model = model()
        model.edit(fictionalDraft.copy(title = "Fictional change"))
        model.delete()
        elapse()
        assertEquals(PostingDraft(), model.state.draft)
        assertNull(file.content)
    }

    @Test fun aSaveStillWaitingAtSignOutNeverBringsTheDraftBack() {
        val queued = HeldDispatcher()
        val held = ViewModelStore()
        val model = ViewModelProvider(held, viewModelFactory { initializer { model(CoroutineScope(queued)) } })[PostingViewModel::class.java]
        queued.run()
        model.edit(fictionalDraft)
        model.save()
        drafts.forget()
        // Clearing the member's screens is what a sign-out does next.
        held.clear()
        queued.run()
        assertNull(file.content)
    }

    @Test fun leavingBecauseTheSessionEndedKeepsTheLastWords() {
        val held = ViewModelStore()
        val model = ViewModelProvider(held, viewModelFactory { initializer { model() } })[PostingViewModel::class.java]
        model.edit(fictionalDraft)
        held.clear()
        assertEquals(fictionalDraft, saved())
    }

    @Test fun checksOnRequestAndForgetsTheAnswerAfterAChange() {
        val model = model()
        model.check(ZoneOffset.UTC)
        assertEquals(3, model.state.issues?.size)
        model.edit(fictionalDraft)
        assertNull(model.state.issues)
        model.check(ZoneOffset.UTC)
        assertEquals(emptyList<PostingIssue>(), model.state.issues)
        assertEquals(0, server.requestCount)
    }

    private fun publishable() = model().apply { edit(fictionalDraft) }
    private fun answer(body: JSONObject, status: Int) = server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun confirm() = answer(contract("authoring-post"), 201)
    private fun refuse(name: String) = answer(refusal(name), contract("post-refusals").getJSONObject(name).getInt("status"))
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    private fun PostingViewModel.publish() = publish(ZoneOffset.UTC)
    private val RecordedRequest.key get() = getHeader("Idempotency-Key")
    private fun request() = server.takeRequest().let { it.key to it.body.readUtf8() }

    @Test fun deletesTheDraftOnlyOnceTheServerConfirms() {
        val model = publishable()
        confirm()
        file.beforeWrite = { assertEquals("The key must be saved before the request", 0, server.requestCount) }
        model.publish()
        assertTrue(model.state.published)
        // Private files can only be added to a post that exists.
        assertEquals(contract("authoring-post").getString("uri"), model.state.publishedUri)
        assertEquals(PostingDraft(), model.state.draft)
        assertNull(file.content)
        val request = server.takeRequest()
        assertEquals("POST /api/at/aid-posts", "${request.method} ${request.path}")
        val body = request.body.readUtf8()
        // Only the ZIP goes out as a place, and the fields the record has no room for stay here.
        assertEquals("""{"countryCode":"US","postalCode":"60601"}""".let(::JSONObject).toString(),
            JSONObject(body).getJSONObject("location").toString())
        assertFalse(body.contains("Step-free") || body.contains(fictionalDraft.startAt))
        assertFalse(JSONObject(body).keys().asSequence().any { "tag" in it.lowercase() || "time" in it.lowercase() })
    }

    @Test fun aLostAnswerKeepsTheDraftAndRepeatsTheSameRequestAfterARestart() {
        drop()
        publishable().publish()
        val first = request()
        assertEquals(fictionalDraft, saved())
        // The app was closed and opened again. Nothing is sent until publish is pressed.
        val again = model()
        assertTrue(again.state.unconfirmed)
        assertFalse(again.state.published)
        assertEquals(1, server.requestCount)
        refuse("providerUnavailable")
        again.publish()
        assertEquals(first, request())
        assertTrue(again.state.unconfirmed)
        confirm()
        again.publish()
        assertEquals(first, request())
        assertTrue(again.state.published)
        assertFalse(again.state.unconfirmed)
        assertNull(file.content)
    }

    @Test fun aChangedPostGetsANewKeyAndTheOriginalKeepsItsOwn() {
        val model = publishable()
        drop()
        model.publish()
        val first = request()
        model.edit(fictionalDraft.copy(title = "Fictional change"))
        assertTrue(model.state.unconfirmed)
        model.edit(fictionalDraft)
        drop()
        model.publish()
        assertEquals(first, request())
        model.edit(fictionalDraft.copy(title = "Fictional change"))
        drop()
        model.publish()
        assertNotEquals(first.first, request().first)
    }

    @Test fun aRefusalPublishesNothingAndSaysWhatItIsAbout() {
        val model = publishable()
        refuse("privateDetails")
        model.publish()
        assertEquals(PostRefusal(RefusalPlace.TEXT, R.string.posting_refused_private), model.state.refusal)
        assertFalse(model.state.unconfirmed)
        assertEquals(fictionalDraft, saved())
        assertNull(drafts.attempt(did))
        model.edit(fictionalDraft.copy(title = "Fictional change"))
        assertNull(model.state.refusal)
        refuse("safetyUnavailable")
        model.publish()
        assertEquals(PostRefusal(RefusalPlace.ACTION, R.string.posting_safety_unavailable), model.state.refusal)
        assertFalse(model.state.unconfirmed)
    }

    @Test fun aLaterRefusalDoesNotSettleAnEarlierLostAnswer() {
        val model = publishable()
        drop()
        model.publish()
        refuse("safetyUnavailable")
        model.publish()
        assertTrue(model.state.unconfirmed)
        // Refusing a changed post says nothing about the first one either.
        val first = drafts.attempt(did)
        model.edit(fictionalDraft.copy(title = "Fictional change"))
        refuse("privateDetails")
        model.publish()
        assertEquals(first, model.state.attempt)
        assertEquals(first, drafts.attempt(did))
    }

    @Test fun sendsNothingWithoutASavedKeyOrWithSomethingMissing() {
        val model = publishable()
        file.failing = true
        model.publish()
        assertEquals(R.string.posting_publish_unsaved, model.state.refusal?.text)
        assertFalse(model.state.unconfirmed)
        file.failing = false
        model.edit(fictionalDraft.copy(title = ""))
        model.publish()
        assertEquals(listOf(PostingIssue.TITLE), model.state.issues)
        assertEquals(0, server.requestCount)
    }

    @Test fun anAnswerAboutSomeoneElsesPostIsNotAConfirmation() {
        val model = publishable()
        answer(contract("authoring-post").put("uri", "at://did:plc:bob/app.patchwork.aid.post/3abc"), 201)
        model.publish()
        assertFalse(model.state.published)
        assertTrue(model.state.unconfirmed)
        assertEquals(fictionalDraft, saved())
    }

    @Test fun aListingFillsAnEmptyFormButNeverReplacesADraftUnasked() {
        val request = PostingDraft(title = "Fictional request", postalCode = "00000", category = AidCategory.OTHER)
        val model = model()
        model.start(request)
        // The ZIP has no known area, so it is left for the person to fill in.
        assertEquals(request.copy(postalCode = ""), model.state.draft)
        assertEquals(model.state.draft, saved())
        model.edit(fictionalDraft)
        model.start(request)
        assertEquals(fictionalDraft, model.state.draft)
        model.answerOffered(false)
        assertNull(model.state.offered)
        assertEquals(fictionalDraft, model.state.draft)
        model.start(request)
        model.answerOffered(true)
        assertEquals("Fictional request", model.state.draft.title)
        assertEquals(model.state.draft, saved())
        assertEquals(0, server.requestCount)
    }

    @Test fun aPostBegunFromAListingWaitsForItsWriterAndGoesWithASignOut() {
        val signedOut = PostDraftStore(file)
        signedOut.start(fictionalDraft)
        assertNull(signedOut.takeStarted(did))
        assertNull(file.content)
        signedOut.keepOnly(did)
        assertEquals(fictionalDraft, signedOut.takeStarted(did))
        assertNull(signedOut.takeStarted(did))
        signedOut.start(fictionalDraft)
        signedOut.keepOnly("did:plc:bob")
        assertNull(signedOut.takeStarted("did:plc:bob"))
        signedOut.start(fictionalDraft)
        signedOut.forget()
        signedOut.keepOnly(did)
        assertNull(signedOut.takeStarted(did))
    }
}

/** A response shared with the server's own tests. */
fun contract(name: String) = JSONObject(java.io.File(System.getProperty("patchwork.contracts"), "$name.json").readText())
fun refusal(name: String): JSONObject =
    JSONObject().put("error", JSONObject().put("code", contract("post-refusals").getJSONObject(name).getString("code")))

/** Runs nothing until asked, like a writer thread that is still busy. */
private class HeldDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queue.add(block) }
    fun run() { while (queue.isNotEmpty()) queue.removeFirst().run() }
}
