package org.example.patchwork.shell.admintools

import kotlinx.coroutines.Dispatchers
import org.example.patchwork.shell.moderation.FakeLock
import org.example.patchwork.shell.moderation.UNLOCK_WINDOW_MS
import org.example.patchwork.shell.moderation.UnlockGate
import org.example.patchwork.shell.profile.ProfileServer
import org.example.patchwork.shell.profile.fixture
import org.example.patchwork.shell.profile.wire
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Invitations, provider links and donations, with the answers that the server's contract test is bound to. */
class AdminToolsTest {
    private val server = ProfileServer()
    private var elapsed = 0L
    private val lock = FakeLock()
    private val api = AdminToolsApi(server.api, "https://patchwork.example")
    private val requests = fixture("admin-tools-requests")
    private val decided = fixture("admin-tools-decided")
    private val refusals = fixture("admin-tools-refusals")
    private val invitations = fixture("admin-tools-invitations")
    private val links = fixture("admin-tools-provider-links")
    private val recipients = fixture("admin-tools-payment-recipients")
    private val listing = requests.getJSONObject("createLink").getString("resourceUri")
    private val suspension = requests.getJSONObject("suspend").getString("reason")

    @After fun stop() = server.stop()

    private fun tool(list: AdminToolsApi.() -> List<AdminItem>) =
        AdminToolViewModel(api, server.scope(), Dispatchers.Unconfined, UnlockGate { elapsed }, list)
    private fun invites(first: JSONObject = invitations) = tool { invitations() }.also { server.answer(first); it.start(); server.sent() }
    private fun donations() = tool { recipients() }.also { server.answer(recipients); it.start(); server.sent() }
    private fun refuse(name: String) = refusals.getJSONObject(name).let { server.refuse(it.getString("code"), it.getInt("status")) }
    private fun AdminToolViewModel.go(act: Act) { ask(act); confirm(lock) }
    private fun without(source: JSONObject, list: String, index: Int) =
        JSONObject(source.toString()).apply { getJSONArray(list).remove(index) }
    private fun recipientsWith(index: Int, edit: JSONObject.() -> Unit) =
        JSONObject(recipients.toString()).apply { getJSONArray("recipients").getJSONObject(index).edit() }
    /** Opens the decision about the recipient at [index], which reads the list again. */
    private fun AdminToolViewModel.decide(index: Int, reason: String) {
        server.answer(recipients)
        choose(state.items!![index] as Recipient)
        server.sent()
        edit { copy(reason = " $reason ") }
        ask(state.form.decision!!)
    }

    // ---- On the wire

    @Test fun everyRequestIsTheOneTheServerWasTestedWith() {
        val invitation = "00000000-0000-4000-8000-000000000001"
        fun sent(line: String, request: String) = server.sent().let {
            assertEquals("POST /api$line", it.line)
            assertEquals(wire(requests.getJSONObject(request)), wire(it.body))
        }
        server.answer(fixture("admin-tools-invitation-created"), 201)
        assertEquals(fixture("admin-tools-invitation-created").getString("url"), api.perform(CreateInvitation(24))!!.url)
        sent("/admin/signup-invitations", "createInvitation")
        server.answer(decided.getJSONObject("invitationRevoked"))
        assertNull(api.perform(Revoke(Invitation(invitation, "", 0, InvitationStatus.ACTIVE))))
        sent("/admin/signup-invitations/revoke", "revokeInvitation")

        server.answer(fixture("admin-tools-provider-link-created"))
        val made = api.perform(CreateLink(listing, "office@pantry.example", "https://pantry.example/contact"))!!
        assertEquals("https://patchwork.example/confirm-listing#token=" + "0".repeat(64), made.url)
        assertEquals("Secret(redacted)", made.toString())
        sent("/resource-corrections/links", "createLink")
        server.answer(decided.getJSONObject("linkRevoked"))
        api.perform(Revoke(ProviderLink(invitation, "", "", "", "", LinkStatus.WAITING)))
        sent("/resource-corrections/links/revoke", "revokeLink")

        server.answer(recipients)
        val (pantry, kitchen) = api.recipients()
        assertEquals("GET /api/moderation/payment-recipients", server.sent().line)
        server.answer(decided.getJSONObject("suspended"))
        api.perform(Suspend(kitchen, suspension))
        sent("/moderation/payment-recipients/suspend", "suspend")
        server.answer(decided.getJSONObject("restored"))
        api.perform(Restore(pantry, requests.getJSONObject("restore").getString("reason")))
        sent("/moderation/payment-recipients/restore", "restore")
    }

