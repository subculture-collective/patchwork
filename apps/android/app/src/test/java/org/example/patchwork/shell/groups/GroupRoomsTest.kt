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

/** Creating groups and rooms and closing them: what is sent, and what each refusal or lost answer leaves. */
class GroupRoomsTest {
    private fun fixture(name: String) =
        JSONObject(File(System.getProperty("patchwork.contracts"), "$name.json").readText())

    private val owned = fixture("group-admin-mine")
    private val linkableFixture = fixture("group-linkable-requests")
    private val refusals = fixture("group-admin-refusals")
    private val groupId = owned.getJSONArray("groups").getJSONObject(0).getString("id")
    private val ownRequest = linkableFixture.getJSONArray("requests").getJSONObject(0).getString("uri")

    /** What the server answers. A change takes [changes] in order. */
    private var mine = owned
    private var linkable = MockResponse().setBody(linkableFixture.toString())
    private val changes = ArrayDeque<MockResponse>()
    private val received = mutableListOf<RecordedRequest>()
    private val bodies = mutableListOf<JSONObject>()

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                received += request
                return when {
                    request.method == "POST" -> {
                        bodies += JSONObject(request.body.readUtf8())
                        changes.removeFirst()
                    }
                    request.path == "/api/groups" -> MockResponse().setBody(mine.toString())
                    request.path == "/api/groups/join-requests" -> MockResponse().setBody("""{"requests":[]}""")
                    request.path == "/api/groups/linkable-requests" -> linkable
                    else -> MockResponse().setBody("""{"handles":{}}""")
                }
            }
        }
    }
    private val api = GroupsApi(MemberApi(server.url("/api").toString(), { "s".repeat(43) }, {}), "did:plc:alice")
    // Unconfined runs every step, requests included, before the action returns.
    private fun viewModel() = GroupsViewModel(api, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, 0)
    private val model = viewModel()

    @After fun stop() = server.shutdown()

    private val group get() = model.state.data!!.groups.single()
    private val posts get() = received.filter { it.method == "POST" }
    // Creating a group is sent to the same path as the list.
    private val reads get() = received.count { it.method == "GET" && it.path == "/api/groups" }
    private fun open() = model.open(groupId)
    private fun answer(status: Int = 200) =
        changes.addLast(MockResponse().setResponseCode(status).setBody("{}"))
    private fun lose() = changes.addLast(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    private fun refuse(name: String) = refusals.getJSONObject(name).let {
        changes.addLast(MockResponse().setResponseCode(it.getInt("status"))
            .setBody(JSONObject().put("error", JSONObject().put("code", it.getString("code"))).toString()))
    }
    private fun edited(edit: JSONObject.() -> Unit) =
        JSONObject(owned.toString()).apply { getJSONArray("groups").getJSONObject(0).edit() }
    private fun sent() = bodies.last().let { body -> body.keys().asSequence().associateWith { body.getString(it) } }

    private val form = GroupForm(" Fictional seed swap ", "", "Share seeds.", "public")

    @Test fun onlyWhatTheServerListsCanBeLinked() {
        model.editGroup(GroupForm())
        assertEquals(
            listOf(LinkableRequest(ownRequest, "Fictional grocery run", "requester"),
                LinkableRequest("at://did:plc:bob/app.patchwork.aid.post/fictional-ride", null, "helper")),
            model.state.linkable)
        model.editGroup(form.copy(link = "at://did:plc:eve/app.patchwork.aid.post/typed"))
        assertEquals("", model.state.newGroup!!.link)
        model.editGroup(form.copy(link = ownRequest))
        assertEquals(ownRequest, model.state.newGroup!!.link)
        answer(201)
        model.createGroup()
        assertEquals(ownRequest, sent()["linkedRequestUri"])
    }

    @Test fun aListThatCannotBeReadOffersNothingAndCanBeReadAgain() {
        linkable = MockResponse().setResponseCode(500).setBody("{}")
        model.editGroup(GroupForm())
        assertNull(model.state.linkable)
        linkable = MockResponse().setBody(linkableFixture.toString())
        model.loadLinkable()
        assertEquals(2, model.state.linkable!!.size)
    }

    @Test fun aChosenRequestStaysShownWhenTheListCannotBeReadAgain() {
        model.editGroup(GroupForm())
        model.editGroup(form.copy(link = ownRequest))
        linkable = MockResponse().setResponseCode(500).setBody("{}")
        open()
        model.editRoom(RoomForm())
        assertEquals(2, model.state.linkable!!.size)
        assertEquals(ownRequest, model.state.newGroup!!.link)
    }

    @Test fun aLostAnswerKeepsTheFormAndTheKeyAndAnEditMakesANewKey() {
        model.editGroup(form)
        lose()
        model.createGroup()
        assertEquals(GroupsNotice(GroupsArea.NEW_GROUP, "OFFLINE"), model.state.notice)
        assertEquals(form, model.state.newGroup)
        answer(500)
        model.createGroup()
        assertEquals(GroupsNotice(GroupsArea.NEW_GROUP, "REQUEST_FAILED"), model.state.notice)
        assertEquals(posts[0].getHeader("Idempotency-Key"), posts[1].getHeader("Idempotency-Key"))
        model.editGroup(form.copy(purpose = "Share more seeds."))
        answer(201)
        model.createGroup()
        assertNotEquals(posts[1].getHeader("Idempotency-Key"), posts[2].getHeader("Idempotency-Key"))
        assertEquals("/api/groups", posts[2].path)
        assertEquals(mapOf("name" to "Fictional seed swap", "description" to "", "purpose" to "Share more seeds.",
            "visibility" to "public"), sent())
        assertNull(model.state.newGroup)
        assertEquals(GroupsNotice(GroupsArea.NEW_GROUP), model.state.notice)
    }

    @Test fun whatTheServerWouldRefuseIsNotSentAndTextStaysWithinItsLimits() {
        for (incomplete in listOf(GroupForm(name = " ", purpose = "p"), GroupForm(name = "n", purpose = " "))) {
            model.editGroup(incomplete)
            model.createGroup()
        }
        assertTrue(posts.isEmpty())
        model.editGroup(GroupForm("n".repeat(81), "d".repeat(1001), "p".repeat(301)))
        model.state.newGroup!!.let {
            assertEquals(listOf(80, 1000, 300), listOf(it.name.length, it.description.length, it.purpose.length))
        }
        open()
        model.editRoom(RoomForm("r".repeat(81)))
        assertEquals(80, model.state.newRoom!!.name.length)
        model.editRoom(RoomForm(" "))
        model.createRoom()
        assertTrue(posts.isEmpty())
    }

    @Test fun roomsAreCreatedAndClosedAndTheGroupIsReadAgain() {
        open()
        model.editRoom(RoomForm())
        model.editRoom(RoomForm("Fictional planning", ownRequest))
        var before = reads
        answer(201)
        model.createRoom()
        assertEquals("/api/groups/rooms", posts.last().path)
        assertEquals(mapOf("groupId" to groupId, "name" to "Fictional planning", "linkedRequestUri" to ownRequest), sent())
        assertNull(model.state.newRoom)
        assertEquals(before + 1, reads)
        before = reads
        val room = group.rooms.single()
        answer()
        model.closeRoom(room)
        assertEquals("/api/groups/room-closures", posts.last().path)
        assertEquals(mapOf("groupId" to groupId, "roomId" to room.id), sent())
        assertEquals(GroupsNotice(GroupsArea.ROOM_CLOSE), model.state.notice)
        assertEquals(before + 1, reads)
        assertEquals(groupId, model.state.openId)
    }

    @Test fun closingAGroupLeavesTheListAndNoSharedGroupOpen() {
        open()
        lose()
        model.closeGroup()
        // A lost answer is not a closure: the group stays on screen, and the same key is tried again.
        assertEquals(GroupsNotice(GroupsArea.GROUP_CLOSE, "OFFLINE"), model.state.notice)
        assertEquals(groupId, model.state.openId)
        assertEquals("active", group.status)
        answer()
        mine = edited { put("status", "closed") }
        model.closeGroup()
        assertEquals(posts[0].getHeader("Idempotency-Key"), posts[1].getHeader("Idempotency-Key"))
        assertEquals("/api/groups/closures", posts[1].path)
        assertEquals(mapOf("groupId" to groupId), sent())
        assertNull(model.state.openId)
        assertEquals("closed", group.status)
        assertFalse(group.canClose || group.canModerate)
        assertEquals(GroupsNotice(GroupsArea.GROUP_CLOSE), model.state.notice)
    }

    @Test fun aClosedGroupDoesNotStayOpenAndARestoredScreenStartsAtTheList() {
        open()
        model.editRoom(RoomForm("Meant for this group"))
        mine = edited { put("status", "closed") }
        model.reload()
        assertNull(model.state.openId)
        assertNull(model.state.newRoom)
        assertEquals(GroupsNotice(GroupsArea.GROUPS, "GROUP_NOT_FOUND"), model.state.notice)
        model.open(groupId)
        assertNull(model.state.openId)
        // What is open is never saved, so a restored app has a new model with nothing open.
        val restored = viewModel()
        restored.reload()
        assertNull(restored.state.openId)
        assertNull(restored.state.newGroup)
    }

    @Test fun onlyTheRoleTheServerGaveMayClose() {
        for (role in listOf("member", "future")) {
            mine = edited { put("actorRole", role) }
            open()
            model.closeGroup()
            model.closeRoom(group.rooms.single())
            model.editRoom(RoomForm("Not allowed"))
            model.createRoom()
        }
        mine = edited { put("actorRole", "moderator") }
        open()
        model.closeGroup()
        assertTrue(posts.isEmpty())
        assertFalse(group.canClose)
        assertTrue(group.canModerate)
    }

    @Test fun noRefusalLooksLikeSuccess() {
        fun refused(name: String, area: GroupsArea, action: () -> Unit) {
            refuse(name)
            val before = reads
            action()
            assertEquals(name, GroupsNotice(area, refusals.getJSONObject(name).getString("code")), model.state.notice)
            assertEquals(name, before + 1, reads)
        }
        model.editGroup(form)
        for (name in listOf("invalidGroup", "groupLinkedToHiddenRequest")) {
            refused(name, GroupsArea.NEW_GROUP) { model.createGroup() }
            assertEquals(form, model.state.newGroup)
        }
        open()
        val room = group.rooms.single()
        model.editRoom(RoomForm("Fictional planning"))
        for (name in listOf("memberCreatesRoom", "roomInClosedGroup", "invalidRoom", "memberNotAuthorizedForRequest")) {
            refused(name, GroupsArea.NEW_ROOM) { model.createRoom() }
            assertEquals("Fictional planning", model.state.newRoom!!.name)
        }
        for (name in listOf("memberClosesRoom", "removedModeratorClosesRoom", "roomAlreadyClosed")) {
            refused(name, GroupsArea.ROOM_CLOSE) { model.closeRoom(room) }
        }
        for (name in listOf("moderatorClosesGroup", "closedGroupClosedAgain")) {
            refused(name, GroupsArea.GROUP_CLOSE) { model.closeGroup() }
            assertEquals(groupId, model.state.openId)
        }
    }

    @Test fun aRequestThatCanNoLongerBeLinkedIsDroppedFromTheForm() {
        model.editGroup(GroupForm())
        model.editGroup(form.copy(link = ownRequest))
        linkable = MockResponse().setBody(JSONObject().put("requests", JSONArray()).toString())
        refuse("groupLinkedToHiddenRequest")
        model.createGroup()
        assertEquals("", model.state.newGroup!!.link)
        assertTrue(model.state.linkable!!.isEmpty())
    }

    @Test fun anOwnerWhoLosesTheGroupWhileClosingItReadsThatItIsUnavailable() {
        open()
        refuse("removedModeratorClosesRoom")
        mine = fixture("group-mine").put("groups", JSONArray())
        model.closeRoom(group.rooms.single())
        assertNull(model.state.openId)
        assertEquals(GroupsNotice(GroupsArea.GROUPS, "GROUP_NOT_FOUND"), model.state.notice)
    }

    @Test fun refusalsThatCouldMisleadHaveTheirOwnSentence() {
        for (code in listOf("OFFLINE", "REQUEST_FAILED", "INVALID_RESPONSE")) {
            assertEquals(R.string.groups_close_unconfirmed, roomFailureText(GroupsArea.GROUP_CLOSE, code))
            assertEquals(R.string.groups_close_unconfirmed, roomFailureText(GroupsArea.ROOM_CLOSE, code))
        }
        assertEquals(R.string.groups_room_link_refused,
            roomFailureText(GroupsArea.NEW_ROOM, "GROUP_PARTICIPANTS_BLOCKED"))
        for (code in listOf("REQUEST_NOT_VISIBLE", "GROUP_PARTICIPANTS_BLOCKED")) {
            assertEquals(R.string.groups_link_refused, roomFailureText(GroupsArea.NEW_GROUP, code))
        }
        assertNull(roomFailureText(GroupsArea.GROUPS, "GROUP_CLOSED"))
    }
}
