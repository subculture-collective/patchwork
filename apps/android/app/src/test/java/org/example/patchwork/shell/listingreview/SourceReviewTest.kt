package org.example.patchwork.shell.listingreview

import java.time.Instant
import kotlinx.coroutines.Dispatchers
import org.example.patchwork.shell.moderation.FakeLock
import org.example.patchwork.shell.moderation.UNLOCK_WINDOW_MS
import org.example.patchwork.shell.moderation.UnlockGate
import org.example.patchwork.shell.profile.ProfileServer
import org.example.patchwork.shell.profile.fixture
import org.example.patchwork.shell.profile.wire
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Changes from public sources, with the answers that the server's contract test is bound to. */
class SourceReviewTest {
    private val me = "did:plc:fictionalreviewer"
    private val now = Instant.parse("2026-12-15T12:00:00Z")
    private val server = ProfileServer()
    private var elapsed = 0L
    private val lock = FakeLock()
    private val api = ListingReviewApi(server.api)
    private val model = ListingReviewViewModel(me, api, server.scope(), Dispatchers.Unconfined, UnlockGate { elapsed }) { now }
    private val pending = fixture("source-review-pending")
    private val resolved = fixture("source-review-resolved")
    private val requests = fixture("source-review-requests")
    private val decided = fixture("source-review-decided")
    private val refusals = fixture("source-review-refusals")
    private val open get() = model.state.open!!
    private val reason = "The fictional page confirms it."

    @After fun stop() = server.stop()

    private fun refuse(name: String) = refusals.getJSONObject(name).let { server.refuse(it.getString("code"), it.getInt("status")) }
    private fun copy(edit: JSONObject.() -> Unit) = JSONObject(pending.toString()).apply(edit)
    private fun JSONObject.item(index: Int): JSONObject = getJSONArray("items").getJSONObject(index)
    private fun without(index: Int) = copy { getJSONArray("items").remove(index) }
    private fun items(source: JSONObject = pending): List<SourceItem> {
        server.answer(source)
        return api.sources(false, 1).items.also { server.sent() }
    }
    private fun openItem(index: Int, list: JSONObject = pending) {
        server.answer(list)
        model.show(Part.SOURCES)
        server.answer(list)
        model.open(model.state.list.items!![index])
        repeat(2) { server.sent() }
    }
    private fun decide(choice: SourceChoice) {
        model.choose(choice)
        if (choice == SourceChoice.DISMISS) model.edit(" $reason ")
        model.ask()
        model.confirm(lock)
    }

    // ---- Reading

    @Test fun aChangeIsReadAsTheServerSendsIt() {
        server.answer(pending)
        model.show(Part.SOURCES)
        assertEquals("GET /api/admin/source-refresh/candidates?status=pending&page=1", server.sent().line)
        val (contact, review, new, missing) = model.state.list.items!!.map { it as SourceItem }
        assertEquals(listOf(SourceKind.CONTACT, SourceKind.REVIEW, SourceKind.NEW, SourceKind.MISSING),
            model.state.list.items!!.map { (it as SourceItem).kind })
        assertEquals("Fictional Community Kitchen", contact.name)
        assertEquals(listOf("phone", "website"), contact.fields)
        assertEquals("202-555-0100" to "202-555-0199", contact.now!!["phone"] to contact.proposed!!["phone"])
        assertEquals("Fictional public directory", contact.sourceName)
        assertEquals("https://resources.example.test/source", contact.sourceUrl)
        assertEquals(listOf("provider-or-reviewed-profile", "non-contact-change", "contact-removed"), review.reasons)
        assertNull(review.proposed!!["phone"])
        assertEquals("Fictional phone help", review.services.single().name)
        assertNull(new.now)
        assertEquals(new.proposed!!.keys, new.fields.toSet())
        // The source says nothing about it any more, not even a name.
        assertEquals("fictional-shelter", missing.name)
        assertEquals("fictional-source", missing.sourceName)
        assertTrue(missing.fields.isEmpty() && missing.sourceUrl == null)
        assertFalse("${model.state}$contact".contains("ictional"))

        server.answer(resolved)
        model.showDecided(true)
        assertEquals("GET /api/admin/source-refresh/candidates?status=resolved&page=1", server.sent().line)
        val (dismissed, superseded) = model.state.list.items!!.map { it as SourceItem }
        assertEquals("The fictional page says otherwise.", dismissed.decisionReason)
        assertEquals(SourceStatus.SUPERSEDED, superseded.status)
        assertEquals(emptyList<Choice>(), dismissed.choices(me, now) + superseded.choices(me, now))
    }

