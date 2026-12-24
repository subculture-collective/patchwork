package org.example.patchwork.shell.groups

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.auth.AuthState
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.after
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class GroupsTest {
    // Looking up handles follows every list, so it is answered without being queued.
    private val server = MockWebServer().apply {
        dispatcher = object : QueueDispatcher() {
            override fun dispatch(request: RecordedRequest) = if (request.path!!.startsWith("/api/identity/handles"))
                MockResponse().setBody("""{"handles":{"did:plc:bob":"bob.example.test"}}""") else super.dispatch(request)
        }
    }
    private val did = "did:plc:alice"
    private val member = Member(did, MemberApi(server.url("/api").toString(), { "s".repeat(43) }, {}))
    private val api = GroupsApi(member.api, did)
    // Unconfined runs every step, requests included, before the action returns.
    private val model = GroupsViewModel(api, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, 0)
    private val mine = fixture("group-mine")
    private val applications = fixture("group-join-requests")
    private val groupId = mine.getJSONArray("groups").getJSONObject(0).getString("id")
    private val details = fixture("group-details")

    private fun fixture(name: String) =
        JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())
    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    /** What the screen reads after loading and after every change. */
    private fun answerLists(memberships: JSONObject = mine, requests: JSONObject = applications) {
        answer(memberships)
        answer(requests)
    }
    private fun load(memberships: JSONObject = mine) {
        answerLists(memberships)
        model.reload()
        repeat(2) { sent() }
    }
    /** The next request that is not a handle lookup. */
    private fun sent(): RecordedRequest = generateSequence { server.takeRequest(5, TimeUnit.SECONDS)!! }
        .first { !it.path!!.startsWith("/api/identity/handles") }
    private fun paths() = List(server.requestCount) { server.takeRequest(1, TimeUnit.SECONDS)?.path }

    @After fun stop() = server.shutdown()

    @Test fun decodesTheSharedResponsesAndDropsOtherPeoplesApplications() {
        load()
        val data = model.state.data!!
        val group = data.groups.single()
        assertEquals("member", group.role)
        assertTrue(group.canLeave)
        assertEquals("General", group.rooms.single().name)
        assertFalse(group.rooms.single().linked)
        assertEquals(listOf("owner", "member"), group.members.map { it.role })
        assertEquals("Fictional tool library", data.invitations.single().groupName)
        assertEquals("2099-01-01T00:00:00.000Z", data.invitations.single().expiresAt)
        // The response also holds an application this member could decide as a moderator.
        assertEquals("Fictional garden", data.applications.single().groupName)
        // It stays apart from this member's own, with the introduction kept out of anything printed.
        assertEquals("did:plc:dana", data.requests.single().requesterDid)
        assertEquals("88888888-8888-4888-8888-888888888888", data.applications.single().conversationId)
        assertEquals("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", data.requests.single().conversationId)
        assertFalse(data.toString().contains("Another fictional applicant"))
        assertEquals("@bob.example.test", model.state.accountName("did:plc:bob"))
        assertEquals("did:plc:carol", model.state.accountName("did:plc:carol"))
        answer(details)
        assertEquals(4, api.publicGroup(details.getJSONObject("group").getString("id")).memberCount)
    }

    @Test fun unfamiliarRolesAndStatusesOfferNothing() {
        fun only(edit: JSONObject.() -> Unit) = fixture("group-mine").apply { getJSONArray("groups").getJSONObject(0).edit() }
        for (memberships in listOf(only { put("actorRole", "future") }, only { put("actorRole", "owner") },
            only { put("status", "future") })) {
            load(memberships)
            assertFalse(model.state.data!!.groups.single().canLeave)
            val group = model.state.data!!.groups.single()
            if (group.role != "owner") assertFalse(group.canModerate)
        }
        answer(only { remove("actorRole") })
        model.reload()
        assertEquals(GroupsNotice(GroupsArea.LOAD, "INVALID_RESPONSE"), model.state.notice)
        assertNull(model.state.data)
    }

    @Test fun readsTheWebAppsSharedLinkOrAnId() {
        val id = "33333333-3333-4333-8333-3333333333ab"
        for (input in listOf(id, " $id ", id.uppercase(), "https://patchwork.example/groups?group=$id",
            "https://patchwork.example/groups/?from=chat&group=$id#top", "/groups?group=$id")) {
            assertEquals(input, id, sharedGroupId(input))
        }
        for (input in listOf("", "pantry", "https://patchwork.example/chat?group=$id",
            "https://patchwork.example/groups", "https://patchwork.example/groups?group=pantry", "not a link $id")) {
            assertNull(input, sharedGroupId(input))
        }
        assertEquals("did:plc:abcd…wxyz", shortDid("did:plc:abcdefghijklmnopqrstuvwxyz"))
        assertEquals("did:plc:alice", shortDid("did:plc:alice"))
        model.editLink("pantry")
        model.find()
        assertEquals(GroupsNotice(GroupsArea.LINK, "INVALID_GROUP_LINK"), model.state.notice)
        assertEquals(0, server.requestCount)
    }

    @Test fun aPrivateGroupIsOnlyUnavailable() {
        load()
        model.editLink(groupId)
        answer(fixture("group-unavailable"), 404)
        model.find()
        assertNull(model.state.found)
        assertEquals(GroupsNotice(GroupsArea.LINK, "GROUP_NOT_FOUND"), model.state.notice)
        assertEquals("/api/groups/details?groupId=$groupId", sent().path)
        assertEquals(4, server.requestCount)
    }

    @Test fun applyingSendsOneParagraphAndAGroupThatBecameHiddenIsForgotten() {
        load()
        val id = details.getJSONObject("group").getString("id")
        model.editLink("https://patchwork.example/groups?group=$id")
        answer(details)
        answerLists()
        model.find()
        repeat(3) { sent() }
        model.editIntroduction("I can help\non Saturdays.")
        assertEquals("I can help on Saturdays.", model.state.introduction)
        answer(fixture("group-unavailable"), 404)
        answerLists()
        model.apply()
        val sent = sent()
        assertEquals("/api/groups/join-requests", sent.path)
        assertEquals("I can help on Saturdays.", JSONObject(sent.body.readUtf8()).getString("introduction"))
        assertNull(model.state.found)
        assertEquals(GroupsNotice(GroupsArea.LINK, "GROUP_NOT_FOUND"), model.state.notice)
    }

    @Test fun anotherLinkDropsTheGroupAndWhatWasWrittenToIt() {
        load()
        model.editLink(groupId)
        answer(details)
        answerLists()
        model.find()
        model.editIntroduction("Meant for the first group.")
        model.editLink("x")
        assertNull(model.state.found)
        assertEquals("", model.state.introduction)
    }

    @Test fun anExpiredInvitationIsRefusedAndReadAgain() {
        load()
        model.editToken(" ${"t".repeat(43)} ")
        answer(fixture("group-invitation-expired"), 409)
        answerLists(fixture("group-mine").put("invitations", JSONArray()))
        model.respond(true)
        val sent = sent()
        assertEquals("/api/groups/invitation-responses", sent.path)
        JSONObject(sent.body.readUtf8()).let {
            assertEquals("t".repeat(43), it.getString("token"))
            assertEquals("accept", it.getString("action"))
        }
        assertEquals(GroupsNotice(GroupsArea.INVITATION, "GROUP_INVITATION_EXPIRED"), model.state.notice)
        assertTrue(model.state.data!!.invitations.isEmpty())
    }

    @Test fun aRoleRemovedElsewhereClosesTheGroup() {
        load()
        answerLists()
        model.open(groupId)
        repeat(2) { sent() }
        answer(fixture("group-unavailable"), 404)
        answerLists(fixture("group-mine").put("groups", JSONArray()))
        model.leave(groupId)
        assertEquals("/api/groups/departures", sent().path)
        assertNull(model.state.openId)
        assertTrue(model.state.data!!.groups.isEmpty())
        assertEquals(GroupsNotice(GroupsArea.GROUPS, "GROUP_NOT_FOUND"), model.state.notice)
    }

    @Test fun aMemberMadeOwnerElsewhereLosesTheLeaveAction() {
        load()
        answer(fixture("group-owner-departure"), 409)
        answerLists(fixture("group-mine").apply { getJSONArray("groups").getJSONObject(0).put("actorRole", "owner") })
        model.leave(groupId)
        assertEquals(GroupsNotice(GroupsArea.GROUPS, "OWNERSHIP_TRANSFER_REQUIRED"), model.state.notice)
        assertFalse(model.state.data!!.groups.single().canLeave)
    }

    @Test fun aWithdrawalTriedAgainKeepsItsKeyUntilItSucceeds() {
        load()
        val application = model.state.data!!.applications.single()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        model.withdraw(application)
        assertEquals(GroupsNotice(GroupsArea.APPLICATIONS, "OFFLINE"), model.state.notice)
        val first = sent()
        answer(fixture("group-join-withdrawn"))
        answerLists()
        model.withdraw(application)
        val second = sent()
        assertEquals("/api/groups/join-decisions", second.path)
        assertEquals("withdraw", JSONObject(second.body.readUtf8()).getString("action"))
        assertEquals(first.getHeader("Idempotency-Key"), second.getHeader("Idempotency-Key"))
        assertEquals(GroupsNotice(GroupsArea.APPLICATIONS), model.state.notice)
        repeat(2) { sent() }
        answer(fixture("group-join-withdrawn"))
        answerLists()
        model.withdraw(application)
        assertNotEquals(second.getHeader("Idempotency-Key"), sent().getHeader("Idempotency-Key"))
    }

    @Test fun offlineKeepsWhatWasShownAndSaysSo() {
        load()
        server.shutdown()
        model.reload()
        assertEquals(GroupsNotice(GroupsArea.LOAD, "OFFLINE"), model.state.notice)
        assertEquals(1, model.state.data!!.groups.size)
        assertFalse(model.state.busy)
        model.leave(groupId)
        assertEquals(GroupsNotice(GroupsArea.GROUPS, "OFFLINE"), model.state.notice)
    }

    @Test fun signingOutWhileARequestRunsKeepsNothingAndSendsNothingMore() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.countDown()
                release.await(10, TimeUnit.SECONDS)
                return MockResponse().setBody(mine.toString())
            }
        }
        val job = Job()
        val running = GroupsViewModel(api, CoroutineScope(job + Dispatchers.Unconfined), Dispatchers.IO)
        member.viewModelStore.put("groups", running)
        running.reload()
        assertTrue(arrived.await(10, TimeUnit.SECONDS))
        assertNull(member.after(AuthState()) { error("Nobody signed in") })
        release.countDown()
        runBlocking { job.join() }
        assertNull(running.state.data)
        assertEquals(listOf("/api/groups"), paths())
    }

    @Test fun aLinkOpensTheMembersOwnGroupOrOffersToApply() {
        repeat(2) { answerLists() }
        model.show(groupId)
        assertEquals(groupId, model.state.openId)
        assertFalse(model.state.linked)
        val other = details.getJSONObject("group").getString("id")
        val without = fixture("group-mine").apply { put("groups", JSONArray()) }
        model.open(null)
        answerLists(without); answer(details)
        model.show(other)
        assertNull(model.state.openId)
        assertTrue(model.state.linked)
        assertEquals(other, model.state.found!!.id)
        // Nothing was applied for, and what was written for this group survives another link.
        model.editIntroduction("Fictional introduction")
        answerLists(without)
        model.show("7d1f3c52-0000-4000-8000-00000000abcd")
        assertEquals("Fictional introduction", model.state.introduction)
        assertEquals(other, model.state.found!!.id)
        assertEquals("INTRODUCTION_UNSENT", model.state.notice!!.code)
        repeat(9) { assertEquals("GET", sent().method) }
    }
}
