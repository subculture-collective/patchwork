package org.example.patchwork.shell.listingreview

import java.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import org.example.patchwork.shell.listingeditor.ListingField
import org.example.patchwork.shell.moderation.FakeLock
import org.example.patchwork.shell.moderation.UNLOCK_WINDOW_MS
import org.example.patchwork.shell.moderation.UnlockGate
import org.example.patchwork.shell.moderation.read
import org.example.patchwork.shell.profile.ProfileServer
import org.example.patchwork.shell.profile.fixture
import org.example.patchwork.shell.profile.wire
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ListingReviewTest {
    /** Holds each request back until the test lets it run. */
    private class Held : CoroutineDispatcher() {
        val waiting = ArrayDeque<Runnable>()
        var holding = false
        override fun dispatch(context: CoroutineContext, block: Runnable) { if (holding) waiting += block else block.run() }
        fun run() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }
    }

    private val me = "did:plc:fictionalreviewer"
    private val now = Instant.parse("2026-12-15T12:00:00Z")
    private val server = ProfileServer()
    private val held = Held()
    private var elapsed = 0L
    private val lock = FakeLock()
    private val api = ListingReviewApi(server.api)
    private val model = ListingReviewViewModel(me, api, server.scope(), held, UnlockGate { elapsed }) { now }
    private val refusals = fixture("listing-review-refusals")
    private val corrections = fixture("listing-review-corrections")
    private val claims = fixture("listing-review-claims")
    private val services = fixture("listing-review-services")
    private val evidence = fixture("listing-review-evidence")
    private val requests = fixture("listing-review-requests")
    private val decided = fixture("listing-review-decided")
    private val listing = fixture("listing-detail")
    private val open get() = model.state.open!!
    private val reason = "The fictional page confirms it."

    @After fun stop() = server.stop()

    private fun refuse(name: String) = refusals.getJSONObject(name).let { server.refuse(it.getString("code"), it.getInt("status")) }
    private fun copy(source: JSONObject, edit: JSONObject.() -> Unit) = JSONObject(source.toString()).apply(edit)
    private fun JSONObject.item(index: Int, list: String = "items"): JSONObject = getJSONArray(list).getJSONObject(index)
    private fun without(source: JSONObject, index: Int) = copy(source) { getJSONArray("items").remove(index) }
    private fun skip(count: Int) = repeat(count) { server.sent() }

    private fun openCorrection(index: Int = 0) {
        server.answer(corrections)
        model.start()
        server.answer(corrections)
        model.open(model.state.list.items!![index])
        skip(2)
    }
    private fun openClaim(index: Int = 0) {
        server.answer(claims)
        model.show(Part.CLAIMS)
        server.answer(claims)
        model.open(model.state.list.items!![index])
        skip(2)
    }
    private fun openFact(field: FactField = FactField.HOURS) {
        server.answer(services)
        model.show(Part.SERVICES)
        server.answer(evidence)
        model.open(model.state.list.items!!.first())
        server.answer(evidence)
        model.open(model.state.facts.items!!.first { (it as FactItem).field == field })
        skip(3)
    }
    private fun decide(choice: Choice, words: String = " $reason ") {
        model.choose(choice)
        model.edit(words)
        model.ask()
        model.confirm(lock)
    }
    private fun review(edit: JSONObject.() -> Unit = {}) = copy(evidence) {
        item(4).put("review", copy(decided.getJSONObject("fact").getJSONObject("review"), edit))
    }

    // ---- Reading

    @Test fun theListsAreReadAsTheServerSendsThem() {
        server.answer(corrections)
        model.start()
        assertEquals("GET /api/resource-corrections/review?page=1", server.sent().line)
        val (plain, asked, provided) = model.state.list.items!!.map { it as CorrectionItem }
        assertEquals("https://resources.example.test/contact", plain.source)
        assertEquals(CorrectionCategory.CONTACT, plain.category)
        assertEquals(CorrectionStatus.NEEDS_INFORMATION, asked.status)
        assertEquals("Which hours does it keep on Saturdays?", asked.response)
        assertTrue(provided.fromProvider && provided.readable)
        assertEquals("kitchen@resources.example.test", provided.recipient)
        // The provider left the phone number out, which removes it.
        assertEquals(mapOf(ListingField.HOURS to "Wednesdays, 9 to 1 (fictional).",
            ListingField.WEBSITE to "https://resources.example.test/info", ListingField.PHONE to ""), provided.changes)

        server.answer(claims)
        model.show(Part.CLAIMS)
        assertEquals("GET /api/organizations/resource-claims", server.sent().line)
        val claim = model.state.list.items!!.first() as ClaimItem
        assertEquals("Fictional Kitchen Collective", claim.organization)
        assertEquals(ClaimStatus.PENDING, claim.status)

        server.answer(services)
        model.show(Part.SERVICES)
        assertEquals("GET /api/admin/source-refresh/directory-evidence/services?status=pending", server.sent().line)
        server.answer(evidence)
        model.open(model.state.list.items!!.first())
        val request = server.sent()
        assertEquals("POST /api/admin/source-refresh/directory-evidence", request.line)
        assertEquals(wire(JSONObject("""{"subjectType":"service","subjectId":"fictional-meals"}""")), wire(request.body))
        val facts = model.state.facts.items!!.map { it as FactItem }
        assertTrue(facts.all { it.value != null && it.sourceUrl.startsWith("https://") })
        assertEquals(listOf(null, 1, null, null, null, null), facts.map { it.review?.revision })
        assertEquals(FactValue.Words(listOf("Ages 18 and over")), facts[3].value)
        assertEquals(listOf(true), facts.filter { it.current }.map { it.field == FactField.COST })
        assertNull(facts[2].expiresAt)
        assertFalse("${model.state}$provided$claim${facts[0]}".contains("ictional"))
    }

    /** What a new server sends must not look like something this app knows, and must not be decided here. */
    @Test fun wordsFromANewerServerAreNotDecided() {
        val odd = copy(corrections) {
            item(0).put("status", "paused").put("category", "poem")
            item(2).getJSONObject("provider_answer").getJSONObject("patch").put("logo", "fictional")
        }
        server.answer(odd)
        val (unknown, _, partly) = api.corrections(1).items
        assertEquals(CorrectionCategory.UNKNOWN, unknown.category)
        assertEquals(emptyList<Choice>(), unknown.choices(me, now))
        assertEquals(CorrectionChoice.entries - CorrectionChoice.APPLY, partly.choices(me, now))
        server.answer(copy(claims) { item(0, "claims").put("status", "disputed") })
        assertEquals(emptyList<Choice>(), api.claims().items.first().choices(me, now))
        server.answer(copy(evidence) {
            item(0).getJSONObject("assertion").put("value", "by-owl")
            item(1).getJSONObject("assertion").put("field", "mood")
            item(4).getJSONObject("assertion").getJSONObject("evidence").put("conflictState", "tense")
        })
        val facts = api.evidence("fictional-meals").items
        assertNull(facts[0].value)
        assertEquals(FactField.UNKNOWN, facts[1].field)
        for (index in listOf(0, 1, 4)) assertEquals(emptyList<Choice>(), facts[index].choices(me, now))
        server.answer(JSONObject().put("items", JSONArray().put(JSONObject())))
        model.start()
        assertEquals("INVALID_RESPONSE", model.state.list.failure)
        assertNull(model.state.list.items)
    }

    @Test fun aFactAllowsWhatTheServerAllows() {
        val table = fixture("listing-review-transitions")
        val at = Instant.parse(table.getString("now"))
        val choices = table.getJSONArray("decisions").let { List(it.length()) { i -> read<FactChoice>(it.getString(i)) } }
        assertEquals(FactChoice.entries - FactChoice.UNKNOWN, choices)
        val names = mapOf("unchanged" to FactRefusal.UNCHANGED, "conflict-open" to FactRefusal.CONFLICT_OPEN,
            "confirmation-missing" to FactRefusal.NOT_CONFIRMED, "not-current" to FactRefusal.NOT_CURRENT,
            "no-open-conflict" to FactRefusal.NO_CONFLICT)
        server.answer(evidence)
        val base = api.evidence("fictional-meals").items.first()
        val cases = table.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            fun date(key: String) = if (case.isNull(key)) null else case.getString(key)
            val fact = base.copy(status = read(case.getString("reviewState")), conflict = read(case.getString("conflictState")),
                confirmedAt = date("confirmedAt"), expiresAt = date("expiresAt"))
            val expected = case.getJSONArray("refusals").let { List(it.length()) { c -> if (it.isNull(c)) null else names.getValue(it.getString(c)) } }
            assertEquals("$case", expected, choices.map { fact.refusal(it, at) })
        }
    }

    @Test fun everyPageOfEvidenceIsRead() {
        val first = copy(evidence) { put("nextCursor", "fictional-meals:hours"); getJSONArray("items").remove(5) }
        val second = copy(evidence) { repeat(5) { getJSONArray("items").remove(0) } }
        server.answer(first); server.answer(second)
        assertEquals(6, api.evidence("fictional-meals").items.size)
        assertFalse(server.sent().body!!.has("after"))
        assertEquals("fictional-meals:hours", server.sent().body!!.getString("after"))
    }

    // ---- Who may decide

    @Test fun aClaimOfOnesOwnOrganizationIsLeftToSomeoneElse() {
        server.answer(claims)
        val (other, own, approved) = api.claims().items
        assertEquals(listOf(ClaimChoice.APPROVE, ClaimChoice.DENY), other.choices(me, now))
        assertEquals(emptyList<Choice>(), own.choices(me, now))
        assertEquals(listOf(ClaimChoice.REVOKE), approved.choices(me, now))
        assertEquals(emptyList<Choice>(), other.choices(other.applicant, now))
    }

    @Test fun aFactOnesOwnAccountCollectedIsLeftToSomeoneElse() {
        server.answer(copy(evidence) {
            item(0).put("collectedBy", JSONObject().put("kind", "you"))
            item(1).put("collectedBy", JSONObject().put("kind", "account"))
            item(2).put("collectedBy", JSONObject.NULL)
            // An older server does not say it.
            item(3).remove("collectedBy")
        })
        val facts = api.evidence("fictional-meals").items
        assertEquals(listOf(CollectorKind.YOU, CollectorKind.ACCOUNT, CollectorKind.UNKNOWN, CollectorKind.UNKNOWN, CollectorKind.SOURCE,
            CollectorKind.SOURCE), facts.map { it.collector.kind })
        assertEquals("fictional-import", facts[4].collector.name)
        assertEquals(listOf(true, false, false, false, false, false), facts.map { it.choices(me, now).isEmpty() })
    }

    /** A member without the role is sent their own claims by the same route. */
    @Test fun nothingIsShownToSomeoneWhoIsNotAReviewer() {
        server.answer(claims)
        model.show(Part.CLAIMS)
        server.answer(copy(claims) { put("reviewer", false) })
        model.refresh()
        assertEquals(ReviewState(denied = true), model.state)
        // Nothing is asked again while the screen says so.
        model.start()
        assertEquals(2, server.requests)
    }

    @Test fun losingTheRoleTakesEverythingAway() {
        openCorrection()
        refuse("notReviewer")
        decide(CorrectionChoice.DENY)
        assertEquals(ReviewState(denied = true), model.state)
    }

    @Test fun aRefusedSelfReviewKeepsTheItemAndSaysWhy() {
        openFact()
        refuse("independent")
        decide(FactChoice.ACCEPT)
        assertFalse(model.state.denied)
        assertEquals(ReviewNotice.REFUSED, open.notice)
        assertEquals("INDEPENDENT_REVIEW_REQUIRED", open.refusal)
        assertNull(open.unanswered)
    }

    // ---- Deciding

    @Test fun aQuestionIsSentBackAndTheListKeepsItsPlace() {
        openCorrection()
        model.choose(CorrectionChoice.ASK)
        model.edit("Too short")
        model.ask()
        assertFalse(open.asking)
        server.answer(decided.getJSONObject("correction")); server.answer(corrections)
        decide(CorrectionChoice.ASK, "Which fictional number is right?")
        val sent = server.sent()
        assertEquals("POST /api/resource-corrections/review", sent.line)
        assertEquals(wire(requests.getJSONObject("correctionAsked")), wire(sent.body))
        assertNull(model.state.open)
        assertEquals(0, model.state.list.place)
        assertTrue(model.state.list.recorded)
        assertEquals("GET /api/resource-corrections/review?page=1", server.sent().line)
    }

    @Test fun aCorrectionIsAppliedToTheListingThatWasLoaded() {
        openCorrection()
        model.choose(CorrectionChoice.APPLY)
        model.edit(reason)
        model.editField(ListingField.PHONE)
        model.editValue(ListingField.PHONE, "+1-202-555-0199")
        model.editSource("https://resources.example.test/contact")
        assertFalse(open.complete)
        server.answer(listing)
        model.loadListing()
        assertTrue(server.sent().line.startsWith("GET /api/query/directory-resource?uri="))
        assertTrue(open.complete)
        // Without a verified source the server refuses, so it is not sent.
        model.editSource("")
        assertFalse(open.complete)
        model.editSource("resources.example.test")
        assertFalse(open.complete)
        model.editSource("https://resources.example.test/contact")
        model.editValue(ListingField.PHONE, " ")
        assertFalse(open.complete)
        model.editValue(ListingField.PHONE, "+1-202-555-0199")
        server.answer(decided.getJSONObject("correction")); server.answer(corrections)
        model.ask(); model.confirm(lock)
        assertEquals(wire(requests.getJSONObject("correctionApplied")), wire(server.sent().body))
        assertTrue(model.state.list.recorded)
    }

    @Test fun aProvidersOwnChangesGoTogetherWithoutAnotherSource() {
        openCorrection(2)
        server.answer(listing)
        model.choose(CorrectionChoice.APPLY)
        model.loadListing()
        skip(1)
        server.answer(decided.getJSONObject("correction")); server.answer(without(corrections, 2))
        decide(CorrectionChoice.APPLY)
        assertEquals(wire(requests.getJSONObject("providerAnswerApplied")), wire(server.sent().body))
        // It was the last row, so the list shows the place where it was.
        assertEquals(2, model.state.list.place)
        assertEquals(2, model.state.list.items!!.size)
    }

    @Test fun aListingThatChangedMustBeLoadedAgain() {
        openCorrection(2)
        server.answer(listing)
        model.loadListing()
        refuse("listingChanged")
        decide(CorrectionChoice.APPLY)
        assertEquals("RESOURCE_REVISION_CONFLICT", open.refusal)
        assertNull(open.change.listing)
        assertFalse(open.complete)
        assertEquals(reason, open.reason.trim())
    }

    @Test fun aClaimIsDecidedWithAReason() {
        openClaim()
        server.answer(decided.getJSONObject("claim")); server.answer(claims)
        decide(ClaimChoice.APPROVE)
        val sent = server.sent()
        assertEquals("PUT /api/organizations/resource-claims/decision", sent.line)
        assertEquals(wire(requests.getJSONObject("claimApproved")), wire(sent.body))
        assertTrue(sent.key!!.isNotEmpty())
        assertTrue(model.state.list.recorded)
        for (name in listOf("claimUnverified", "claimTaken", "claimApplicantLeft")) {
            server.answer(claims)
            model.open(model.state.list.items!!.first())
            refuse(name)
            decide(ClaimChoice.APPROVE)
            assertEquals(refusals.getJSONObject(name).getString("code"), open.refusal)
            server.answer(claims)
            model.close()
        }
    }

    @Test fun oneFactIsDecidedAndTheServiceStaysOpen() {
        openFact()
        server.answer(decided.getJSONObject("fact")); server.answer(review())
        decide(FactChoice.ACCEPT)
        val sent = server.sent()
        assertEquals("POST /api/admin/source-refresh/directory-evidence/decisions", sent.line)
        assertEquals(wire(requests.getJSONObject("factAccepted")), wire(sent.body))
        assertEquals("fictional-meals", model.state.service?.id)
        assertEquals(4, model.state.facts.place)
        assertTrue(model.state.facts.recorded)
        // Back in the list of services, at the service that was open.
        server.answer(services)
        model.close()
        assertNull(model.state.service)
        assertEquals(0, model.state.list.place)
        assertFalse(model.state.list.recorded)
    }

    @Test fun aFactThatCannotBeAcceptedIsNotOffered() {
        openFact(FactField.DOCUMENTS)
        assertEquals(listOf(FactChoice.REJECT, FactChoice.FLAG), open.item.choices(me, now))
        decide(FactChoice.ACCEPT)
        assertFalse(open.asking)
        assertEquals(3, server.requests)
        server.answer(evidence)
        model.close()
        server.answer(evidence)
        model.open(model.state.facts.items!!.last())
        assertEquals(listOf(FactChoice.REJECT, FactChoice.RESOLVE), open.item.choices(me, now))
    }

    // ---- What changed meanwhile

    @Test fun anItemChangedSinceItWasListedIsShownAsItIsNow() {
        server.answer(claims)
        model.show(Part.CLAIMS)
        server.answer(copy(claims) { item(0, "claims").put("status", "denied") })
        model.open(model.state.list.items!!.first())
        assertEquals(ReviewNotice.CHANGED, open.notice)
        assertEquals(emptyList<Choice>(), open.item.choices(me, now))
    }

    @Test fun aConflictIsReadAgainAndNeverSentAgain() {
        for ((name, start, choice, changed) in listOf(
            Case("correctionChanged", { openCorrection() }, CorrectionChoice.DENY,
                copy(corrections) { item(0).put("revision", 3).put("explanation", "A newer fictional number.") }),
            Case("claimDecided", { openClaim() }, ClaimChoice.APPROVE, copy(claims) { item(0, "claims").put("status", "denied") }),
            Case("factChanged", { openFact() }, FactChoice.ACCEPT, review { put("reviewerDid", "did:plc:fictionalotherreviewer") }))) {
            start()
            refuse(name); server.answer(changed)
            val before = server.requests
            decide(choice)
            assertEquals(name, before + 2, server.requests)
            assertEquals(name, ReviewNotice.CHANGED, open.notice)
            // The words are kept, but the decision has to be made again.
            assertEquals(reason, open.reason.trim())
            assertNull(open.choice)
            assertFalse(open.complete)
            skip(2)
        }
    }
    private data class Case(val refusal: String, val start: () -> Unit, val choice: Choice, val changed: JSONObject)

    @Test fun anItemThatLeftTheListCannotBeDecided() {
        openCorrection()
        refuse("correctionMissing"); server.answer(without(corrections, 0))
        decide(CorrectionChoice.DENY)
        assertTrue(open.gone)
        assertFalse(open.ready)
        assertEquals("CORRECTION_NOT_FOUND", open.refusal)
    }

    // ---- Lost answers

    @Test fun aLostAnswerIsSentAgainWithTheSameKey() {
        openClaim()
        server.drop()
        decide(ClaimChoice.APPROVE)
        assertEquals(ReviewNotice.UNANSWERED, open.notice)
        val first = server.sent()
        // No other decision can take its place meanwhile.
        model.choose(ClaimChoice.DENY); model.edit("Another fictional reason"); model.ask()
        assertEquals(ClaimChoice.APPROVE, open.choice)
        assertFalse(open.asking)
        server.answer(decided.getJSONObject("claim")); server.answer(claims)
        model.sendAgain(lock)
        val second = server.sent()
        assertEquals(first.key, second.key)
        assertEquals(wire(first.body), wire(second.body))
        assertTrue(model.state.list.recorded)
    }

    /** Corrections and facts are not replayed by key, so the second attempt meets the first one's result. */
    @Test fun aSecondAttemptFindsItsOwnDecision() {
        openFact()
        server.drop()
        decide(FactChoice.ACCEPT)
        refuse("factChanged"); server.answer(review()); server.answer(review())
        model.sendAgain(lock)
        assertNull(model.state.open)
        assertTrue(model.state.facts.recorded)
    }

    @Test fun aSecondAttemptDoesNotClaimSomeoneElsesDecision() {
        openFact()
        server.drop()
        decide(FactChoice.ACCEPT)
        refuse("factChanged"); server.answer(review { put("reviewerDid", "did:plc:fictionalotherreviewer") })
        model.sendAgain(lock)
        assertEquals(ReviewNotice.CHANGED, open.notice)
        assertNull(open.unanswered)
        // A closed correction leaves the list, and nothing says who closed it.
        server.answer(corrections)
        model.show(Part.CORRECTIONS)
        server.answer(corrections)
        model.open(model.state.list.items!!.first())
        server.drop()
        decide(CorrectionChoice.DENY)
        server.answer(without(corrections, 0))
        model.lookAgain()
        assertEquals(ReviewNotice.UNSURE, open.notice)
        assertTrue(open.gone)
    }

    @Test fun afterALostAnswerAnUnchangedItemCanBeDecidedAgain() {
        openFact()
        server.answer(JSONObject(), 500)
        decide(FactChoice.ACCEPT)
        assertEquals(ReviewNotice.UNANSWERED, open.notice)
        server.answer(evidence)
        model.lookAgain()
        assertEquals(ReviewNotice.NOT_YET, open.notice)
        assertEquals(FactChoice.ACCEPT, open.choice)
        // The first one arrived late after all. With other words, the app cannot say that nothing was recorded.
        refuse("factChanged"); server.answer(review())
        decide(FactChoice.ACCEPT, "Another fictional reason")
        assertEquals(ReviewNotice.UNSURE, open.notice)
    }

    @Test fun aPauseIsARefusalAndNotALostAnswer() {
        openCorrection()
        server.refuse("MAINTENANCE_MODE_ACTIVE", 503)
        decide(CorrectionChoice.DENY)
        assertEquals(ReviewNotice.REFUSED, open.notice)
        assertNull(open.unanswered)
    }

    // ---- Unlocking, and what stays in memory

    @Test fun aDecisionNeedsAnUnlockFromTheLastFiveMinutes() {
        openCorrection()
        lock.answer = false
        decide(CorrectionChoice.DENY)
        assertEquals(ReviewNotice.NOT_UNLOCKED, open.notice)
        lock.secure = false
        model.ask(); model.confirm(lock)
        assertEquals(ReviewNotice.NO_SCREEN_LOCK, open.notice)
        assertEquals(2, server.requests)
        lock.secure = true; lock.answer = true
        for (wait in listOf(0L, UNLOCK_WINDOW_MS, 1L)) {
            elapsed += wait
            server.answer(decided.getJSONObject("correction")); server.answer(corrections)
            model.ask(); model.confirm(lock)
            assertNull(model.state.open)
            server.answer(corrections)
            model.open(model.state.list.items!!.first())
            model.choose(CorrectionChoice.DENY); model.edit(reason)
        }
        // Once before, once at the start and once after the five minutes.
        assertEquals(3, lock.asked.size)
    }

    @Test fun leavingForgetsEverythingAndIgnoresLateAnswers() {
        openCorrection()
        lock.answer = null
        decide(CorrectionChoice.DENY)
        model.leave()
        assertEquals(1, lock.dismissed)
        lock.asked.single()(true)
        assertEquals(2, server.requests)
        assertEquals(ReviewState(), model.state)
        held.holding = true
        server.answer(corrections)
        model.start()
        model.leave()
        held.run()
        assertEquals(ReviewState(), model.state)
    }

    @Test fun anAnswerForTheLastListIsNotShownInTheNext() {
        held.holding = true
        server.answer(corrections); server.answer(claims)
        model.start()
        model.show(Part.CLAIMS)
        held.run()
        assertTrue(model.state.list.items!!.all { it is ClaimItem })
    }

    @Test fun aListKeepsItsPageAndItsLoadedRows() {
        server.answer(copy(corrections) { put("hasNextPage", true) })
        model.start()
        server.answer(copy(corrections) { put("page", 2) })
        model.turn(2)
        server.answer(copy(corrections) { put("page", 2) })
        model.open(model.state.list.items!!.first())
        // Everything on the second page is decided, so the first is what remains.
        server.answer(decided.getJSONObject("correction"))
        server.answer(copy(corrections) { put("page", 2).put("items", JSONArray()) }); server.answer(corrections)
        decide(CorrectionChoice.DENY)
        assertEquals(1, model.state.list.page)
        assertEquals(3, model.state.list.items!!.size)

        val first = without(services, 1).put("nextCursor", "fictional-meals")
        val second = without(services, 0)
        server.answer(first)
        model.show(Part.SERVICES)
        server.answer(second)
        model.more()
        assertEquals(2, model.state.list.items!!.size)
        server.answer(evidence)
        model.open(model.state.list.items!!.last())
        server.answer(first); server.answer(second)
        model.close()
        assertEquals(1, model.state.list.place)
        assertEquals(listOf("fictional-meals", "fictional-warmline"), model.state.list.items!!.map { it.id })
    }
}
