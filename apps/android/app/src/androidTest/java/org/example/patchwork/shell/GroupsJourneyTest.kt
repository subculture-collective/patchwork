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

class GroupsJourneyTest {
    @get:Rule val compose = createComposeRule()

    private val did = "did:plc:alice"
    private fun group(role: String) = Group("g1", "Fictional pantry crew", "A fictional group.", "Share surplus food.", "active",
        role, listOf(GroupRoom("r1", "General", "active", false)), listOf(GroupPerson(did, role)))
    private val invitation = Invitation("i1", "Fictional tool library", "did:plc:carol", "member", "2099-01-01T00:00:00Z")
    private val pending = Application("a1", "g2", "Fictional garden", "I can help on Saturdays.", "pending", "2099-01-01T00:00:00Z")
    private val found = PublicGroup("g3", "Fictional repair circle", "Fix things together.", "", 4)
    private val data = MyGroups(listOf(group("member")), listOf(invitation), listOf(pending))

    /** Records what the panel asks for. The view model's own behaviour has JVM tests. */
    private class Recorder(initial: GroupsState) : GroupsActions {
        var state by mutableStateOf(initial)
        val asked = mutableListOf<String>()
        override fun reload() { asked += "reload" }
        override fun open(id: String?) { state = state.copy(openId = id, notice = null) }
        override fun leave(id: String) { asked += "leave $id" }
        override fun editToken(value: String) { state = state.copy(token = value) }
        override fun respond(accept: Boolean) { asked += "respond $accept" }
        override fun withdraw(application: Application) { asked += "withdraw ${application.id}" }
        override fun editLink(value: String) { state = state.copy(link = value) }
        override fun find() { asked += "find" }
        override fun editIntroduction(value: String) { state = state.copy(introduction = value) }
        override fun apply() { asked += "apply" }
        override fun decide(request: JoinRequest, approve: Boolean) { asked += "decide" }
        override fun editInvitee(value: String) {}
        override fun chooseInviteRole(role: String) {}
        override fun invite() { asked += "invite" }
        override fun revoke(invitation: OutgoingInvitation) { asked += "revoke" }
        override fun changeRole(person: GroupPerson, role: String) { asked += "role" }
        override fun remove(person: GroupPerson) { asked += "remove" }
        override fun transfer(person: GroupPerson) { asked += "transfer" }
        override fun editGroup(form: GroupForm?) {}
        override fun editRoom(form: RoomForm?) {}
        override fun loadLinkable() {}
        override fun createGroup() {}
        override fun createRoom() {}
        override fun closeRoom(room: GroupRoom) {}
        override fun closeGroup() {}
    }

    private fun show(initial: GroupsState, fontScale: Float = 1f): Recorder {
        val recorder = Recorder(initial)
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

    @Test fun memberOpensAGroupAndLeavesOnlyAfterConfirming() {
        val screen = show(GroupsState(data))
        tag("groups.open.g1").performScrollTo().performClick()
        compose.onNodeWithText("General").performScrollTo().assertIsDisplayed()
        text("You · Member").performScrollTo().assertIsDisplayed()
        tag("groups.leave").performScrollTo().performClick()
        tag("groups.leave.cancel").performClick()
        assertTrue(screen.asked.isEmpty())
        tag("groups.leave").performScrollTo().performClick()
        tag("groups.leave.confirm").performClick()
        assertEquals(listOf("leave g1"), screen.asked)
        // Removed elsewhere: the group is gone and the member is told no more than that.
        compose.runOnIdle {
            screen.state = GroupsState(data.copy(groups = emptyList()),
                notice = GroupsNotice(GroupsArea.GROUPS, "GROUP_NOT_FOUND"))
        }
        tag("groups.notice.groups").performScrollTo().assertTextEquals("This group is unavailable.")
        tag("groups.open.g1").assertDoesNotExist()
    }

    @Test fun anOwnerReadsWhyTheyCannotLeaveAndANewRoleRemovesTheAction() {
        val screen = show(GroupsState(data, openId = "g1"))
        tag("groups.leave").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { screen.state = screen.state.copy(data = data.copy(groups = listOf(group("owner")))) }
        tag("groups.leave").assertDoesNotExist()
        tag("groups.owner").performScrollTo().assertTextContains("Transfer ownership", substring = true)
        tag("groups.back").performScrollTo().performClick()
        tag("groups.open.g1").assertExists()
    }

    @Test fun invitationsNeedATokenAndApplicationsCanBeWithdrawn() {
        val screen = show(GroupsState(data))
        text("Invited by did:plc:carol as Member").performScrollTo().assertIsDisplayed()
        tag("groups.accept").performScrollTo().assertIsNotEnabled()
        tag("groups.token").performScrollTo().performTextInput("fictional-token")
        tag("groups.accept").performScrollTo().assertIsEnabled().performClick()
        tag("groups.decline").performScrollTo().performClick()
        tag("groups.withdraw.a1").performScrollTo().performClick()
        assertEquals(listOf("respond true", "respond false", "withdraw a1"), screen.asked)
        compose.runOnIdle { screen.state = screen.state.copy(busy = true) }
        tag("groups.accept").performScrollTo().assertIsNotEnabled()
        tag("groups.withdraw.a1").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            screen.state = GroupsState(data.copy(invitations = emptyList(),
                applications = listOf(pending.copy(status = "withdrawn"))),
                notice = GroupsNotice(GroupsArea.INVITATION, "GROUP_INVITATION_EXPIRED"))
        }
        tag("groups.notice.invitation").performScrollTo().assertTextEquals("The invitation has expired.")
        text("Withdrawn.").performScrollTo().assertIsDisplayed()
        tag("groups.withdraw.a1").assertDoesNotExist()
    }

