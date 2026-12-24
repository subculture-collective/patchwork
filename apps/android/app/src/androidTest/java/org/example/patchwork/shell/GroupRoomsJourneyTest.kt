package org.example.patchwork.shell

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.example.patchwork.shell.groups.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Creating and closing groups and rooms on screen. The requests and refusals have JVM tests in GroupRoomsTest. */
class GroupRoomsJourneyTest {
    @get:Rule val compose = createComposeRule()

    private val did = "did:plc:alice"
    private val requestUri = "at://did:plc:alice/app.patchwork.aid.post/fictional-groceries"
    private val linkable = listOf(LinkableRequest(requestUri, "Fictional grocery run", "requester"))
    private fun group(role: String, status: String = "active") = Group("g1", "Fictional pantry crew", "",
        "Share surplus food.", status, role,
        listOf(GroupRoom("r1", "General", "active", true), GroupRoom("r2", "Old room", "closed", false)),
        listOf(GroupPerson(did, role)))
    private fun data(role: String, status: String = "active") =
        MyGroups(listOf(group(role, status)), emptyList(), emptyList())
    private fun open(role: String) = GroupsState(data(role), openId = "g1")

    private class Recorder(initial: GroupsState, private val linkable: List<LinkableRequest>) : GroupsActions {
        var state by mutableStateOf(initial)
        val asked = mutableListOf<String>()
        override fun reload() {}
        override fun open(id: String?) { state = state.copy(openId = id, notice = null) }
        override fun leave(id: String) {}
        override fun editToken(value: String) {}
        override fun respond(accept: Boolean) {}
        override fun withdraw(application: Application) {}
        override fun editLink(value: String) {}
        override fun find() {}
        override fun editIntroduction(value: String) {}
        override fun apply() {}
        override fun decide(request: JoinRequest, approve: Boolean) {}
        override fun editInvitee(value: String) {}
        override fun chooseInviteRole(role: String) {}
        override fun invite() {}
        override fun revoke(invitation: OutgoingInvitation) {}
        override fun changeRole(person: GroupPerson, role: String) {}
        override fun remove(person: GroupPerson) {}
        override fun transfer(person: GroupPerson) {}
        override fun editGroup(form: GroupForm?) { state = state.copy(newGroup = form, linkable = linkable) }
        override fun editRoom(form: RoomForm?) { state = state.copy(newRoom = form, linkable = linkable) }
        override fun loadLinkable() { asked += "linkable" }
        override fun createGroup() { asked += "create ${state.newGroup!!.visibility} ${state.newGroup!!.link}" }
        override fun createRoom() { asked += "room ${state.newRoom!!.name} ${state.newRoom!!.link}" }
        override fun closeRoom(room: GroupRoom) { asked += "closeRoom ${room.id}" }
        override fun closeGroup() { asked += "close" }
    }

