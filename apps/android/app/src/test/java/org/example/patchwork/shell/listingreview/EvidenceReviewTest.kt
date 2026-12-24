package org.example.patchwork.shell.listingreview

import java.time.Instant
import kotlinx.coroutines.Dispatchers
import org.example.patchwork.shell.R
import org.example.patchwork.shell.attachments.FileStatus
import org.example.patchwork.shell.moderation.FakeLock
import org.example.patchwork.shell.moderation.UNLOCK_WINDOW_MS
import org.example.patchwork.shell.moderation.UnlockGate
import org.example.patchwork.shell.profile.ProfileServer
import org.example.patchwork.shell.profile.fixture
import org.example.patchwork.shell.profile.wire
import org.example.patchwork.shell.verification.Subject
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Verification, private files and exact addresses, with the answers that the server's contract test is bound to. */
class EvidenceReviewTest {
    private val me = "did:plc:fictionalreviewer"
    private val now = Instant.parse("2026-12-15T12:00:00Z")
    private val server = ProfileServer()
    private var elapsed = 0L
    private val lock = FakeLock()
    private val model = ListingReviewViewModel(me, ListingReviewApi(server.api), server.scope(), Dispatchers.Unconfined,
        UnlockGate { elapsed }, Part.APPLICATIONS) { now }
    private val queue = fixture("evidence-review-queue")
    private val addresses = fixture("evidence-review-addresses")
    private val requests = fixture("evidence-review-requests")
    private val decided = fixture("evidence-review-decided")
    private val refusals = fixture("evidence-review-refusals")
    private val open get() = model.state.open!!
    private val reason = "The fictional evidence is complete."

    @After fun stop() = server.stop()

    private fun refuse(name: String) = refusals.getJSONObject(name).let { server.refuse(it.getString("code"), it.getInt("status")) }
    private fun copy(source: JSONObject, edit: JSONObject.() -> Unit) = JSONObject(source.toString()).apply(edit)
    private fun JSONObject.row(list: String, index: Int): JSONObject = getJSONArray(list).getJSONObject(index)
    private fun skip(count: Int) = repeat(count) { server.sent() }
    /** An answer to a decision about a case in the state [status]. */
    private fun answered(name: String, body: String, status: String) = copy(decided.getJSONObject(name)) { getJSONObject(body).put("status", status) }

    private fun openCase(part: Part, index: Int, source: JSONObject) {
        server.answer(source)
        model.show(part)
        server.answer(source)
        model.open(model.state.list.items!![index])
        skip(2)
    }
    private fun openApplication(index: Int = 1, source: JSONObject = queue) = openCase(Part.APPLICATIONS, index, source)
    private fun openAddress(index: Int = 0, source: JSONObject = addresses) = openCase(Part.ADDRESSES, index, source)
    private fun openFile(index: Int = 0) {
        val file = (open.item as ApplicationItem).evidence[index].file!!
        server.answer(queue)
        model.review(file)
        skip(1)
    }
    private fun decide(choice: Choice, words: String = " $reason ") {
        model.choose(choice)
        model.edit(words)
        model.ask()
        model.confirm(lock)
    }

    // ---- Reading

    @Test fun applicationsAndAppealsAreReadAsTheServerSendsThem() {
        server.answer(queue)
        model.start()
        assertEquals("GET /api/verification/review", server.sent().line)
        val (organization, listing, own) = model.state.list.items!!.map { it as ApplicationItem }
        assertEquals(listOf(Subject.ORGANIZATION, Subject.RESOURCE, Subject.VOLUNTEER), listOf(organization, listing, own).map { it.subject })
        assertEquals(listOf(ApplicationStatus.APPROVED, ApplicationStatus.PENDING, ApplicationStatus.PENDING),
            listOf(organization, listing, own).map { it.status })
        assertEquals("2027-12-01T12:00:00.000Z", organization.expiresAt)
        val (letter, card) = listing.evidence
        assertEquals(EvidenceKind.AUTHORIZATION, letter.kind)
        assertEquals(listOf("Fictional authorization letter", "Fictional Tool Library", "2026-11-15", "Fictional note for the reviewer."),
            listOf(letter.label, letter.issuer, letter.issuedOn, letter.notes))
        assertEquals(FileStatus.READY to FileStatus.QUARANTINED, letter.file!!.status to card.file!!.status)
        assertNull(organization.evidence.single().file)

        server.answer(queue)
        model.show(Part.APPEALS)
        val appeal = model.state.list.items!!.single() as AppealItem
        assertEquals("The fictional record is now complete.", appeal.reason)
        assertFalse("${model.state}$listing$appeal$letter${letter.file}".contains("ictional"))
    }

