package org.example.patchwork.shell

import android.content.ClipDescription
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.example.patchwork.shell.discovery.*
import org.example.patchwork.shell.organizations.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class OrganizationsJourneyTest {
    @get:Rule val compose = createComposeRule()

    private fun fixture(name: String) = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets
        .open("$name.json").bufferedReader().use { it.readText() })
    private val token = fixture("organization-invitation").getString("token")
    private val library = fixture("organization-created").getJSONObject("organization").getString("id")
    private val profile = OrganizationProfileInfo("Fictional Tool Library", "Fictional organization for native tests.",
        "visitor-created", "", "", "A public listing does not imply participation or endorsement.")
    private val members = listOf("owner", "admin", "steward", "member")
        .map { OrganizationMember("did:plc:fictional$it", it) }
    private fun opened(role: String) = OrganizationsState(listOf(MyOrganization(library, profile, role)), library,
        Roster(library, members, mapOf("did:plc:fictionaladmin" to "admin.example.test")))

    private val done = mutableListOf<String>()
    private val actions = object : OrganizationsActions {
        override fun reload() { done += "reload" }
        override fun open(id: String?) { done += "open $id" }
        override fun editToken(value: String) { done += "token" }
        override fun accept() { done += "accept" }
        override fun editName(value: String) { done += "name" }
        override fun editDescription(value: String) { done += "description" }
        override fun create() { done += "create" }
        override fun editInvitee(value: String) { done += "invitee" }
        override fun chooseInviteRole(role: String) { done += "inviteRole $role" }
        override fun invite() { done += "invite" }
        override fun changeRole(member: OrganizationMember, role: String) { done += "role ${member.role} $role" }
        override fun remove(member: OrganizationMember) { done += "remove ${member.role}" }
    }

    private var state by mutableStateOf(OrganizationsState())
    private fun show() = compose.setContent {
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { OrganizationsPanel(state, actions) }
        }
    }
    private fun tag(name: String) = compose.onNodeWithTag(name)

    @Test fun loadingEmptyAndErrorAreDistinctAndTheFormsAskForText() {
        state = OrganizationsState(busy = true)
        show()
        tag("organizations.loading").assertExists()
        tag("organizations.empty").assertDoesNotExist()
        tag("organizations.create").assertIsNotEnabled()
        compose.runOnIdle { state = OrganizationsState(loadFailure = R.string.member_offline) }
        tag("organizations.retry").performScrollTo().performClick()
        compose.runOnIdle { state = OrganizationsState(emptyList()) }
        tag("organizations.error").assertDoesNotExist()
        tag("organizations.empty").assertExists()
        tag("organizations.accept").performScrollTo().assertIsNotEnabled()
        tag("organizations.create").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(token = token, name = "Fictional Tool Library") }
        tag("organizations.accept").performScrollTo().assertIsEnabled().performClick()
        tag("organizations.create").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { state = state.copy(name = "x".repeat(161)) }
        tag("organizations.create").assertIsNotEnabled()
        assertEquals(listOf("reload", "accept", "create"), done)
    }

    @Test fun anOwnerManagesEveryoneElseAndInvitesAFoundAccount() {
        state = opened("owner")
        show()
        tag("organizations.remove.did:plc:fictionalowner").assertDoesNotExist()
        tag("organizations.role.did:plc:fictionaladmin").performScrollTo().performClick()
        tag("organizations.role.did:plc:fictionaladmin.member").performClick()
        tag("organizations.remove.did:plc:fictionalmember").performScrollTo().performClick()
        tag("organizations.invite").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(found = Account("did:plc:fictionalinvitee", "invitee.example.test")) }
        tag("organizations.invite").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("role admin member", "remove member", "invite"), done)
        compose.runOnIdle { state = state.copy(code = token) }
        tag("organizations.code").performScrollTo().assertTextEquals(token)
        tag("organizations.copy").performScrollTo().assertIsEnabled()
    }

    @Test fun actionsGoAwayWithTheRoleThatAllowedThem() {
        state = opened("admin")
        show()
        tag("organizations.remove.did:plc:fictionaladmin").assertDoesNotExist()
        tag("organizations.role.did:plc:fictionalmember").performScrollTo().performClick()
        tag("organizations.role.did:plc:fictionalmember.admin").assertDoesNotExist()
        tag("organizations.role.did:plc:fictionalmember.steward").performClick()
        compose.runOnIdle { state = opened("member").copy(code = token,
            notice = OrganizationsNotice(OrganizationsArea.MEMBERS, R.string.organizations_role_forbidden)) }
        tag("organizations.notice").assertExists()
        tag("organizations.remove.did:plc:fictionalmember").assertDoesNotExist()
        tag("organizations.invite").assertDoesNotExist()
        tag("organizations.code").assertDoesNotExist()
    }

    @Test fun aCopiedInvitationCodeIsMarkedAsSensitive() {
        val clip = sensitiveClip("One-time invitation token", token)
        assertEquals(token, clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
    }

    @Test fun thePublicProfileShowsWhatTheWebShows() {
        val card = PublicDiscoveryDecoder.organization(fixture("discovery-organization-profile"))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DiscoveryPanel(DiscoveryState(DiscoveryQuery(DiscoveryKind.ORGANIZATIONS), selected = card),
                        {}, {}, {}, {})
                }
            }
        }
        compose.onNodeWithText(card.title).assertExists()
        // In the language of the app, whatever language the server's sentence is in.
        compose.onNodeWithText(InstrumentationRegistry.getInstrumentation().targetContext
            .getString(R.string.discovery_non_participation)).assertExists()
        tag("organizations.source").performScrollTo().assertIsDisplayed()
    }
}