    @Test fun listsAreReadAsTheServerSendsThem() {
        server.answer(invitations)
        val read = api.invitations()
        assertEquals(listOf(InvitationStatus.ACTIVE, InvitationStatus.ACTIVE, InvitationStatus.REVOKED, InvitationStatus.EXPIRED), read.map { it.status })
        assertEquals(listOf(0, 2, 1, 0), read.map { it.signups })
        server.sent()
        server.answer(links)
        val made = api.links(listing)
        assertTrue(server.sent().line.startsWith("GET /api/resource-corrections/links?resourceUri=at"))
        assertEquals(LinkStatus.entries - LinkStatus.UNKNOWN, made.map { it.status }.sortedBy { it.ordinal })
        assertEquals(listOf(LinkStatus.WAITING, LinkStatus.CONFIRMED), made.filter { it.open }.map { it.status })
        server.answer(recipientsWith(1) { put("status", "from-a-newer-server") })
        val (pantry, newer) = api.recipients()
        assertEquals("A fictional report needs review." to 1, pantry.reason to pantry.monthlyGifts)
        assertEquals(DonationStatus.UNKNOWN, newer.status)
        assertNull(AdminForm(target = newer, reason = "x").decision)
    }

    // ---- Making something that is shown once

    @Test fun aNewAddressIsKeptOnlyWhileItWorksAndTheScreenIsOpen() {
        val model = invites(without(invitations, "invitations", 0))
        model.ask(CreateInvitation(24))
        // Nothing leaves before it is confirmed.
        assertEquals(1, server.requests)
        server.answer(fixture("admin-tools-invitation-created"), 201); server.answer(invitations)
        model.confirm(lock)
        assertEquals(AdminNotice.DONE, model.state.notice)
        assertNotNull(model.state.secret)
        assertFalse(model.state.toString().contains("fictional"))
        assertEquals(1, lock.asked.size)
        repeat(2) { server.sent() }

        // Taking it back makes the address worthless. The last unlock still counts.
        elapsed = UNLOCK_WINDOW_MS
        server.answer(decided.getJSONObject("invitationRevoked"))
        server.answer(JSONObject(invitations.toString()).apply { getJSONArray("invitations").getJSONObject(0).put("status", "revoked") })
        model.go(Revoke(model.state.items!![0]))
        assertNull(model.state.secret)
        assertEquals(1, lock.asked.size)

        elapsed++
        server.answer(fixture("admin-tools-invitation-created"), 201); server.answer(invitations)
        model.go(CreateInvitation(1))
        assertEquals(2, lock.asked.size)
        assertNotNull(model.state.secret)
        model.leave()
        assertEquals(AdminState(), model.state)
    }

    @Test fun aLostAnswerToACreateIsNeverRepeatedOrGuessed() {
        val before = without(invitations, "invitations", 0)
        val model = invites(before)
        // The list cannot be read either.
        server.drop(); server.drop()
        model.go(CreateInvitation(24))
        assertEquals(AdminNotice.UNANSWERED, model.state.notice)
        assertEquals("OFFLINE", model.state.failure)
        repeat(2) { server.sent() }
        model.ask(CreateInvitation(24))
        assertNull(model.state.asking)

        server.answer(invitations)
        model.refresh()
        assertEquals("GET /api/admin/signup-invitations", server.sent().line)
        assertEquals(AdminNotice.MAYBE_MADE, model.state.notice)
        assertEquals(setOf("00000000-0000-4000-8000-000000000001"), model.state.fresh)
        assertNull(model.state.secret)
        assertTrue(model.state.ready)
    }