    @Test fun anExactAddressIsOnlyInTheOpenRequest() {
        server.answer(addresses)
        model.show(Part.ADDRESSES)
        assertEquals("GET /api/verification/exact-address/review", server.sent().line)
        assertTrue(model.state.list.items!!.all { (it as AddressItem).address == null })
        server.answer(addresses)
        model.open(model.state.list.items!!.first())
        assertEquals(ExactAddress("6 Fictional Way", 41.5, -87.5), (open.item as AddressItem).address)
        assertFalse("${model.state}$open${open.item}${(open.item as AddressItem).address}".contains("Fictional"))
        // Someone else decided it, so it is no longer an open request.
        server.answer(copy(addresses) { getJSONArray("requests").remove(0) })
        model.lookAgain()
        assertTrue(open.gone)
        assertNull((open.item as AddressItem).address)
        server.answer(addresses)
        model.close()
        assertTrue(model.state.open == null && model.state.list.items!!.all { (it as AddressItem).address == null })
    }

    /** What a new server sends must not look like something this app knows, and must not be decided here. */
    @Test fun unknownStatesOfferNoDecision() {
        openApplication(source = copy(queue) {
            row("applications", 1).put("status", "waiting-for-a-second-review")
            row("evidence", 1).put("kind", "fictional-new-kind").getJSONObject("attachment").put("status", "fictional-new-state")
            row("evidence", 2).getJSONObject("attachment").put("status", JSONObject.NULL)
        })
        val item = open.item as ApplicationItem
        assertEquals(ApplicationStatus.UNKNOWN, item.status)
        assertEquals(EvidenceKind.UNKNOWN, item.evidence[0].kind)
        assertEquals(emptyList<Choice>(), item.choices(me, now) + item.evidence.flatMap { it.file!!.choices(me, now) })
        openApplication(source = copy(queue) { row("applications", 1).put("subjectType", "fictional-kind") })
        assertEquals(emptyList<Choice>(), open.item.choices(me, now))
        openAddress(source = copy(addresses) { row("requests", 0).put("status", "fictional-state") })
        assertEquals(emptyList<Choice>(), open.item.choices(me, now))
        openCase(Part.APPEALS, 0, copy(queue) { row("appeals", 0).put("status", "fictional-state") })
        assertEquals(emptyList<Choice>(), open.item.choices(me, now))
    }

    // ---- What can be decided

    @Test fun eachStateHasItsDecisions() {
        server.answer(queue)
        model.start()
        val (organization, listing, own) = model.state.list.items!!.map { it as ApplicationItem }
        assertEquals(listOf(ApplicationChoice.RENEW, ApplicationChoice.REVOKE), organization.choices(me, now))
        assertEquals(listOf(ApplicationChoice.APPROVE, ApplicationChoice.DENY), listing.choices(me, now))
        // Another reviewer can decide what this one asked for.
        assertEquals(emptyList<Choice>(), own.choices(me, now))
        assertEquals(2, own.choices("did:plc:fictionalmoderator", now).size)
        val file = listing.evidence.first().file!!
        fun choices(sent: String) = file.copy(sent = sent).choices(me, now)
        assertEquals(FileChoice.entries, choices("clean"))
        assertEquals(listOf(FileChoice.RESCAN, FileChoice.DELETE), choices("quarantined"))
        for (waiting in listOf("uploaded", "scanning", "retry")) assertEquals(listOf(FileChoice.QUARANTINE, FileChoice.DELETE), choices(waiting))
        assertEquals(emptyList<Choice>(), choices("deletion-pending"))
        server.answer(addresses)
        model.show(Part.ADDRESSES)
        val (plain, confidential) = model.state.list.items!!
        assertEquals(AddressChoice.entries, plain.choices(me, now))
        assertEquals(listOf(AddressChoice.REJECT), confidential.choices(me, now))
        assertEquals(emptyList<Choice>(), confidential.choices("did:plc:fictionalsteward", now))
    }