    /** One page at a time, and only when asked. */
    @Test fun theListIsReadPageByPage() {
        server.answer(copy { put("hasNextPage", true) })
        model.show(Part.SOURCES)
        assertEquals(1, server.requests)
        assertTrue(model.state.list.hasNext)
        server.answer(copy { put("page", 2) })
        model.turn(2)
        assertEquals(2, server.requests)
        assertEquals(2 to false, model.state.list.page to model.state.list.hasNext)
        assertEquals(0, model.state.list.place)
        // Decisions emptied this page meanwhile.
        server.answer(copy { put("page", 2).put("items", JSONArray()) }); server.answer(pending)
        model.refresh()
        assertEquals(1, model.state.list.page)
        assertEquals(4, model.state.list.items!!.size)
    }

    /** Thousands can wait, so finding one again must not read all pages before it. */
    @Test fun anItemIsLookedForOnlyWhereItCanBe() {
        val all = items()
        val seen = all[1]
        // Nothing came before it on page 9 but itself, so it moved to page 8.
        server.answer(copy { getJSONArray("items").apply { remove(1); remove(0) } }); server.answer(without(2))
        assertEquals(seen.id, api.source(seen, false, 9)?.id)
        assertTrue(server.sent().line.endsWith("page=9") && server.sent().line.endsWith("page=8"))
        // The page starts before where it would be, so it is gone.
        server.answer(without(1))
        assertNull(api.source(seen, false, 9))
        assertEquals(4, server.requests)
        // What is decided moves the other way.
        server.answer(copy { put("hasNextPage", true); getJSONArray("items").apply { remove(3); remove(2); remove(1) } })
        server.answer(pending)
        assertEquals(seen.id, api.source(seen, true, 1)?.id)
    }

    // ---- What can be decided

    @Test fun onlyAPlainContactChangeCanBeApplied() {
        val both = listOf(SourceChoice.APPLY, SourceChoice.DISMISS)
        assertEquals(listOf(both, both - SourceChoice.APPLY, both - SourceChoice.APPLY, both - SourceChoice.APPLY), items().map { it.choices(me, now) })
        fun contact(edit: JSONObject.() -> Unit) = items(copy { item(0).edit() }).first()
        fun refused(edit: JSONObject.() -> Unit) = assertEquals(listOf(SourceChoice.DISMISS), contact(edit).choices(me, now))
        refused { getJSONArray("reasons").put("a-new-reason") }
        refused { getJSONArray("changedFields").put("fax") }
        // The answer changes more than it names.
        refused { getJSONObject("after").put("fax", "202-555-0111") }
        refused { getJSONObject("after").put("phone", JSONObject().put("main", "202-555-0111")) }
        refused { getJSONObject("after").remove("phone") }
        refused { getJSONObject("before").put("phone", JSONArray().put("202-555-0111")) }
        refused { put("before", JSONObject.NULL) }
        refused { put("disposition", "review") }
        // A number where there was none is something the app can show.
        assertEquals(listOf("phone", "website"), contact { getJSONObject("before").remove("phone") }.contact.sorted())
    }

    @Test fun whatThisAppDoesNotKnowStaysAsItCame() {
        val item = items(copy {
            item(1).put("disposition", "a-new-kind").getJSONObject("after").put("fax", "202-555-0111")
            item(1).getJSONArray("reasons").put("a-new-reason")
        })[1]
        assertEquals(SourceKind.UNKNOWN to "a-new-kind", item.kind to item.kindSent)
        assertTrue("fax" in item.fields && "a-new-reason" in item.reasons)
        assertEquals(emptyList<Choice>(), item.choices(me, now))
        assertEquals(emptyList<Choice>(), items(copy { item(0).put("status", "paused") }).first().choices(me, now))
    }

    // ---- Deciding

    @Test fun applyingSendsOneChangeAndReturnsToTheList() {
        openItem(0)
        model.choose(SourceChoice.APPLY)
        model.ask()
        // Nothing goes out before the person confirms it.
        assertEquals(2, server.requests)
        server.answer(decided.getJSONObject("applied")); server.answer(without(0))
        model.confirm(lock)
        val sent = server.sent()
        assertEquals("POST /api/admin/source-refresh/candidates/apply-contact", sent.line)
        assertEquals(wire(requests.getJSONObject("applied")), wire(sent.body))
        // The next change is not opened by itself.
        assertNull(model.state.open)
        assertTrue(model.state.list.recorded)
        assertEquals(3, model.state.list.items!!.size)
        assertEquals(4, server.requests)
        assertEquals(1, lock.asked.size)
    }