    @Test fun aSharedLinkLeadsToAnApplicationOrOnlyToUnavailable() {
        val screen = show(GroupsState(data))
        tag("groups.link").performScrollTo().performTextInput("fictional-link")
        tag("groups.find").performScrollTo().performClick()
        compose.runOnIdle { screen.state = screen.state.copy(notice = GroupsNotice(GroupsArea.LINK, "GROUP_NOT_FOUND")) }
        tag("groups.notice.link").performScrollTo().assertTextEquals("This group is unavailable.")
        tag("groups.apply").assertDoesNotExist()
        compose.runOnIdle { screen.state = screen.state.copy(found = found, notice = null) }
        text("4 members").performScrollTo().assertIsDisplayed()
        tag("groups.apply").performScrollTo().assertIsNotEnabled()
        tag("groups.introduction").performScrollTo().performTextInput("I can help.")
        tag("groups.apply").performScrollTo().performClick()
        assertEquals(listOf("find", "apply"), screen.asked)
        compose.runOnIdle { screen.state = screen.state.copy(found = found.copy(id = "g2")) }
        tag("groups.pending").assertExists()
        tag("groups.apply").assertDoesNotExist()
        compose.runOnIdle { screen.state = screen.state.copy(found = found.copy(id = "g1")) }
        tag("groups.member").assertExists()
        tag("groups.apply").assertDoesNotExist()
    }

    @Test fun loadingEmptyAndOfflineAreDistinct() {
        val screen = show(GroupsState(busy = true))
        tag("groups.loading").assertIsDisplayed()
        tag("groups.none").assertDoesNotExist()
        compose.runOnIdle { screen.state = GroupsState(notice = GroupsNotice(GroupsArea.LOAD, "OFFLINE")) }
        tag("groups.notice.load").assertTextContains("Could not reach Patchwork", substring = true)
        tag("groups.none").assertDoesNotExist()
        tag("groups.refresh").performClick()
        assertEquals(listOf("reload"), screen.asked)
        compose.runOnIdle { screen.state = GroupsState(MyGroups(emptyList(), emptyList(), emptyList())) }
        tag("groups.none").assertIsDisplayed()
        tag("groups.notice.load").assertDoesNotExist()
    }

    @Test fun controlsStayReachableOnANarrowScreenWithLargeText() {
        show(GroupsState(data, found = found), fontScale = 2f)
        listOf("groups.open.g1", "groups.token", "groups.accept", "groups.decline", "groups.withdraw.a1", "groups.link",
            "groups.find", "groups.introduction", "groups.apply").forEach { tag(it).performScrollTo().assertIsDisplayed() }
        tag("groups.open.g1").performScrollTo().performClick()
        tag("groups.leave").performScrollTo().assertIsDisplayed().performClick()
        tag("groups.leave.confirm").assertIsDisplayed()
        tag("groups.leave.cancel").assertIsDisplayed()
    }
}
