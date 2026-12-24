package org.example.patchwork.shell.groups

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.Dispatcher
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

/** The group-admin journey: what an owner or moderator asks of the server, and what each refusal leaves. */
class GroupAdminTest {
    private fun fixture(name: String) =
        JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())

    private val owned = fixture("group-admin-mine")
    private val joins = fixture("group-join-requests")
    private val refusals = fixture("group-admin-refusals")
    private val groupId = owned.getJSONArray("groups").getJSONObject(0).getString("id")
    // The other applicant's request, moved to the group on screen.
    private val joinsHere = JSONObject(joins.toString()).apply { getJSONArray("requests").getJSONObject(1).put("groupId", groupId) }
    private val handles = """{"handles":{"did:plc:bob":"bob.example.test","did:plc:carol":"carol.example.test"}}"""

    /** What the server answers. A change takes [changes] in order. */
    private var mine = owned
    private var requests = joinsHere
    private var identity = MockResponse().setBody(fixture("identity-resolve").toString())
    private val changes = ArrayDeque<MockResponse>()
    private val received = mutableListOf<RecordedRequest>()
    private val bodies = mutableListOf<JSONObject>()

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                received += request
                val path = request.path!!
                return when {
                    request.method == "POST" -> {
                        bodies += JSONObject(request.body.readUtf8())
                        changes.removeFirst()
                    }
                    path == "/api/groups" -> MockResponse().setBody(mine.toString())
                    path == "/api/groups/join-requests" -> MockResponse().setBody(requests.toString())
                    path.startsWith("/api/identity/handles") -> MockResponse().setBody(handles)
                    else -> identity
                }
            }
        }
    }
    private val api = GroupsApi(MemberApi(server.url("/api").toString(), { "s".repeat(43) }, {}), "did:plc:alice")
    // Unconfined runs every step, requests included, before the action returns.
    private val model = GroupsViewModel(api, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, 0)

    @After fun stop() = server.shutdown()

    private val group get() = model.state.data!!.groups.single()
    private fun person(did: String) = group.members.single { it.did == did }
    private val moderator get() = person("did:plc:bob")
    private val carol get() = person("did:plc:carol")
    private val posts get() = received.filter { it.method == "POST" }
    private fun open() = model.open(groupId)
    private fun answer(body: JSONObject, status: Int = 200) =
        changes.addLast(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun succeed() = answer(JSONObject())
    private fun refuse(name: String) = refusals.getJSONObject(name).let {
        answer(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }
    private fun role(value: String) = JSONObject(owned.toString()).apply {
        getJSONArray("groups").getJSONObject(0).put("actorRole", value)
    }
    private fun lookUp() {
        open()
        model.editInvitee("invitee.example.test")
        // The lookup waits no time here, but still runs after the current step.
        val until = System.currentTimeMillis() + 5_000
        while (model.state.account == null && model.state.lookup == null && System.currentTimeMillis() < until) Thread.sleep(10)
    }

    @Test fun theRoleTheServerGaveDecidesWhatIsOffered() {
        fun offered(actor: String, target: String): Pair<Boolean, Boolean> {
            val group = Group(groupId, "Fictional", "", "", "active", actor, emptyList(), emptyList())
            val person = GroupPerson("did:plc:carol", target)
            return group.canRemove(person) to group.canManage(person)
        }
        assertEquals(true to true, offered("owner", "moderator"))
        assertEquals(true to true, offered("owner", "member"))
        assertEquals(false to false, offered("owner", "owner"))
        assertEquals(false to false, offered("owner", "future"))
        assertEquals(true to false, offered("moderator", "member"))
        assertEquals(false to false, offered("moderator", "moderator"))
        assertEquals(false to false, offered("moderator", "owner"))
        for (actor in listOf("member", "future")) for (target in listOf("owner", "moderator", "member")) {
            assertEquals(false to false, offered(actor, target))
        }
        val closed = Group(groupId, "Fictional", "", "", "closed", "owner", emptyList(), emptyList())
        assertFalse(closed.canModerate || closed.canRemove(GroupPerson("d", "member")) || closed.canManage(GroupPerson("d", "member")))
        val moderating = Group(groupId, "Fictional", "", "", "active", "moderator", emptyList(), emptyList())
        assertEquals(listOf("member"), moderating.invitableRoles)
    }

    @Test fun anOwnerSeesPeopleByHandleWithInvitationsAndRequests() {
        open()
        val data = model.state.data!!
        assertEquals("did:plc:erin", data.outgoing.single().inviteeDid)
        assertEquals("did:plc:dana", data.requests.single().requesterDid)
        assertEquals("@bob.example.test", model.state.accountName("did:plc:bob"))
        assertEquals("did:plc:erin", model.state.accountName("did:plc:erin"))
        val lookup = received.single { it.path!!.startsWith("/api/identity/handles") }.requestUrl!!.queryParameter("dids")!!
        assertEquals(setOf("did:plc:bob", "did:plc:carol", "did:plc:erin", "did:plc:dana"), lookup.split(",").toSet())
    }

    @Test fun anInvitationTokenIsShownOnceAndForgottenOnLeaving() {
        lookUp()
        model.chooseInviteRole("moderator")
        changes.addLast(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        model.invite()
        assertEquals(GroupsNotice(GroupsArea.INVITE, "OFFLINE"), model.state.notice)
        assertNull(model.state.issued)
        answer(fixture("group-invitation-created"), 201)
        model.invite()
        assertEquals(posts[0].getHeader("Idempotency-Key"), posts[1].getHeader("Idempotency-Key"))
        assertEquals("/api/groups/invitations", posts[1].path)
        assertEquals("moderator", bodies[1].getString("role"))
        assertEquals("did:plc:fictionalinvitee", bodies[1].getString("inviteeDid"))
        val token = fixture("group-invitation-created").getJSONObject("invitation").getString("token")
        assertEquals(token, model.state.issued!!.token)
        assertEquals("@invitee.example.test", model.state.accountName(model.state.issued!!.inviteeDid))
        assertFalse(model.state.toString().contains(token) || model.state.issued.toString().contains(token))
        model.forgetTokens()
        assertNull(model.state.issued)
    }

    @Test fun anUnknownHandleCannotBeInvited() {
        identity = MockResponse().setResponseCode(404).setBody("""{"error":{"code":"IDENTITY_NOT_FOUND"}}""")
        lookUp()
        assertEquals(R.string.groups_lookup_not_found, model.state.lookup)
        model.invite()
        assertTrue(posts.isEmpty())
    }

    @Test fun aModeratorNeverAsksToInviteAModerator() {
        mine = role("moderator")
        lookUp()
        model.chooseInviteRole("moderator")
        answer(fixture("group-invitation-created"), 201)
        model.invite()
        assertEquals("member", bodies.single().getString("role"))
    }

    @Test fun decisionsAndChangesSendWhatTheServerExpectsAndReadAgain() {
        open()
        val request = model.state.data!!.requests.single()
        val invitation = model.state.data!!.outgoing.single()
        fun check(area: GroupsArea, path: String, action: () -> Unit, vararg fields: Pair<String, String>) {
            succeed()
            val reads = received.count { it.path == "/api/groups" }
            action()
            assertEquals(GroupsNotice(area), model.state.notice)
            assertEquals("/api$path", posts.last().path)
            assertEquals(fields.toMap(), bodies.last().keys().asSequence().associateWith { bodies.last().getString(it) })
            assertEquals(reads + 1, received.count { it.path == "/api/groups" })
        }
        check(GroupsArea.REQUESTS, "/groups/join-decisions", { model.decide(request, true) },
            "groupId" to groupId, "requestId" to request.id, "action" to "approve")
        check(GroupsArea.REQUESTS, "/groups/join-decisions", { model.decide(request, false) },
            "groupId" to groupId, "requestId" to request.id, "action" to "decline")
        check(GroupsArea.MEMBERS, "/groups/role-changes", { model.changeRole(carol, "moderator") },
            "groupId" to groupId, "memberDid" to carol.did, "role" to "moderator")
        check(GroupsArea.MEMBERS, "/groups/member-removals", { model.remove(carol) },
            "groupId" to groupId, "memberDid" to carol.did)
        check(GroupsArea.OUTGOING, "/groups/invitation-revocations", { model.revoke(invitation) },
            "groupId" to groupId, "invitationId" to invitation.id)
        check(GroupsArea.MEMBERS, "/groups/ownership-transfers", { model.transfer(moderator) },
            "groupId" to groupId, "memberDid" to moderator.did)
    }

    @Test fun givingTheGroupAwayLeavesOnlyWhatAModeratorMayDo() {
        open()
        succeed()
        mine = role("moderator")
        model.transfer(moderator)
        assertFalse(group.canManage(carol))
        assertTrue(group.canLeave)
    }

    @Test fun noRefusalLooksLikeSuccess() {
        val request = { model.state.data!!.requests.single() }
        fun refused(name: String, area: GroupsArea, action: () -> Unit) {
            refuse(name)
            val reads = received.count { it.path == "/api/groups" }
            action()
            assertEquals(name, GroupsNotice(area, refusals.getJSONObject(name).getString("code")), model.state.notice)
            assertNull(name, model.state.issued)
            assertEquals(name, reads + 1, received.count { it.path == "/api/groups" })
        }
        lookUp()
        val account = model.state.account
        for (name in listOf("memberInvites", "moderatorInvitesModerator", "blockedInvitee")) {
            refused(name, GroupsArea.INVITE) { model.invite() }
            assertEquals(account, model.state.account)
        }
        for (name in listOf("memberRevokes", "invitationGone")) {
            refused(name, GroupsArea.OUTGOING) { model.revoke(model.state.data!!.outgoing.single()) }
        }
        for (name in listOf("memberRemoves", "moderatorRemovesModerator", "moderatorRemovesOwner", "memberGone")) {
            refused(name, GroupsArea.MEMBERS) { model.remove(carol) }
        }
        for (name in listOf("moderatorChangesRole", "ownerRoleChanged", "clientSuppliedRole")) {
            refused(name, GroupsArea.MEMBERS) { model.changeRole(carol, "moderator") }
        }
        refused("moderatorTransfers", GroupsArea.MEMBERS) { model.transfer(carol) }
        for (name in listOf("memberDecides", "blockedApplicant", "staleDecision")) {
            refused(name, GroupsArea.REQUESTS) { model.decide(request(), true) }
        }
    }

    @Test fun aStaleDecisionDropsTheRequestAndSaysNothingWasDone() {
        open()
        val request = model.state.data!!.requests.single()
        refuse("staleDecision")
        requests = JSONObject().put("requests", JSONArray())
        model.decide(request, true)
        assertEquals(GroupsNotice(GroupsArea.REQUESTS, "GROUP_JOIN_CLOSED"), model.state.notice)
        assertTrue(model.state.data!!.requests.isEmpty())
    }

    @Test fun aModeratorRemovedElsewhereLosesTheGroupAndReadsWhy() {
        lookUp()
        refuse("removedModerator")
        mine = fixture("group-mine").put("groups", JSONArray())
        model.invite()
        assertNull(model.state.openId)
        assertNull(model.state.account)
        assertEquals("", model.state.invitee)
        assertEquals(GroupsNotice(GroupsArea.GROUPS, "GROUP_NOT_FOUND"), model.state.notice)
    }

    @Test fun aChangeRepeatedAfterAnotherSucceededIsANewChange() {
        open()
        changes.addLast(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        model.changeRole(carol, "moderator")
        succeed()
        model.changeRole(carol, "member")
        succeed()
        model.changeRole(carol, "moderator")
        assertNotEquals(posts.first().getHeader("Idempotency-Key"), posts.last().getHeader("Idempotency-Key"))
    }

    @Test fun refusalsThatCouldMisleadHaveTheirOwnSentence() {
        assertEquals(R.string.groups_invite_account, adminFailureText(GroupsArea.INVITE, "ACCOUNT_DEACTIVATED"))
        assertEquals(R.string.groups_invite_refused, adminFailureText(GroupsArea.INVITE, "GROUP_PARTICIPANTS_BLOCKED"))
        assertEquals(R.string.groups_invite_moderator_forbidden, adminFailureText(GroupsArea.INVITE, "GROUP_ROLE_FORBIDDEN"))
        assertEquals(R.string.groups_role_forbidden, adminFailureText(GroupsArea.MEMBERS, "GROUP_ROLE_FORBIDDEN"))
        assertEquals(R.string.groups_request_unavailable, adminFailureText(GroupsArea.REQUESTS, "GROUP_NOT_FOUND"))
        assertNull(adminFailureText(GroupsArea.GROUPS, "GROUP_NOT_FOUND"))
    }
}