    /** Taking an approval away says what goes with it, and nobody is told the same for all three. */
    @Test fun revokingSaysWhatIsLost() {
        server.answer(queue)
        model.start()
        assertEquals(listOf(R.string.evidence_revoke_organization, R.string.evidence_revoke_listing, R.string.evidence_revoke_volunteer),
            model.state.list.items!!.map { evidenceEffect(ApplicationChoice.REVOKE, it) })
    }

    @Test fun requestsAreWhatTheServerAccepts() {
        val application = ApplicationItem("00000000-0000-4000-8000-000000000001", "did:plc:fictionalmember", Subject.VOLUNTEER, "",
            ApplicationStatus.PENDING, "", null, "2026-12-01T12:00:00.000Z", emptyList())
        val appeal = AppealItem(application.id, "", application.applicant, "", AppealStatus.PENDING, "")
        val address = AddressItem(application.id, application.applicant, "", false, AddressStatus.PENDING, "", application.version, null)
        val file = FileItem("00000006-1111-4111-8111-111111111111", application.id, application.applicant, "", "clean")
        val held = file.copy(sent = "quarantined")
        val sent = listOf(Triple("approve", application, ApplicationChoice.APPROVE), Triple("deny", application, ApplicationChoice.DENY),
            Triple("renew", application, ApplicationChoice.RENEW), Triple("revoke", application, ApplicationChoice.REVOKE),
            Triple("uphold", appeal, AppealChoice.UPHOLD), Triple("denyAppeal", appeal, AppealChoice.DENY),
            Triple("approveAddress", address, AddressChoice.APPROVE), Triple("rejectAddress", address, AddressChoice.REJECT),
            Triple("quarantineFile", file, FileChoice.QUARANTINE), Triple("rescanFile", held, FileChoice.RESCAN),
            Triple("deleteFile", file, FileChoice.DELETE))
        assertEquals(requests.keys().asSequence().toSet(), sent.map { it.first }.toSet())
        for ((name, item, choice) in sent) {
            val body = requests.getJSONObject(name)
            val words = body.optString("reason").ifEmpty { body.getString("resolutionNote") }
            assertEquals(name, wire(body), wire(Decision(item, choice, " $words ").body))
        }
        assertEquals(listOf("/verification/decisions", "/verification/appeal-decisions", "/verification/exact-address/decisions", "/attachments/review"),
            listOf(Decision(application, ApplicationChoice.DENY, reason), Decision(appeal, AppealChoice.DENY, reason),
                Decision(address, AddressChoice.REJECT, reason), Decision(file, FileChoice.DELETE, reason)).map { it.path.second })
    }

    // ---- Deciding