    @Test fun dismissingNeedsAReasonAndTheVersionThatWasSeen() {
        openItem(1)
        model.choose(SourceChoice.DISMISS)
        for (words in listOf("", "Too short", " ".repeat(20), "x".repeat(2001))) {
            model.edit(words); model.ask()
            assertFalse(open.asking)
        }
        server.answer(decided.getJSONObject("dismissed")); server.answer(without(1))
        decide(SourceChoice.DISMISS)
        val sent = server.sent()
        assertEquals("POST /api/admin/source-refresh/candidates/dismiss", sent.line)
        assertEquals(wire(requests.getJSONObject("dismissed")), wire(sent.body))
        assertTrue(model.state.list.recorded)
        assertEquals(1, model.state.list.place)
    }

    @Test fun thePhoneIsUnlockedAgainAfterFiveMinutes() {
        for ((wait, asked) in listOf(0L to 1, UNLOCK_WINDOW_MS to 1, 1L to 2)) {
            elapsed += wait
            openItem(0)
            server.answer(decided.getJSONObject("applied")); server.answer(without(0))
            decide(SourceChoice.APPLY)
            repeat(2) { server.sent() }
            assertEquals(asked, lock.asked.size)
        }
    }

    /** The server compares the listing and the source once more. The change then stays in the list. */
    @Test fun anOutdatedChangeIsRefusedWithItsReason() {
        for (name in listOf("listingMissing", "scope", "evidence", "ownership", "listingChanged", "profileChanged", "correctionWaiting",
            "contactChanged")) {
            openItem(0)
            model.edit(reason)
            refuse(name); server.answer(pending)
            decide(SourceChoice.APPLY)
            assertEquals(name, ReviewNotice.REFUSED, open.notice)
            assertEquals(refusals.getJSONObject(name).getString("code"), open.refusal)
            assertNull(open.choice)
            assertEquals(reason, open.reason)
            assertFalse(open.gone || open.loading || model.state.list.recorded)
            repeat(2) { server.sent() }
        }
    }

    @Test fun someoneElsesDecisionIsNotTakenForMine() {
        for ((name, choice) in listOf("notApplicable" to SourceChoice.APPLY, "changed" to SourceChoice.DISMISS)) {
            openItem(0)
            refuse(name); server.answer(without(0))
            model.edit(reason)
            decide(choice)
            assertEquals(ReviewNotice.CHANGED, open.notice)
            assertTrue(open.gone)
            assertNull(open.choice)
            assertEquals(reason, open.reason.trim())
            repeat(2) { server.sent() }
        }
    }

    @Test fun aLostAnswerIsNeverCalledASuccess() {
        openItem(0)
        server.drop()
        decide(SourceChoice.APPLY)
        assertEquals(ReviewNotice.UNANSWERED, open.notice)
        // It still waits, so nothing was recorded so far.
        server.answer(pending)
        model.lookAgain()
        assertEquals(ReviewNotice.NOT_YET, open.notice)
        // The first attempt arrived after all, or someone else decided it. The server does not say which.
        refuse("notApplicable"); server.answer(without(0))
        model.ask(); model.confirm(lock)
        assertEquals(ReviewNotice.UNSURE, open.notice)
        assertTrue(open.gone)
        assertFalse(model.state.list.recorded)
    }

    @Test fun anAnswerThatDoesNotConfirmIsNotASuccess() {
        openItem(0)
        server.answer(JSONObject().put("applied", false))
        decide(SourceChoice.APPLY)
        assertEquals(ReviewNotice.UNANSWERED, open.notice)
    }

    @Test fun aReviewerFromTheOrganizationIsRefusedAndAnyoneElseSeesNothing() {
        openItem(0)
        refuse("independent")
        decide(SourceChoice.APPLY)
        assertEquals("INDEPENDENT_REVIEW_REQUIRED", open.refusal)
        refuse("notReviewer")
        model.lookAgain()
        assertEquals(ReviewState(denied = true), model.state)
    }

    /** The facts have their own screen. Closing it leads back to this list, not to the list of services. */
    @Test fun theServicesOfAListingOpenInTheirOwnScreen() {
        openItem(1)
        val service = (open.item as SourceItem).services.single()
        server.answer(fixture("listing-review-evidence"))
        model.inspect(service)
        assertEquals(service.id, server.sent().body!!.getString("subjectId"))
        assertNull(model.state.open)
        assertEquals(6, model.state.facts.items!!.size)
        server.answer(pending)
        model.close()
        assertTrue(server.sent().line.contains("/candidates?status=pending"))
        assertEquals(Part.SOURCES to 1, model.state.part to model.state.list.place)
    }
}
