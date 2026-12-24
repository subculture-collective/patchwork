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
import org.example.patchwork.shell.organizations.Account
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The group-admin journey on screen. The requests and refusals have JVM tests in GroupAdminTest. */
class GroupAdminJourneyTest {
    @get:Rule val compose = createComposeRule()

    private val did = "did:plc:alice"
    private val bob = GroupPerson("did:plc:bob", "moderator")
    private val carol = GroupPerson("did:plc:carol", "member")
    private fun group(role: String) = Group("g1", "Fictional pantry crew", "", "Share surplus food.", "active", role,
        emptyList(), listOf(GroupPerson(did, role), bob, carol))
    private val invitation = OutgoingInvitation("i1", "g1", "did:plc:erin", "member", "2099-01-01T00:00:00Z")
    private val request = JoinRequest("a1", "g1", "did:plc:dana", "A fictional introduction.", "2099-01-01T00:00:00Z")
    private fun data(role: String) = MyGroups(listOf(group(role)), emptyList(), emptyList(), listOf(invitation), listOf(request))
    private fun state(role: String) = GroupsState(data(role), openId = "g1",
        handles = mapOf("did:plc:bob" to "bob.example.test", "did:plc:carol" to "carol.example.test"))

    private class Recorder(initial: GroupsState) : GroupsActions {
        var state by mutableStateOf(initial)
        val asked = mutableListOf<String>()
        override fun reload() { asked += "reload" }
        override fun open(id: String?) { state = state.copy(openId = id, notice = null) }
        override fun leave(id: String) { asked += "leave $id" }
        override fun editToken(value: String) {}
        override fun respond(accept: Boolean) {}
        override fun withdraw(application: Application) {}
        override fun editLink(value: String) {}
        override fun find() {}
        override fun editIntroduction(value: String) {}
        override fun apply() {}
        override fun decide(request: JoinRequest, approve: Boolean) { asked += "decide ${request.id} $approve" }
        override fun editInvitee(value: String) { state = state.copy(invitee = value) }
        override fun chooseInviteRole(role: String) { state = state.copy(inviteRole = role) }
        override fun invite() { asked += "invite ${state.inviteRole}" }
        override fun revoke(invitation: OutgoingInvitation) { asked += "revoke ${invitation.id}" }
        override fun changeRole(person: GroupPerson, role: String) { asked += "role ${person.did} $role" }
        override fun remove(person: GroupPerson) { asked += "remove ${person.did}" }
        override fun transfer(person: GroupPerson) { asked += "transfer ${person.did}" }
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

    @Test fun anOwnerConfirmsBeforeRemovingRevokingOrGivingTheGroupAway() {
        val screen = show(state("owner"))
        text("@bob.example.test · Moderator").performScrollTo().assertIsDisplayed()
        for ((button, kind, warning) in listOf(
            Triple("groups.remove.did:plc:carol", "remove", "end their room access"),
            Triple("groups.transfer.did:plc:bob", "transfer", "You will become a moderator"),
            Triple("groups.revoke.i1", "revoke", "token will stop working"),
        )) {
            tag(button).performScrollTo().performClick()
            text(warning).assertIsDisplayed()
            tag("groups.$kind.cancel").performClick()
            assertTrue(screen.asked.isEmpty())
        }
        tag("groups.remove.did:plc:carol").performScrollTo().performClick()
        tag("groups.remove.confirm").performClick()
        tag("groups.transfer.did:plc:bob").performScrollTo().performClick()
        tag("groups.transfer.confirm").performClick()
        tag("groups.revoke.i1").performScrollTo().performClick()
        tag("groups.revoke.confirm").performClick()
        tag("groups.demote.did:plc:bob").performScrollTo().performClick()
        tag("groups.promote.did:plc:carol").performScrollTo().performClick()
        tag("groups.approve.a1").performScrollTo().performClick()
        tag("groups.refuse.a1").performScrollTo().performClick()
        assertEquals(listOf("remove did:plc:carol", "transfer did:plc:bob", "revoke i1", "role did:plc:bob member",
            "role did:plc:carol moderator", "decide a1 true", "decide a1 false"), screen.asked)
        // The owner has no way to leave: the group must be given away first.
        tag("groups.leave").assertDoesNotExist()
        tag("groups.owner").performScrollTo().assertTextContains("Transfer ownership", substring = true)
    }