    /** The server made it, but this app cannot read the address. */
    @Test fun anUnreadableAnswerCountsAsLost() {
        val model = invites()
        server.answer(fixture("admin-tools-invitation-created"), 201); server.answer(invitations)
        model.go(CreateInvitation(24))
        assertNotNull(model.state.secret)
        server.answer(JSONObject(), 201); server.answer(invitations)
        model.go(CreateInvitation(24))
        assertEquals(AdminNotice.MAYBE_MADE, model.state.notice)
        // The earlier address must not look like the lost one.
        assertNull(model.state.secret)
        assertEquals(emptySet<String>(), model.state.fresh)
    }

    @Test fun aLostRevocationIsSettledByTheList() {
        val model = invites()
        val revoked = JSONObject(invitations.toString()).apply { getJSONArray("invitations").getJSONObject(0).put("status", "revoked") }
        for ((list, notice) in listOf(invitations to AdminNotice.NOT_YET, without(invitations, "invitations", 0) to AdminNotice.UNSURE)) {
            server.drop(); server.answer(list)
            model.go(Revoke(model.state.items!![0]))
            assertEquals(notice, model.state.notice)
        }
        server.answer(invitations); model.refresh()
        server.drop(); server.answer(revoked)
        model.go(Revoke(model.state.items!![0]))
        assertEquals(AdminNotice.DONE, model.state.notice)
    }

    @Test fun aRefusedLinkKeepsWhatWasTyped() {
        val model = tool { links(listing) }
        server.answer(links); model.start()
        model.edit { copy(recipient = "ab", page = "pantry.example") }
        assertFalse(model.state.form.recipientValid || model.state.form.pageValid)
        model.edit { copy(recipient = "office@pantry.example", page = "https://pantry.example/contact") }
        assertTrue(model.state.form.recipientValid && model.state.form.pageValid)
        for (name in listOf("listingClaimed", "listingNotFound", "invalidLink")) {
            refuse(name); server.answer(links)
            model.go(CreateLink(listing, model.state.form.recipient, model.state.form.page))
            assertEquals(AdminNotice.REFUSED to refusals.getJSONObject(name).getString("code"), model.state.notice to model.state.refusal)
        }
        assertEquals("office@pantry.example", model.state.form.recipient)
        assertNull(model.state.secret)
    }

    // ---- Donations

    @Test fun aSuspensionNeedsAReasonAndAConfirmation() {
        val model = donations()
        server.answer(recipientsWith(1) { put("activeMonthlyGifts", 3) })
        model.choose(model.state.items!![1] as Recipient)
        assertFalse(model.state.form.reasonValid)
        model.edit { copy(reason = suspension) }
        val act = model.state.form.decision as Suspend
        // The number is the one read when the decision was opened.
        assertEquals(3, act.recipient.monthlyGifts)
        model.ask(act)
        assertEquals(2, server.requests)
        lock.answer = false
        model.confirm(lock)
        assertEquals(AdminNotice.NOT_UNLOCKED, model.state.notice)
        assertEquals(2, server.requests)
        lock.answer = true
        server.answer(decided.getJSONObject("suspended")); server.answer(recipients)
        model.go(act)
        assertEquals(AdminNotice.DONE, model.state.notice)
        assertEquals(AdminForm(), model.state.form)
    }