    @Test fun aRecordedDecisionLeadsBackToTheListAndNoFurther() {
        openApplication()
        model.choose(ApplicationChoice.APPROVE)
        model.ask()
        assertFalse("a reason is needed", open.asking)
        server.answer(decided.getJSONObject("application")); server.answer(queue)
        decide(ApplicationChoice.APPROVE, "k")
        assertEquals("POST /api/verification/decisions", server.sent().line)
        assertTrue(model.state.open == null && model.state.list.recorded)
        assertEquals(1, model.state.list.place)
        skip(1)

        openCase(Part.APPEALS, 0, queue)
        server.answer(decided.getJSONObject("appeal")); server.answer(queue)
        decide(AppealChoice.UPHOLD)
        assertTrue(model.state.open == null && model.state.list.recorded)
        skip(2)

        openAddress(1)
        server.answer(answered("address", "request", "rejected")); server.answer(addresses)
        decide(AddressChoice.REJECT)
        assertTrue(model.state.open == null && model.state.list.recorded)
        assertEquals("one unlock lasts for five minutes", 1, lock.asked.size)

        skip(2)
        elapsed = UNLOCK_WINDOW_MS + 1
        openApplication(0)
        lock.answer = false
        decide(ApplicationChoice.REVOKE)
        assertEquals(ReviewNotice.NOT_UNLOCKED, open.notice)
        assertEquals(2, lock.asked.size)
        lock.secure = false
        model.ask(); model.confirm(lock)
        assertEquals(ReviewNotice.NO_SCREEN_LOCK, open.notice)
    }

    @Test fun nothingIsRecordedAboutACaseThatChanged() {
        for (name in listOf("applicationChanged", "decisionConflict", "renewalConflict")) {
            openApplication()
            refuse(name)
            server.answer(copy(queue) { row("applications", 1).put("status", "under-review").put("updatedAt", "2026-12-02T12:00:00.000Z") })
            decide(ApplicationChoice.APPROVE)
            assertEquals(name, ReviewNotice.CHANGED, open.notice)
            assertEquals(ApplicationStatus.UNDER_REVIEW, (open.item as ApplicationItem).status)
            assertTrue(open.choice == null && open.reason == " $reason " && !open.asking)
            skip(2)
        }
        openAddress()
        refuse("addressChanged")
        server.answer(copy(addresses) { row("requests", 0).put("confidentialFacility", true).put("updatedAt", "2026-12-02T12:00:00.000Z") })
        decide(AddressChoice.APPROVE)
        assertEquals(ReviewNotice.CHANGED, open.notice)
        assertEquals(listOf(AddressChoice.REJECT), open.item.choices(me, now))
        skip(2)
        // Another reviewer answered the appeal first.
        openCase(Part.APPEALS, 0, queue)
        refuse("appealNotFound"); server.answer(copy(queue) { getJSONArray("appeals").remove(0) })
        decide(AppealChoice.DENY)
        assertEquals(ReviewNotice.REFUSED, open.notice)
        assertTrue(open.gone)
    }

    @Test fun aRefusalSaysWhyAndLosesNothing() {
        openAddress()
        refuse("confidential")
        decide(AddressChoice.APPROVE)
        assertEquals(ReviewNotice.REFUSED to "CONFIDENTIAL_EXACT_ADDRESS_FORBIDDEN", open.notice to open.refusal)
        // No route here asks for another reviewer today. If one does, this person stays a reviewer.
        server.refuse("INDEPENDENT_REVIEW_REQUIRED", 403)
        model.ask(); model.confirm(lock)
        assertEquals(ReviewNotice.REFUSED to "INDEPENDENT_REVIEW_REQUIRED", open.notice to open.refusal)
        assertEquals(" $reason ", open.reason)
        refuse("notAReviewer")
        model.ask(); model.confirm(lock)
        assertEquals(ReviewState(denied = true, part = Part.APPLICATIONS), model.state)
    }

    /** The server answers 200 here, but the address is not public. */
    @Test fun anAddressThatIsSetAsideIsNotCalledApproved() {
        openAddress()
        server.answer(decided.getJSONObject("addressHeld"))
        server.answer(copy(addresses) { row("requests", 0).put("status", "quarantined").put("updatedAt", "2026-12-02T12:00:00.000Z") })
        decide(AddressChoice.APPROVE)
        assertEquals(ReviewNotice.HELD, open.notice)
        assertEquals(AddressStatus.QUARANTINED, (open.item as AddressItem).status)
        assertTrue(open.choice == null && open.unanswered == null && !model.state.list.recorded)
    }