    private fun show(initial: GroupsState, fontScale: Float = 1f): Recorder {
        val recorder = Recorder(initial, linkable)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        GroupsPanel(recorder.state, did, recorder)
                    }
                }
            }
        }
        return recorder
    }
    private fun tag(value: String) = compose.onNodeWithTag(value)
    private fun text(value: String) = compose.onNodeWithText(value, substring = true)

    @Test fun aGroupNeedsANameAndAPurposeAndLinksOnlyAListedRequest() {
        val screen = show(GroupsState(data("member")))
        tag("groups.new").performScrollTo().performClick()
        text("Every member must already be authorized").performScrollTo().assertIsDisplayed()
        tag("groups.create").performScrollTo().assertIsNotEnabled()
        tag("groups.name").performScrollTo().performTextInput("Fictional seed swap")
        tag("groups.purpose").performScrollTo().performTextInput("Share seeds.")
        tag("groups.visibility").performScrollTo().performClick()
        tag("groups.visibility.public").performClick()
        tag("groups.linkedRequest").performScrollTo().assertTextEquals("Not linked to a request").performClick()
        tag("groups.linkedRequest.$requestUri").performClick()
        tag("groups.linkedRequest").assertTextEquals("Fictional grocery run · your request")
        tag("groups.create").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("create public $requestUri"), screen.asked)
        compose.runOnIdle { screen.state = screen.state.copy(linkable = null) }
        tag("groups.linkedRequest").assertDoesNotExist()
        tag("groups.linkable.retry").performScrollTo().performClick()
        assertEquals("linkable", screen.asked.last())
        tag("groups.new.cancel").performScrollTo().performClick()
        tag("groups.name").assertDoesNotExist()
    }

    @Test fun aModeratorCreatesAndClosesRoomsButNotTheGroup() {
        val screen = show(open("moderator"))
        text("General · Linked request").performScrollTo().assertIsDisplayed()
        text("Old room · Closed").performScrollTo().assertIsDisplayed()
        tag("groups.closeRoom.r2").assertDoesNotExist()
        tag("groups.close").assertDoesNotExist()
        tag("groups.closeRoom.r1").performScrollTo().performClick()
        text("cannot be reopened").assertIsDisplayed()
        tag("groups.closeRoom.cancel").performClick()
        assertTrue(screen.asked.isEmpty())
        tag("groups.closeRoom.r1").performScrollTo().performClick()
        tag("groups.closeRoom.confirm").performClick()
        tag("groups.newRoom").performScrollTo().performClick()
        tag("groups.addRoom").performScrollTo().assertIsNotEnabled()
        tag("groups.roomName").performScrollTo().performTextInput("Planning")
        tag("groups.addRoom").performScrollTo().performClick()
        assertEquals(listOf("closeRoom r1", "room Planning "), screen.asked)
    }

    @Test fun anOwnerConfirmsBeforeClosingAndAQuestionClosesWithTheRole() {
        val screen = show(open("owner"))
        tag("groups.close").performScrollTo().performClick()
        text("Pending invitations and join requests are cancelled").assertExists()
        tag("groups.close.cancel").performClick()
        assertTrue(screen.asked.isEmpty())
        tag("groups.close").performScrollTo().performClick()
        tag("groups.close.confirm").performClick()
        assertEquals(listOf("close"), screen.asked)
        tag("groups.close").performScrollTo().performClick()
        compose.runOnIdle { screen.state = open("member") }
        for (value in listOf("groups.close.confirm", "groups.close", "groups.closeRoom.r1", "groups.newRoom")) {
            tag(value).assertDoesNotExist()
        }
        assertEquals(listOf("close"), screen.asked)
    }

    @Test fun aLostAnswerIsNotShownAsClosedAndAClosedGroupCannotBeOpened() {
        val screen = show(open("owner").copy(notice = GroupsNotice(GroupsArea.GROUP_CLOSE, "OFFLINE")))
        tag("groups.notice.group_close").performScrollTo().assertTextContains("did not confirm", substring = true)
        compose.runOnIdle { screen.state = GroupsState(data("owner", "closed"), notice = GroupsNotice(GroupsArea.GROUP_CLOSE)) }
        tag("groups.notice.group_close").performScrollTo().assertTextEquals("Group updated.")
        tag("groups.open.g1").performScrollTo().assertIsNotEnabled()
    }

    @Test fun controlsStayReachableOnANarrowScreenWithLargeText() {
        val screen = show(GroupsState(data("owner"), newGroup = GroupForm("Fictional", "", "Share."), linkable = linkable),
            fontScale = 2f)
        listOf("groups.name", "groups.purpose", "groups.visibility", "groups.linkedRequest", "groups.create",
            "groups.new.cancel").forEach { tag(it).performScrollTo().assertIsDisplayed() }
        compose.runOnIdle { screen.state = open("owner").copy(newRoom = RoomForm("Planning"), linkable = linkable) }
        listOf("groups.closeRoom.r1", "groups.roomName", "groups.addRoom", "groups.close")
            .forEach { tag(it).performScrollTo().assertIsDisplayed() }
        tag("groups.close").performScrollTo().performClick()
        tag("groups.close.confirm").assertIsDisplayed()
        tag("groups.close.cancel").assertIsDisplayed()
    }
}