    @Test fun anEarlierSuspensionIsNotTakenForThisOne() {
        val model = donations()
        model.decide(1, suspension)
        server.answer(decided.getJSONObject("alreadySuspended")); server.answer(recipients)
        model.confirm(lock)
        assertEquals(AdminNotice.ALREADY, model.state.notice)
        assertEquals("", model.state.form.reason)
    }

    /** What was written for a suspension must not go out with a restoration. */
    @Test fun aDecisionIsClearedWhenItsOppositeBecamePossible() {
        val model = donations()
        server.answer(recipientsWith(1) { put("status", "suspended").put("suspensionReason", "Another fictional reason.") })
        model.choose(model.state.items!![1] as Recipient)
        assertNull(model.state.form.target)
        assertEquals(AdminNotice.CHANGED, model.state.notice)

        model.decide(0, "Resolved.")
        refuse("notSuspended"); server.answer(recipientsWith(0) { put("status", "active") })
        model.confirm(lock)
        assertEquals("PAYMENT_RECIPIENT_NOT_SUSPENDED", model.state.refusal)
        assertEquals(AdminForm(), model.state.form)
    }

    @Test fun aLostDecisionIsSettledOnlyAsFarAsTheListTells() {
        fun after(index: Int, reason: String, list: JSONObject): AdminToolViewModel = donations().also {
            it.decide(index, reason)
            server.drop(); server.answer(list)
            it.confirm(lock)
        }
        val later = "2026-11-03T12:00:00.000Z"
        val mine = recipientsWith(1) { put("status", "suspended").put("suspensionReason", suspension).put("updatedAt", later) }
        val other = recipientsWith(1) { put("status", "suspended").put("suspensionReason", "Another fictional reason.").put("updatedAt", later) }
        assertEquals(AdminNotice.DONE, after(1, suspension, mine).state.notice)
        assertEquals(AdminNotice.ALREADY, after(1, suspension, other).state.notice)
        val still = after(1, suspension, recipients)
        assertEquals(AdminNotice.NOT_YET, still.state.notice)
        assertEquals(suspension, still.state.form.reason.trim())
        assertEquals(AdminNotice.UNSURE, after(0, "Resolved.", recipientsWith(0) { put("status", "active").put("updatedAt", later) }).state.notice)
        assertEquals(AdminNotice.NOT_YET, after(0, "Resolved.", recipients).state.notice)
    }

    // ---- When it is not possible

    @Test fun aServerWithoutPaymentsIsNotAnEmptyList() {
        val model = tool { recipients() }
        refuse("paymentsOff"); model.start()
        assertEquals("PAYMENTS_UNAVAILABLE", model.state.failure)
        assertNull(model.state.items)
        assertFalse(model.state.ready)
        // Switched off between the list and the decision: nothing was changed, so nothing is in doubt.
        server.answer(recipients); model.refresh()
        model.decide(1, suspension)
        refuse("paymentsOff"); refuse("paymentsOff")
        model.confirm(lock)
        assertEquals(AdminNotice.REFUSED, model.state.notice)
        assertNull(model.state.items)
    }

    @Test fun aRefusedRoleClearsEverything() {
        for (name in listOf("notAnAdmin", "notAReviewer", "notAModerator")) {
            val model = invites()
            server.answer(fixture("admin-tools-invitation-created"), 201); server.answer(invitations)
            model.go(CreateInvitation(24))
            refuse(name)
            model.go(CreateInvitation(24))
            assertEquals(AdminState(denied = true), model.state)
        }
    }

    @Test fun nothingIsSentWithoutAScreenLockOrAfterLeaving() {
        val model = invites()
        lock.secure = false
        model.go(CreateInvitation(24))
        assertEquals(AdminNotice.NO_SCREEN_LOCK, model.state.notice)
        lock.secure = true; lock.answer = null
        model.go(CreateInvitation(24))
        model.leave()
        assertEquals(1, lock.dismissed)
        lock.asked.last()(true)
        assertEquals(1, server.requests)
        assertEquals(AdminState(), model.state)
    }
}
