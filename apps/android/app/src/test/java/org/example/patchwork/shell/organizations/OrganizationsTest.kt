package org.example.patchwork.shell.organizations

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.AuthState
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.after
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class OrganizationsTest {
    private val server = MockWebServer()
    // One address, not "localhost": after a dropped connection the client would otherwise try the other one.
    private val member = Member("did:plc:fictionalowner", MemberApi("http://127.0.0.1:${server.port}/api", { "s".repeat(43) }, {}))
    private val api = OrganizationsApi(member.api)
    // Unconfined runs every step, requests included, before the action returns.
    private val model = OrganizationsViewModel(api, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, 0)
    private val token = fixture("organization-invitation").getString("token")

    private fun fixture(name: String) =
        JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())
    private val library = fixture("organization-created").getJSONObject("organization").getString("id")

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(name: String) {
        val refusal = fixture("organization-refusals").getJSONObject(name)
        answer(JSONObject().put("error", JSONObject().put("code", refusal.getString("code"))), refusal.getInt("status"))
    }
    private fun drop() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    /** What the screen reads for the open organization. */
    private fun answerOpen(mine: JSONObject = fixture("organization-mine"), members: JSONObject = fixture("organization-members")) {
        answer(mine)
        answer(members)
        answer(fixture("identity-handles"))
    }
    /** The memberships, with the person's role in the fictional tool library replaced. */
    private fun mineAs(role: String) = fixture("organization-mine").apply {
        getJSONArray("organizations").getJSONObject(1).getJSONObject("membership").put("role", role)
    }
    private fun requests(): List<RecordedRequest> = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()
    private fun openLibrary(role: String = "owner") {
        answer(mineAs(role))
        model.reload()
        answerOpen(mineAs(role))
        model.open(library)
        requests()
    }
    private fun someone(role: String) = model.state.roster!!.members.first { it.role == role }

    @After fun stop() = server.shutdown()

    @Test fun decodesTheSharedResponsesAndKeepsOnlyWhatMayBeShown() {
        val mine = fixture("organization-mine")
        mine.getJSONArray("organizations").getJSONObject(0).put("contact", JSONObject().put("email", "private-canary"))
            .put("verificationEvidence", "private-canary")
        answer(mine)
        val organizations = api.mine()
        assertEquals(listOf("member", "owner"), organizations.map { it.role })
        assertEquals("sourced-public", organizations[0].profile.origin)
        assertEquals("https://resources.example.test/seed-bank", organizations[0].profile.sourceUrl)
        assertEquals("", organizations[1].profile.sourceUrl)
        assertFalse(organizations.toString().contains("canary"))
        answer(fixture("organization-members"))
        assertEquals(listOf("owner", "admin", "steward", "member"), api.members(library).map { it.role })
        answer(fixture("identity-handles"))
        assertEquals("admin.example.test", api.handles(listOf("did:plc:fictionaladmin"))["did:plc:fictionaladmin"])
        answer(fixture("identity-resolve"))
        assertEquals(Account("did:plc:fictionalinvitee", "invitee.example.test"), api.resolve("invitee.example.test"))
    }

    @Test fun eachRoleOffersOnlyWhatTheServerAllowsIt() {
        fun organization(role: String) = MyOrganization("id", OrganizationProfileInfo("n", "", "", "", "", ""), role)
        fun managed(role: String) = listOf("owner", "admin", "steward", "member", "future")
            .filter { organization(role).canManage(OrganizationMember("did:plc:x", it)) }
        assertEquals(listOf("admin", "steward", "member"), managed("owner"))
        assertEquals(listOf("steward", "member"), managed("admin"))
        for (role in listOf("steward", "member", "future")) {
            assertFalse(organization(role).canAdminister)
            assertTrue(managed(role).isEmpty())
        }
        assertEquals(listOf("admin", "steward", "member"), organization("owner").assignableRoles)
        assertEquals(listOf("steward", "member"), organization("admin").assignableRoles)
    }

    @Test fun createsAnOrganizationAndOpensIt() {
        model.editName("   ")
        model.create()
        model.editName("x".repeat(161))
        model.create()
        model.editName("Fictional Tool Library")
        model.editDescription("x".repeat(2001))
        model.create()
        assertEquals(0, server.requestCount)
        model.editDescription(" Fictional organization for native tests. ")
        answer(fixture("organization-created"), 201)
        answerOpen()
        model.create()
        val create = server.takeRequest()
        assertEquals("POST", create.method)
        assertEquals("/api/organizations", create.path)
        assertEquals("Fictional organization for native tests.",
            JSONObject(create.body.readUtf8()).getString("description"))
        assertEquals(library, model.state.open?.id)
        assertEquals(4, model.state.roster?.members?.size)
        assertEquals("", model.state.name)
        assertEquals(R.string.organizations_created, model.state.notice?.text)
    }

    @Test fun invitesAFoundAccountAndForgetsTheCodeOnLeaving() {
        openLibrary()
        model.invite()
        answer(fixture("identity-resolve"))
        model.editInvitee("invitee.example.test")
        assertEquals("did:plc:fictionalinvitee", model.state.found?.did)
        answer(fixture("organization-invitation"))
        answerOpen()
        model.invite()
        val sent = requests()[1]
        assertEquals("/api/organizations/invitations", sent.path)
        assertEquals("steward", JSONObject(sent.body.readUtf8()).getString("role"))
        assertEquals(token, model.state.code)
        assertEquals("", model.state.invitee)
        assertNull(model.state.found)
        assertFalse(model.state.toString().contains(token))
        model.open(null)
        assertNull(model.state.code)
    }

    @Test fun explainsAHandleThatCannotBeInvited() {
        openLibrary()
        answer(JSONObject().put("error", JSONObject().put("code", "IDENTITY_NOT_FOUND")), 404)
        model.editInvitee("nobody.example.test")
        assertEquals(R.string.organizations_not_found, model.state.lookup)
        assertNull(model.state.found)
        answer(fixture("identity-resolve"))
        model.editInvitee("invitee.example.test")
        refuse("alreadyMember")
        answerOpen()
        model.invite()
        assertEquals(R.string.organizations_member_exists, model.state.notice?.text)
        assertNull(model.state.code)
    }

    @Test fun acceptsAnInvitationAndForgetsItsCode() {
        answer(fixture("organization-mine"))
        model.reload()
        requests()
        model.editToken(" $token ")
        answer(fixture("organization-invitation-accepted"))
        answerOpen()
        model.accept()
        val sent = server.takeRequest()
        assertEquals("/api/organization-invitations/accept", sent.path)
        assertFalse(sent.path!!.contains(token))
        assertEquals(token, JSONObject(sent.body.readUtf8()).getString("token"))
        assertEquals("", model.state.token)
        assertEquals(library, model.state.open?.id)
        assertEquals(R.string.organizations_accepted, model.state.notice?.text)
    }

    @Test fun leavingForgetsACodeWhoseAcceptanceWasNotAnswered() {
        answer(fixture("organization-mine"))
        model.reload()
        requests()
        fun keyOfAnUnansweredAccept(): String? {
            model.editToken(token)
            drop()
            model.accept()
            return requests().single().getHeader("Idempotency-Key")
        }
        val first = keyOfAnUnansweredAccept()
        assertEquals(first, keyOfAnUnansweredAccept())
        model.forgetCodes()
        assertNotEquals(first, keyOfAnUnansweredAccept())
    }

    @Test fun explainsWrongExpiredAndUsedInvitations() {
        answer(fixture("organization-mine"))
        model.reload()
        requests()
        for ((name, message) in listOf("wrongInvitation" to R.string.organizations_invitation_refused,
            "usedInvitation" to R.string.organizations_invitation_refused,
            "expiredInvitation" to R.string.organizations_invitation_expired,
            "shortInvitation" to R.string.organizations_invitation_invalid)) {
            model.editToken(token)
            refuse(name)
            answer(fixture("organization-mine"))
            model.accept()
            assertEquals(name, OrganizationsNotice(OrganizationsArea.JOIN, message), model.state.notice)
            assertNull(model.state.open)
        }
        // Kept so a mistyped code can be corrected, and dropped on leaving the screen.
        assertEquals(token, model.state.token)
        model.forgetCodes()
        assertEquals("", model.state.token)
    }

    @Test fun aRefusedRoleChangeReloadsAndTakesTheActionAway() {
        openLibrary("admin")
        // The person was made a member elsewhere while this screen still offered the change.
        refuse("demotedInvites")
        answerOpen(mineAs("member"))
        model.changeRole(someone("member"), "steward")
        assertEquals(R.string.organizations_role_forbidden, model.state.notice?.text)
        assertEquals("member", model.state.open?.role)
        assertFalse(model.state.open!!.canAdminister)
        assertEquals("PUT", requests()[0].method)
    }

    @Test fun explainsThatTheOwnersRoleCannotChange() {
        openLibrary()
        refuse("ownerRole")
        answerOpen()
        model.changeRole(someone("owner"), "member")
        assertEquals(R.string.organizations_owner_fixed, model.state.notice?.text)
        assertEquals(OrganizationsArea.MEMBERS, model.state.notice?.area)
    }

    @Test fun repeatsARemovalWithTheSameKeyUntilItIsAnswered() {
        openLibrary()
        val target = someone("member")
        drop()
        model.remove(target)
        assertEquals(R.string.member_offline, model.state.notice?.text)
        // Offline keeps the list, so the same removal can be sent again.
        assertNotNull(model.state.roster)
        val first = requests().single()
        answer(JSONObject().put("removed", target.did))
        answerOpen()
        model.remove(target)
        val second = requests()[0]
        assertEquals("DELETE", second.method)
        assertEquals(first.getHeader("Idempotency-Key"), second.getHeader("Idempotency-Key"))
        assertEquals(R.string.organizations_member_removed, model.state.notice?.text)
        // Removing them again later is a new change.
        refuse("notAMember")
        answerOpen()
        model.remove(target)
        assertNotEquals(second.getHeader("Idempotency-Key"), requests()[0].getHeader("Idempotency-Key"))
        assertEquals(R.string.organizations_membership_gone, model.state.notice?.text)
    }

    @Test fun anOrganizationThePersonWasRemovedFromClosesWithoutSayingWhy() {
        openLibrary()
        val others = fixture("organization-mine").apply { getJSONArray("organizations").remove(1) }
        refuse("notAMember")
        answer(others)
        model.remove(someone("member"))
        assertNull(model.state.open)
        assertNull(model.state.roster)
        assertEquals(R.string.organizations_unavailable, model.state.notice?.text)
        assertEquals(1, model.state.organizations?.size)
    }

    @Test fun beingRemovedBetweenTwoReadsAlsoCloses() {
        answer(fixture("organization-mine"))
        model.reload()
        answer(fixture("organization-mine"))
        refuse("notAMember")
        model.open(library)
        assertNull(model.state.open)
        assertEquals(R.string.organizations_unavailable, model.state.notice?.text)
    }

    @Test fun loadingOfflineAndFailingAreShownAsSuch() {
        drop()
        model.reload()
        assertNull(model.state.organizations)
        assertEquals(R.string.member_offline, model.state.loadFailure)
        answer(JSONObject().put("organizations", org.json.JSONArray()))
        model.reload()
        assertTrue(model.state.organizations!!.isEmpty())
        assertNull(model.state.loadFailure)
        openLibrary()
        answer(JSONObject(), 500)
        model.reload()
        assertEquals(R.string.member_failed, model.state.loadFailure)
        // What could no longer be checked is not offered.
        assertNull(model.state.roster)
    }

    @Test fun signingOutWhileARequestRunsAppliesNothing() {
        val slow = OrganizationsViewModel(api, CoroutineScope(Dispatchers.Unconfined), Dispatchers.IO, 0)
        member.viewModelStore.put("organizations", slow)
        server.enqueue(MockResponse().setBody(fixture("organization-mine").toString()).setBodyDelay(300, TimeUnit.MILLISECONDS))
        slow.reload()
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertNull(member.after(AuthState()) { error("nobody is signed in") })
        Thread.sleep(800)
        assertNull(slow.state.organizations)
        assertEquals(1, server.requestCount)
    }
}
