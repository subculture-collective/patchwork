package org.example.patchwork.shell.offers

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
class OffersTest {
    private val server = MockWebServer()
    private var refusedSessions = 0
    private val member = MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, { refusedSessions++ })
    // Unconfined runs every step, requests included, before the action returns.
    private fun model(did: String) =
        OffersViewModel(OffersApi(member, did), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
    private val helper = model("did:plc:fictionalhelper")
    private val owner = model("did:plc:fictionalowner")
    private val uri = "at://did:plc:fictionalowner/app.patchwork.aid.post/groceries"
    private val nothing get() = JSONObject().put("pickups", JSONArray()).put("offers", JSONArray()).put("connections", JSONArray())

    @After fun stop() = server.shutdown()

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(status: Int, code: String) = answer(JSONObject().put("error", JSONObject().put("code", code)), status)
    private fun refuse(name: String) = contract("coordination-refusals").getJSONObject(name).let { refuse(it.getInt("status"), it.getString("code")) }
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun RecordedRequest.key() = getHeader("Idempotency-Key")
    private fun changes() = requests().filter { it.method == "POST" }

    private fun post(change: JSONObject.() -> Unit = {}) =
        contract("coordination-post").apply { getJSONArray("results").getJSONObject(0).change() }
    /** What the screen reads: the member's list, then the post. */
    private fun answerRead(mine: JSONObject, change: JSONObject.() -> Unit = {}) { answer(mine); answer(post(change)) }
    private fun OffersViewModel.show(mine: JSONObject, change: JSONObject.() -> Unit = {}): OffersViewModel {
        answerRead(mine, change)
        open(uri)
        requests()
        return this
    }
    private fun JSONObject.offer(index: Int, change: JSONObject.() -> Unit) = apply { getJSONArray("offers").getJSONObject(index).change() }
    private fun JSONObject.pickup(change: JSONObject.() -> Unit) = apply { getJSONArray("pickups").getJSONObject(0).change() }
    private val received get() = contract("coordination-owner")
    private val sent get() = contract("coordination-responder")
    private fun OffersViewModel.waiting() = state.mine!!.offers.first { it.pending }

    @Test fun readsTheListWithTitlesAndTellsEmptyFromFailed() {
        answer(received)
        answer(JSONObject().put("requests", JSONArray().put(JSONObject().put("uri", uri).put("title", "Groceries needed"))))
        owner.reload()
        assertEquals(listOf("accepted", "pending", "pending"), owner.state.mine?.offers?.map { it.status })
        assertEquals(Pickup(uri, 2, true, "assigned", 1, 1), owner.state.mine?.pickup(uri))
        assertEquals("Groceries needed", owner.state.titles[uri])
        assertNull(owner.state.mine!!.offers[1].let(owner.state.mine!!::agreement))
        // Without titles the list still shows.
        answer(nothing)
        refuse(503, "UNAVAILABLE")
        owner.reload()
        assertEquals(emptyList<Offer>(), owner.state.mine?.offers)
        assertNull(owner.state.loadFailure)
        drop()
        owner.reload()
        assertNull(owner.state.mine)
        assertEquals(R.string.member_offline, owner.state.loadFailure)
        answer(sent.offer(0) { put("direction", "sideways") })
        owner.reload()
        assertNull(owner.state.mine)
        assertEquals(R.string.member_failed, owner.state.loadFailure)
    }

    @Test fun sendsOneOfferAndShowsItWaiting() {
        helper.show(nothing)
        assertFalse(helper.state.owner)
        helper.note(" I can bring groceries on Tuesday. ")
        answer(contract("coordination-offer-sent"), 201)
        answerRead(sent)
        helper.respond()
        val body = JSONObject(changes().single().body.readUtf8())
        assertEquals("I can bring groceries on Tuesday.", body.getString("note"))
        assertEquals(setOf("requestUri", "note"), body.keys().asSequence().toSet())
        assertEquals(R.string.offers_sent, helper.state.notice)
        assertEquals("", helper.state.note)
        assertNotNull(helper.state.mine?.standing(uri))
        // It cannot be sent twice from here.
        helper.respond()
        assertEquals(0, requests().size)
    }

    @Test fun aLostAnswerRepeatsItsKeyAndNeverCountsAsSent() {
        helper.show(nothing)
        helper.note("Fictional note")
        drop()
        answerRead(nothing)
        helper.respond()
        assertEquals(R.string.offers_unconfirmed, helper.state.notice)
        assertEquals("Fictional note", helper.state.note)
        val first = changes().single()
        answer(contract("coordination-offer-sent"), 201)
        answerRead(sent)
        helper.respond()
        val second = changes().single()
        assertEquals(first.key(), second.key())
        assertEquals(first.body.readUtf8(), second.body.readUtf8())
        assertEquals(R.string.offers_sent, helper.state.notice)
        // Withdrawn and offered again with the same words, it is a new offer.
        answer(contract("coordination-offer-sent").apply { getJSONObject("offer").put("status", "cancelled") }.put("connection", JSONObject.NULL))
        answerRead(sent.offer(0) { put("status", "cancelled") })
        helper.decide(helper.waiting(), Decision.WITHDRAW)
        assertEquals("cancel", JSONObject(changes().single().body.readUtf8()).getString("decision"))
        assertEquals(R.string.offers_withdrawn, helper.state.notice)
        helper.note("Fictional note")
        answer(contract("coordination-offer-sent"), 201)
        answerRead(sent)
        helper.respond()
        assertNotEquals(first.key(), changes().single().key())
    }

    @Test fun aLostAnswerThatWentThroughIsFoundInTheList() {
        helper.show(nothing)
        helper.note("Fictional note")
        drop()
        answerRead(sent)
        helper.respond()
        assertEquals(R.string.offers_sent, helper.state.notice)
        assertEquals("", helper.state.note)
    }

    @Test fun aRepeatedKeyCannotBringBackAnAnswerThatIsNoLongerTrue() {
        helper.show(nothing)
        drop()
        drop()
        helper.respond()
        assertNull(helper.state.mine)
        // Meanwhile the owner declined it. The server repeats its first answer for the key.
        val declined = sent.offer(0) { put("status", "declined") }
        answerRead(declined)
        helper.reload()
        answer(contract("coordination-offer-sent"), 201)
        answerRead(declined)
        helper.respond()
        assertEquals(R.string.offers_changed, helper.state.notice)
        assertNull(helper.state.mine?.standing(uri))
    }

    @Test fun everyRefusalSaysWhyAndKeepsTheNote() {
        mapOf("ownRequest" to R.string.offers_refused_own, "examplePost" to R.string.offers_refused_demo,
            "closedPost" to R.string.offers_refused_closed, "missingPost" to R.string.offers_gone,
            "otherDeactivated" to R.string.offers_refused_deactivated, "blocked" to R.string.offers_refused_blocked,
            "underReview" to R.string.offers_refused_moderation, "alreadyAnswered" to R.string.offers_refused_already,
            "noVolunteerProfile" to R.string.offers_refused_profile).forEach { (name, text) ->
            helper.show(nothing)
            helper.note("Fictional note")
            refuse(name)
            answerRead(nothing)
            helper.respond()
            assertEquals(name, text, helper.state.notice)
            assertEquals("Fictional note", helper.state.note)
            assertEquals(name == "noVolunteerProfile", helper.state.needsProfile)
            val refused = changes().single().key()
            // The server settled that try, so the next one is new.
            refuse(name)
            answerRead(nothing)
            helper.respond()
            assertNotEquals(refused, changes().single().key())
        }
    }

    @Test fun consentAndDeactivationEndInNoChangeAndCheckTheSession() {
        for ((code, text) in listOf("CURRENT_POLICY_CONSENT_REQUIRED" to R.string.member_consent_required,
            "ACCOUNT_DEACTIVATED" to R.string.auth_expired)) {
            owner.show(received)
            refusedSessions = 0
            refuse(403, code)
            refuse(403, code)
            owner.decide(owner.waiting(), Decision.ACCEPT)
            assertEquals(text, owner.state.notice)
            assertEquals(text, owner.state.loadFailure)
            assertNull(owner.state.mine)
            assertEquals(2, refusedSessions)
            requests()
        }
    }

    @Test fun acceptsOnlyWithAnArrangementBehindIt() {
        owner.show(received.pickup { put("occupied", 0).put("active", 0) }.offer(0) { put("status", "pending") }
            .put("connections", JSONArray()))
        assertTrue(owner.state.owner)
        answer(contract("coordination-offer-accepted"))
        answerRead(received)
        owner.decide(owner.waiting(), Decision.ACCEPT)
        assertEquals(R.string.offers_accepted, owner.state.notice)
        assertEquals("did:plc:fictionalhelper", owner.state.mine!!.agreement(owner.state.mine!!.offers[0])?.counterpart)
        requests()
        // An answer without one is not a success, whatever its HTTP status.
        answer(contract("coordination-offer-accepted").put("connection", JSONObject.NULL))
        answerRead(received)
        owner.decide(owner.waiting(), Decision.ACCEPT)
        assertEquals(R.string.offers_unconfirmed, owner.state.notice)
        assertEquals(2, owner.state.mine!!.offers.count { it.pending })
    }

    @Test fun aLostDecisionRepeatsItsKey() {
        owner.show(received)
        val offer = owner.waiting()
        drop()
        answerRead(received)
        owner.decide(offer, Decision.ACCEPT)
        assertEquals(R.string.offers_unconfirmed, owner.state.notice)
        refuse(503, "UNAVAILABLE")
        answerRead(received)
        owner.decide(offer, Decision.ACCEPT)
        // Declining instead is another decision with its own key.
        drop()
        answerRead(received)
        owner.decide(offer, Decision.DECLINE)
        val (first, second, third) = changes().map { it.key() }
        assertEquals(first, second)
        assertNotEquals(first, third)
    }

    @Test fun staleAndConcurrentDecisionsAreRefusedAndRefreshed() {
        val gone = received.offer(1) { put("status", "cancelled") }
        val full = received.pickup { put("occupied", 2).put("active", 2) }
        val cases = listOf(Triple("noLongerWaiting", R.string.offers_refused_stale, gone),
            Triple("expired", R.string.offers_refused_expired, received.offer(1) { put("status", "expired") }),
            Triple("pickupFull", R.string.offers_refused_full, full),
            Triple("alreadyHelping", R.string.offers_refused_committed, received),
            Triple("blocked", R.string.offers_refused_blocked, received.apply { getJSONArray("offers").remove(1) }),
            Triple("notYours", R.string.offers_refused_forbidden, received))
        for ((name, text, now) in cases) {
            owner.show(received)
            val stale = owner.waiting()
            refuse(name)
            answerRead(now)
            owner.decide(stale, Decision.ACCEPT)
            assertEquals(name, text, owner.state.notice)
            assertEquals(name, now.getJSONArray("offers").length(), owner.state.mine?.offers?.size)
            assertEquals(1, changes().size)
            // What another device settled cannot be decided again from the old screen.
            if (owner.state.mine?.offers?.any { it.id == stale.id && it.pending } != true) {
                owner.decide(stale, Decision.ACCEPT)
                assertEquals(0, requests().size)
            }
        }
        owner.show(received)
        refuse("pickupFull")
        answerRead(full)
        owner.decide(owner.waiting(), Decision.ACCEPT)
        assertTrue(owner.state.mine!!.pickup(uri)!!.full)
        assertEquals("pending", owner.state.mine!!.offers[1].status)
    }

    @Test fun nothingCanBeDecidedUntilTheListLoadsAgain() {
        owner.show(received)
        val offer = owner.waiting()
        refuse("noLongerWaiting")
        drop()
        owner.decide(offer, Decision.ACCEPT)
        assertEquals(R.string.offers_refused_stale, owner.state.notice)
        assertEquals(R.string.member_offline, owner.state.loadFailure)
        requests()
        owner.decide(offer, Decision.ACCEPT)
        owner.setCapacity(3)
        owner.closePickup()
        owner.suggest()
        assertEquals(0, requests().size)
    }

    @Test fun setsPlacesNeverBelowWhatIsTakenAndClosesOnlyWithoutHelpers() {
        val free = received.pickup { put("occupied", 0).put("active", 0).put("configured", false).put("helperCapacity", 1).put("status", "open") }
        owner.show(free)
        assertFalse(owner.state.mine!!.pickup(uri)!!.canClose)
        owner.setCapacity(21)
        owner.setCapacity(0)
        assertEquals(0, requests().size)
        answer(contract("coordination-pickup-saved"))
        val saved = received.pickup { put("occupied", 0).put("active", 0).put("status", "open") }
        answerRead(saved)
        owner.setCapacity(2)
        val body = JSONObject(changes().single().body.readUtf8())
        assertEquals(listOf("set-capacity", 2, uri), listOf(body["action"], body["helperCapacity"], body["requestUri"]))
        assertEquals(R.string.offers_places_saved, owner.state.notice)
        // Someone was accepted on another device in the meantime.
        refuse("belowCommitments")
        answerRead(received.pickup { put("occupied", 2).put("active", 2) })
        owner.setCapacity(1)
        assertEquals(R.string.offers_refused_capacity, owner.state.notice)
        assertEquals(2..20, owner.state.mine!!.pickup(uri)!!.places)
        requests()
        owner.closePickup()
        assertEquals(0, requests().size)
        owner.show(saved)
        refuse("activeHelpers")
        answerRead(received)
        owner.closePickup()
        assertEquals(R.string.offers_refused_active, owner.state.notice)
        owner.show(saved)
        answer(contract("coordination-pickup-saved").apply { getJSONObject("pickup").put("status", "resolved") })
        answerRead(received.pickup { put("status", "resolved") }, { put("status", "resolved") })
        owner.closePickup()
        assertEquals(R.string.offers_pickup_closed, owner.state.notice)
    }

    @Test fun suggestionsKeepTheServersReasonsAndNothingElse() {
        val open = received.pickup { put("status", "open") }
        owner.show(open)
        owner.search("es", "wheelchair-accessible")
        answer(contract("coordination-suggestions"))
        owner.suggest()
        val body = JSONObject(changes().single().body.readUtf8())
        assertEquals("[\"es\"]", body.getJSONArray("requiredLanguages").toString())
        val volunteer = owner.state.suggestions!!.single { it.kind == "volunteer" }
        assertEquals(listOf(Reason(ReasonKind.CATEGORY, "food"), Reason(ReasonKind.AVAILABILITY, "within-24h"),
            Reason(ReasonKind.DISTANCE, "1.4"), Reason(ReasonKind.LANGUAGES, "es"),
            Reason(ReasonKind.ACCESS, "wheelchair-accessible"), Reason(ReasonKind.NOT_VERIFIED)), volunteer.reasons)
        val listing = owner.state.suggestions!!.single { it.kind == "resource" }
        assertTrue(listing.ref.startsWith("at://"))
        assertTrue(listing.reasons.none { it.kind == ReasonKind.OTHER })
        assertEquals(Reason(ReasonKind.OTHER, "A later reason."), reason("A later reason."))
        assertEquals(Reason(ReasonKind.DISTANCE_COUNTY, "12.0"), reason("Approximate distance is 12.0 km from the county area."))
        // An answer that scores or assigns people contradicts what the screen says.
        answer(contract("coordination-suggestions").apply { getJSONObject("policy").put("automaticAssignment", true) })
        owner.suggest()
        assertNull(owner.state.suggestions)
        assertEquals(R.string.member_failed, owner.state.notice)
        refuse("requestClosedToSuggestions")
        answerRead(received)
        owner.suggest()
        assertEquals(R.string.offers_refused_closed, owner.state.notice)
        requests()
        owner.search("x", "")
        owner.suggest()
        assertEquals(R.string.offers_search_invalid, owner.state.notice)
        assertEquals(0, requests().size)
    }

    @Test fun saysBeforeSendingWhyAPostCannotBeAnswered() {
        fun closed(change: JSONObject.() -> Unit) = helper.show(nothing, change).state.post!!.closed()
        assertNull(closed {})
        // Several people can help with a request, but something offered goes to one.
        assertNull(closed { put("status", "in-progress") })
        assertEquals(Closed.ENDED, closed { put("status", "in-progress").put("postType", "offer") })
        assertEquals(Closed.ENDED, closed { put("status", "resolved") })
        assertEquals(Closed.DEMO, closed { put("recordOrigin", "synthetic") })
        assertEquals(Closed.UNKNOWN, closed { put("status", "future") })
        assertEquals(Closed.UNKNOWN, closed { put("postType", "future") })
        helper.respond()
        assertEquals(0, requests().size)
        // A block hides the post without saying so.
        answer(nothing)
        refuse("hiddenPost")
        helper.reload()
        assertTrue(helper.state.gone)
        assertNull(helper.state.loadFailure)
        helper.respond()
        assertEquals(2, requests().size)
    }

    @Test fun anAcceptedOfferStandsOnlyWhileItsArrangementDoes() {
        fun mine(status: String) = contract("coordination-owner").apply {
            put("offers", JSONArray().put(getJSONArray("offers").getJSONObject(0).put("direction", "sent")))
            getJSONArray("connections").getJSONObject(0).put("status", status)
        }
        for ((status, stands) in listOf("active" to true, "completed" to true, "cancelled" to false, "expired" to false, "future" to false)) {
            assertEquals(status, stands, helper.show(mine(status)).state.mine?.standing(uri) != null)
        }
    }

    @Test fun anotherPostStartsWithoutTheLastOnesNote() {
        helper.show(nothing)
        helper.note("x".repeat(999) + "\uD83D\uDE00")
        assertEquals(999, helper.state.note.length)
        answer(nothing)
        refuse("hiddenPost")
        helper.open("$uri-other")
        assertEquals("", helper.state.note)
        assertFalse(helper.state.toString().contains("x"))
    }
}
