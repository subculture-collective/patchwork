package org.example.patchwork.shell.ownlistings

import java.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.posting.testGeography
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

private class HeldDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
    fun run() { while (queue.isNotEmpty()) queue.removeFirst().run() }
}

class OwnListingViewModelTest {
    private val server = MockWebServer()
    // One address, not "localhost": after a dropped connection the client would otherwise try the other one.
    private val api = OwnListingsApi(
        MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, {}), "did:plc:alice")
    private var time = Instant.parse("2026-07-10T12:00:00Z")
    private val uri = stored.uri

    @After fun stop() = server.shutdown()

    private fun model(io: CoroutineDispatcher = Dispatchers.Unconfined) = OwnListingViewModel(api, ::testGeography,
        CoroutineScope(Dispatchers.Unconfined), io) { time }

    private fun answer(body: String, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body))

    private fun read(listing: JSONObject = fixture("own-listing")) = answer(listing.toString())

    private fun refuse(name: String) {
        val refusal = fixture("own-listing-refusals").getJSONObject(name)
        answer(JSONObject().put("error", JSONObject().put("code", refusal.getString("code"))).toString(),
            refusal.getInt("status"))
    }

    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))

    private fun request() = server.takeRequest()

    private fun RecordedRequest.json() = JSONObject(body.clone().readUtf8())

    private fun OwnListingViewModel.type(draft: OwnDraft) = draft.forEach { (field, value) -> change(field, value) }

    private fun filled() = model().apply { add("", ""); type(typed) }

    @Test fun publishesOnceAndSaysTheDirectoryHasToPickItUp() {
        val model = filled()
        answer(fixtureText("own-listing-published"), 201)
        model.submit()
        val sent = request()
        assertEquals("POST", sent.method)
        assertEquals("/api/at/directory-resources", sent.path)
        assertNotNull(sent.getHeader("Idempotency-Key"))
        assertEquals(plain(publishRequest), plain(sent.json()))
        assertEquals(OwnDone.PUBLISHED, model.state.done)
        model.submit()
        assertEquals(1, server.requestCount)
        model.close()
        assertNull(model.state.task)
    }

    @Test fun aSecondPressWhileSendingSendsNothing() {
        val held = HeldDispatcher()
        val model = model(held).apply { add("", ""); type(typed) }
        answer(fixtureText("own-listing-published"), 201)
        model.submit()
        model.submit()
        model.change(OwnField.NAME, "Changed while sending")
        model.close()
        assertEquals(OwnTask.ADD, model.state.task)
        assertFalse(model.state.asking)
        held.run()
        assertEquals(1, server.requestCount)
        assertEquals(OwnDone.PUBLISHED, model.state.done)
    }

    @Test fun aRetryAfterALostAnswerIsTheSameRequest() {
        val model = filled()
        drop()
        model.submit()
        assertNull(model.state.done)
        assertTrue(model.state.unconfirmed)
        assertEquals(R.string.member_offline, model.state.notice)
        assertEquals(typed, model.state.draft)
        val first = request()
        time = time.plusSeconds(60)
        answer(fixtureText("own-listing-published"), 201)
        model.submit()
        val second = request()
        assertEquals(first.getHeader("Idempotency-Key"), second.getHeader("Idempotency-Key"))
        assertEquals(first.json().toString(), second.json().toString())
        assertEquals(OwnDone.PUBLISHED, model.state.done)
    }

    @Test fun aChangeAfterALostAnswerThatHadPublishedSaysItWasNotSent() {
        val model = filled()
        drop()
        model.submit()
        model.change(OwnField.NAME, "Fictional Corner Pantry again")
        refuse("earlierTryPublished")
        model.submit()
        assertTrue(model.state.stuck)
        assertEquals(R.string.own_listings_already_published, model.state.notice)
        assertEquals("Fictional Corner Pantry again", model.state.draft[OwnField.NAME])
        model.submit()
        assertEquals(2, server.requestCount)
        // The text is still the person's until they say otherwise.
        model.close()
        assertTrue(model.state.asking)
    }

    @Test fun aRefusalSaysWhyAndKeepsTheText() {
        val texts = mapOf("privateDetails" to R.string.own_listings_refused_private,
            "emergency" to R.string.own_listings_refused_emergency,
            "outsideUnitedStates" to R.string.own_listings_refused_outside_us,
            "safetyUnavailable" to R.string.own_listings_refused_safety_down,
            "invalid" to R.string.own_listings_refused_invalid,
            "notTheOwner" to R.string.own_listings_not_allowed)
        val model = filled()
        texts.forEach { (name, text) ->
            refuse(name)
            model.submit()
            assertEquals(name, text, model.state.notice)
            assertFalse(name, model.state.unconfirmed)
            assertFalse(name, model.state.stuck)
            assertNull(name, model.state.done)
            assertEquals(name, typed, model.state.draft)
        }
        refuse("accountServerUnavailable")
        model.submit()
        assertEquals(R.string.own_listings_server_down, model.state.notice)
        assertTrue(model.state.unconfirmed)
    }

    /** The server names a listing after its key and keeps a held one hidden, so corrected text needs another key. */
    @Test fun correctedTextIsNotPublishedAtTheAddressThatWasHeld() {
        val model = filled()
        refuse("privateDetails")
        model.submit()
        model.change(OwnField.ELIGIBILITY, "Walk in")
        answer(fixtureText("own-listing-published"), 201)
        model.submit()
        assertNotEquals(request().getHeader("Idempotency-Key"), request().getHeader("Idempotency-Key"))
        assertEquals(OwnDone.PUBLISHED, model.state.done)
    }

    @Test fun aLostAnswerKeepsTheKeyUntilTheSafetyCheckRefuses() {
        val model = filled()
        drop()
        model.submit()
        refuse("safetyUnavailable")
        model.submit()
        // Nothing says what became of the first try.
        assertTrue(model.state.unconfirmed)
        refuse("privateDetails")
        model.submit()
        // The server would have repeated the first answer if that try had published.
        assertFalse(model.state.unconfirmed)
        answer(fixtureText("own-listing-published"), 201)
        model.submit()
        val keys = List(4) { request().getHeader("Idempotency-Key") }
        assertEquals(1, keys.take(3).toSet().size)
        assertNotEquals(keys[0], keys[3])
    }

    @Test fun nothingIsSentWhileAFieldIsWrong() {
        val model = model().apply { add("", "") }
        assertTrue(model.state.problems.isEmpty())
        model.submit()
        assertEquals(R.string.own_listings_check, model.state.notice)
        assertEquals(OwnProblem.MISSING, model.state.problems[OwnField.NAME])
        assertEquals(0, server.requestCount)
    }

    @Test fun aSearchedZipGivesAPositionToStartFromAndNothingElseDoes() {
        val none = model().apply { add("", "") }
        assertEquals("", none.state.draft[OwnField.LATITUDE])
        assertFalse(none.state.fromSearch)

        val model = model().apply { add("60601", "") }
        val area = testGeography().selected("60601", "")!!
        assertTrue(model.state.fromSearch)
        assertEquals(fieldText(approximate(area.latitude)), model.state.draft[OwnField.LATITUDE])
        assertEquals(fieldText(approximate(area.longitude)), model.state.draft[OwnField.LONGITUDE])
        // Nothing has been typed, so there is nothing to ask about.
        model.close()
        assertNull(model.state.task)
    }

    @Test fun savesOverTheVersionThatWasReadAndKeepsItsVerification() {
        val model = model()
        read()
        model.edit(uri)
        assertEquals("/api/at/directory-resources", request().requestUrl!!.encodedPath)
        assertEquals(stored.draft, model.state.draft)
        assertFalse(model.state.dirty)
        model.change(OwnField.NAME, "Fictional Corner Pantry and Library")
        time = Instant.parse("2026-07-11T09:00:00Z")
        answer(fixtureText("own-listing-saved"))
        model.submit()
        val sent = request()
        assertEquals("PUT", sent.method)
        assertEquals(plain(saveRequest), plain(sent.json()))
        assertEquals(OwnDone.SAVED, model.state.done)
    }

    private fun changed(name: String = "Fictional Corner Pantry", hours: String = "Sundays 1 to 3") =
        fixture("own-listing").put("cid", "bafy-elsewhere").apply {
            getJSONObject("record").put("name", name).put("openHours", hours)
        }

    @Test fun aListingChangedElsewhereKeepsTheTextAndShowsWhatIsPublished() {
        val model = model()
        read()
        model.edit(uri)
        model.change(OwnField.NAME, "Fictional Library Pantry")
        refuse("changedElsewhere")
        read(changed(name = "Fictional Other Pantry"))
        model.submit()
        assertNull(model.state.done)
        assertEquals(R.string.own_listings_conflict, model.state.notice)
        // Their field stays, beside the published one. A field they left alone takes what is published.
        assertEquals("Fictional Library Pantry", model.state.draft[OwnField.NAME])
        assertEquals("Fictional Other Pantry", model.state.published!![OwnField.NAME])
        assertEquals("Sundays 1 to 3", model.state.draft[OwnField.HOURS])
        answer(fixtureText("own-listing-saved"))
        model.submit()
        val requests = List(4) { request() }
        assertEquals("bafy-elsewhere", requests[3].json().getString("expectedCid"))
        assertNotEquals(requests[1].getHeader("Idempotency-Key"), requests[3].getHeader("Idempotency-Key"))
        assertEquals(OwnDone.SAVED, model.state.done)
    }

    @Test fun aSaveWhoseAnswerWasLostIsNotAConflictWhenItWentThrough() {
        val model = model()
        read()
        model.edit(uri)
        model.change(OwnField.NAME, "Fictional Library Pantry")
        drop()
        model.submit()
        assertTrue(model.state.unconfirmed)
        refuse("changedElsewhere")
        read(changed(name = "Fictional Library Pantry", hours = "Saturdays 9 to 12"))
        model.submit()
        assertEquals(OwnDone.SAVED, model.state.done)
    }

    @Test fun aListingThatCannotBeReadCanBeTriedAgain() {
        val model = model()
        drop()
        model.edit(uri)
        assertEquals(R.string.member_offline, model.state.loadFailure)
        model.submit()
        read()
        model.retry()
        assertNull(model.state.loadFailure)
        assertEquals(stored.draft, model.state.draft)
        assertEquals(2, server.requestCount)
    }

    @Test fun aListingThatIsGoneSaysSo() {
        val model = model()
        refuse("gone")
        model.edit(uri)
        assertEquals(R.string.own_listings_gone, model.state.loadFailure)
    }

    @Test fun asksBeforeLeavingWithUnsavedText() {
        val model = model()
        read()
        model.edit(uri)
        model.change(OwnField.HOURS, "Mondays")
        model.close()
        assertTrue(model.state.asking)
        model.keepEditing()
        assertEquals("Mondays", model.state.draft[OwnField.HOURS])
        model.close()
        model.discard()
        assertNull(model.state.task)
        assertTrue(model.state.draft.isEmpty())
    }

    @Test fun deletesOnlyAfterAskingAndNamesTheVersion() {
        val model = model()
        model.remove(uri)
        assertEquals(0, server.requestCount)
        read()
        answer("", 204)
        model.confirmDelete()
        assertEquals("GET", request().method)
        val sent = request()
        assertEquals("DELETE", sent.method)
        assertEquals(plain(removeRequest), plain(sent.json()))
        assertNotNull(sent.getHeader("Idempotency-Key"))
        assertEquals(OwnDone.DELETED, model.state.done)
        model.close()
        assertEquals(setOf(uri), model.state.removed)
    }

    @Test fun keepingTheListingSendsNothing() {
        val model = model()
        model.remove(uri)
        model.close()
        assertNull(model.state.task)
        assertEquals(0, server.requestCount)
    }

    @Test fun aDeleteWhoseAnswerWasLostIsFoundToBeDone() {
        val model = model()
        model.remove(uri)
        read()
        drop()
        model.confirmDelete()
        assertTrue(model.state.unconfirmed)
        assertNull(model.state.done)
        refuse("gone")
        model.confirmDelete()
        assertEquals(OwnDone.DELETED, model.state.done)
    }

    @Test fun aListingThatChangedJustNowIsNotDeletedUnasked() {
        val model = model()
        model.remove(uri)
        read()
        refuse("changedElsewhere")
        model.confirmDelete()
        assertNull(model.state.done)
        assertFalse(model.state.unconfirmed)
        assertEquals(R.string.own_listings_delete_changed, model.state.notice)
    }

    @Test fun anotherRecordThanTheOneAskedForIsNotShown() {
        val model = model()
        read(fixture("own-listing").put("uri", "at://did:plc:bob/app.patchwork.directory.resource/other"))
        model.edit(uri)
        assertNull(model.state.current)
        assertEquals(R.string.own_listings_load_failed, model.state.loadFailure)
    }
}