    @Test fun aModeratorMayOnlyRemoveMembersAndInviteThem() {
        val screen = show(state("moderator"))
        tag("groups.remove.did:plc:carol").performScrollTo().assertIsDisplayed()
        tag("groups.remove.did:plc:bob").assertDoesNotExist()
        tag("groups.transfer.did:plc:carol").assertDoesNotExist()
        tag("groups.promote.did:plc:carol").assertDoesNotExist()
        tag("groups.inviteRole").performScrollTo().performClick()
        tag("groups.inviteRole.member").assertExists()
        tag("groups.inviteRole.moderator").assertDoesNotExist()
        tag("groups.approve.a1").assertExists()
        assertTrue(screen.asked.isEmpty())
    }

    @Test fun anOrdinaryMemberGetsNoneOfItAndAQuestionClosesWithTheRole() {
        val screen = show(state("owner"))
        tag("groups.remove.did:plc:carol").performScrollTo().performClick()
        tag("groups.remove.confirm").assertExists()
        compose.runOnIdle { screen.state = state("member") }
        for (value in listOf("groups.remove.confirm", "groups.remove.did:plc:carol", "groups.invitee", "groups.revoke.i1",
            "groups.approve.a1", "groups.request.a1")) tag(value).assertDoesNotExist()
        assertTrue(screen.asked.isEmpty())
    }

    @Test fun invitingNeedsAFoundAccountAndARefusalIsSaidInWords() {
        val screen = show(state("owner"))
        tag("groups.invite").performScrollTo().assertIsNotEnabled()
        tag("groups.invitee").performScrollTo().performTextInput("erin.example.test")
        compose.runOnIdle { screen.state = screen.state.copy(account = Account("did:plc:erin", "erin.example.test")) }
        tag("groups.lookup").performScrollTo().assertTextEquals("Found @erin.example.test.")
        tag("groups.invite").performScrollTo().performClick()
        assertEquals(listOf("invite member"), screen.asked)
        compose.runOnIdle {
            screen.state = screen.state.copy(issued = IssuedInvitation("did:plc:erin", "fictional-one-time-token"))
        }
        tag("groups.code").performScrollTo().assertTextEquals("fictional-one-time-token")
        tag("groups.copy").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            screen.state = state("moderator").copy(notice = GroupsNotice(GroupsArea.MEMBERS, "GROUP_OWNER_REQUIRED"))
        }
        tag("groups.notice.members").performScrollTo().assertTextContains("Only the group owner", substring = true)
        tag("groups.code").assertDoesNotExist()
        compose.runOnIdle {
            screen.state = state("member").copy(notice = GroupsNotice(GroupsArea.REQUESTS, "GROUP_JOIN_CLOSED"))
        }
        // The outcome stays although the controls are gone.
        tag("groups.notice.requests").performScrollTo().assertTextEquals("The join request is no longer pending.")
    }

    @Test fun adminControlsStayReachableOnANarrowScreenWithLargeText() {
        show(state("owner").copy(account = Account("did:plc:erin", "erin.example.test")), fontScale = 2f)
        listOf("groups.approve.a1", "groups.refuse.a1", "groups.promote.did:plc:carol", "groups.transfer.did:plc:carol",
            "groups.remove.did:plc:carol", "groups.invitee", "groups.inviteRole", "groups.invite", "groups.revoke.i1")
            .forEach { tag(it).performScrollTo().assertIsDisplayed() }
        tag("groups.transfer.did:plc:carol").performScrollTo().performClick()
        tag("groups.transfer.confirm").assertIsDisplayed()
        tag("groups.transfer.cancel").assertIsDisplayed()
    }
}