    @Test fun aLostAnswerIsSettledWithTheSameKey() {
        openApplication()
        server.drop()
        decide(ApplicationChoice.APPROVE)
        assertEquals(ReviewNotice.UNANSWERED, open.notice)
        val first = server.sent()
        server.answer(decided.getJSONObject("application")); server.answer(queue)
        model.sendAgain(lock)
        val second = server.sent()
        assertEquals(first.key to wire(first.body), second.key to wire(second.body))
        assertTrue(model.state.open == null && model.state.list.recorded)
        skip(1)
        // Read again instead: it left the list, and the server does not say whose decision that was.
        openApplication()
        server.answer(JSONObject().put("application", JSONObject().put("status", "fictional-state")))
        decide(ApplicationChoice.DENY)
        assertEquals("an answer this app cannot read is no answer", ReviewNotice.UNANSWERED, open.notice)
        server.answer(copy(queue) { getJSONArray("applications").remove(1) })
        model.lookAgain()
        assertEquals(ReviewNotice.UNSURE, open.notice)
        assertTrue(open.gone)
    }

    // ---- Files

    @Test fun aFileIsReviewedOnTopOfItsApplication() {
        openApplication()
        model.choose(ApplicationChoice.APPROVE)
        model.edit("Half a fictional reason")
        openFile()
        assertEquals("Fictional authorization letter", (open.item as FileItem).label)
        assertTrue(open.reason.isEmpty())
        val quarantined = copy(queue) { row("evidence", 1).getJSONObject("attachment").put("status", "quarantined") }
        server.answer(decided.getJSONObject("files").getJSONObject("quarantine")); server.answer(quarantined)
        decide(FileChoice.QUARANTINE)
        val sent = server.sent()
        assertEquals("POST /api/attachments/review", sent.line)
        assertEquals("clean", sent.body!!.getString("expectedStatus"))
        // Back at the application, as it is now and with what was typed.
        assertTrue(open.recorded && model.state.under == null)
        assertEquals("Half a fictional reason" to ApplicationChoice.APPROVE, open.reason to open.choice)
        assertEquals(FileStatus.QUARANTINED, (open.item as ApplicationItem).evidence.first().file!!.status)
        assertFalse(model.state.list.recorded)
        model.ask()
        assertFalse(open.recorded)
        model.cancel()
        // Closing the file without a decision leads back as well, and only then to the list.
        server.answer(quarantined)
        model.review((open.item as ApplicationItem).evidence.first().file!!)
        server.answer(quarantined); model.close()
        assertTrue(open.item is ApplicationItem && !open.recorded)
        server.answer(quarantined); model.close()
        assertNull(model.state.open)
    }

    @Test fun aFileThatChangedMeanwhileIsNotDecided() {
        openApplication()
        openFile()
        refuse("fileChanged"); server.answer(copy(queue) { row("evidence", 1).getJSONObject("attachment").put("status", "retry") })
        decide(FileChoice.DELETE)
        assertEquals(ReviewNotice.CHANGED, open.notice)
        assertEquals(FileStatus.RETRY, (open.item as FileItem).status)
        skip(2)
        // The server does not replay this route. After a lost answer, its refusal says only that something happened.
        server.drop()
        decide(FileChoice.DELETE)
        assertEquals(ReviewNotice.UNANSWERED, open.notice)
        refuse("fileNotFound")
        model.sendAgain(lock)
        assertEquals(ReviewNotice.UNANSWERED, open.notice)
        server.answer(copy(queue) { row("evidence", 1).put("attachment", JSONObject.NULL) })
        model.lookAgain()
        assertEquals(ReviewNotice.UNSURE, open.notice)
        assertTrue(open.gone)
    }

    @Test fun leavingKeepsNothing() {
        openApplication()
        openFile()
        model.leave()
        assertEquals(ReviewState(part = Part.APPLICATIONS), model.state)
    }
}
