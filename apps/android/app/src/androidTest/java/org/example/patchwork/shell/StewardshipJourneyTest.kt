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
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import org.example.patchwork.shell.listing.*
import org.example.patchwork.shell.organizations.*
import org.example.patchwork.shell.stewardship.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Claiming a listing, following the claim and reconfirming on time, on the shared fixtures. */
class StewardshipJourneyTest {
    @get:Rule val compose = createComposeRule()

    private fun fixture(name: String) = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets
        .open("$name.json").bufferedReader().use { it.readText() })
    private fun <T> rows(name: String, key: String, row: JSONObject.() -> T): List<T> =
        fixture(name).getJSONArray(key).let { all -> List(all.length()) { all.getJSONObject(it).row() } }

    private val library = fixture("organization-created").getJSONObject("organization").getString("id")
    private val profile = OrganizationProfileInfo("Fictional Tool Library", "", "visitor-created", "", "", "")
    private val claims = rows("resource-claim-list", "claims") {
        Claim(getString("claim_id"), getString("resource_uri"), getString("organization_id"),
            getString("organization_name"), getString("applicant_did"), getString("status"), getString("evidence"),
            if (isNull("decision_reason")) "" else getString("decision_reason"))
    }
    private val stewardships = rows("stewardship-list", "stewardships") {
        Stewardship(getString("id"), getString("organizationId"), getString("resourceUri"), getString("stewardDid"),
            getString("status"), getString("reconfirmDueAt"))
    }
    private val resources = rows("stewardship-resources", "resources") {
        StewardedResource(getString("uri"), getString("name"), !isNull("stewardship"))
    }
    private val members = rows("organization-members", "members") {
        OrganizationMember(getString("memberDid"), getString("role"))
    }
    private val bikeShed = stewardships[0].id
    private val garden = stewardships[1].id
    private val pantry = stewardships[2].id
    private val steward = "did:plc:fictionalsteward"

    private fun organization(role: String) = MyOrganization(library, profile, role)
    private fun lists(role: String) = StewardshipState(listOf(organization(role)), claims, library,
        Holdings(library, stewardships, resources, if (role == "owner") members else emptyList(), emptyMap()))

    private val done = mutableListOf<String>()
    private val claimActions = object : ClaimActions {
        override fun retry() { done += "retry" }
        override fun start() { done += "start" }
        override fun chooseOrganization(id: String) { done += "organization" }
        // The field gets its text back, as in the app. Without that the keyboard can send the same text twice.
        override fun editEvidence(value: String) { done += "evidence"; claim = claim.copy(evidence = value) }
        override fun submit() { done += "submit" }
        override fun cancel() { done += "cancel" }
    }
    private val listActions = object : StewardshipActions {
        override fun reload() { done += "reload" }
        override fun select(id: String) { done += "select" }
        override fun reconfirm(item: Stewardship) { done += "reconfirm ${item.id}" }
        override fun chooseResource(uri: String) { done += "resource $uri" }
        override fun chooseSteward(did: String) { done += "steward $did" }
        override fun assign() { done += "assign" }
    }

    private var claim by mutableStateOf(ClaimState())
    private var claimStatus by mutableStateOf("unclaimed")
    private var list by mutableStateOf(StewardshipState())
    private var viewer by mutableStateOf("did:plc:fictionalowner")

    private fun scrolling(content: @Composable ColumnScope.() -> Unit) = compose.setContent {
        MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState()), content = content) }
    }
    private fun showClaim() = scrolling { ClaimPanel(claim, claimStatus, claimActions) }
    private fun showLists() = scrolling {
        StewardshipPanel(list, viewer, listActions) { Instant.parse("2026-11-20T00:00:00Z") }
    }
    private fun tag(name: String) = compose.onNodeWithTag(name)
    private fun count(name: String) = compose.onAllNodesWithTag(name).fetchSemanticsNodes().size

    @Test fun claimingAListingFromItsPageNeedsAnOrganizationAndEvidence() {
        val uri = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
        val listing = ListingDecoder.decode(fixture("listing-detail"), uri, Instant.parse("2026-11-16T12:00:00Z"))
        claim = ClaimState(uri, emptyList())
        scrolling {
            ListingPanel(ListingState(ListingTarget(uri, "all"), listing), "https://web.example.test", {}, { true }, {},
                claim = { ClaimPanel(claim, it.source?.claimStatus.orEmpty(), claimActions) })
        }
        tag("claim.start").performScrollTo().performClick()
        compose.runOnIdle { claim = claim.copy(formOpen = true, organizations = listOf(organization("owner"))) }
        tag("claim.submit").performScrollTo().assertIsNotEnabled()
        tag("claim.evidence").performScrollTo().performTextInput("x")
        compose.runOnIdle { claim = claim.copy(evidence = "Too short.") }
        tag("claim.submit").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { claim = claim.copy(evidence = claims[0].evidence) }
        tag("claim.submit").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { claim = claim.copy(busy = true) }
        tag("claim.submit").assertIsNotEnabled()
        tag("claim.cancel").assertIsNotEnabled()
        assertEquals(listOf("start", "evidence", "submit"), done)
    }

    @Test fun openDecidedTakenAndUnknownClaimsEachReadDifferently() {
        claim = ClaimState("uri", listOf(claims[0]), formOpen = true, organizations = listOf(organization("owner")),
            notice = R.string.stewardship_submitted)
        showClaim()
        compose.onNodeWithText("Fictional Tool Library · Pending review").assertExists()
        tag("claim.none").assertExists()
        tag("claim.submit").assertDoesNotExist()
        compose.runOnIdle { claim = ClaimState("uri", listOf(claims[1])) }
        compose.onNodeWithText("Review reason: ${claims[1].reason}").assertExists()
        tag("claim.start").assertExists()
        compose.runOnIdle { claim = ClaimState("uri", emptyList(), taken = true, notice = R.string.stewardship_taken) }
        tag("claim.start").assertDoesNotExist()
        tag("claim.notice").assertExists()
        compose.runOnIdle { claim = ClaimState("uri", emptyList()); claimStatus = "claimed" }
        tag("claim.taken").assertExists()
        tag("claim.start").assertDoesNotExist()
        compose.runOnIdle { claim = ClaimState("uri", listOf(claims[2])) }
        tag("claim.taken").assertDoesNotExist()
        compose.onNodeWithText("Fictional Tool Library · Approved").assertExists()
        compose.runOnIdle { claimStatus = "disputed" }
        tag("claim.unknown").assertExists()
        tag("claim.start").assertDoesNotExist()
        compose.runOnIdle {
            claimStatus = "unclaimed"
            claim = ClaimState("uri", loadFailure = R.string.member_offline, formOpen = true)
        }
        tag("claim.retry").performScrollTo().performClick()
        tag("claim.submit").assertDoesNotExist()
        compose.runOnIdle { claim = ClaimState("uri", emptyList(), formOpen = true, organizations = emptyList()) }
        tag("claim.none").assertExists()
        assertEquals(listOf("retry"), done)
    }

    @Test fun reconfirmingAsksFirstAndSendsOneRequest() {
        list = lists("owner")
        showLists()
        tag("stewardship.standing.$bikeShed").performScrollTo()
            .assertTextContains("Reconfirmation is due", substring = true)
        tag("stewardship.standing.$garden").performScrollTo().assertTextContains("Expired", substring = true)
        tag("stewardship.standing.$pantry").performScrollTo().assertTextContains("Confirmed", substring = true)
        tag("stewardship.reconfirm.$bikeShed").performScrollTo().performClick()
        tag("stewardship.confirm.no").performClick()
        tag("stewardship.confirm").assertDoesNotExist()
        assertTrue(done.isEmpty())
        tag("stewardship.reconfirm.$bikeShed").performScrollTo().performClick()
        compose.onNodeWithText("Fictional Bike Shed are still right", substring = true).assertExists()
        tag("stewardship.confirm.yes").performClick()
        tag("stewardship.confirm").assertDoesNotExist()
        compose.runOnIdle { list = list.copy(busy = true) }
        tag("stewardship.reconfirm.$bikeShed").performScrollTo().assertIsNotEnabled()
        assertEquals(listOf("reconfirm $bikeShed"), done)
    }

    @Test fun eachRoleIsOfferedOnlyItsOwnActions() {
        list = lists("steward")
        viewer = steward
        showLists()
        tag("stewardship.reconfirm.$pantry").assertExists()
        tag("stewardship.reconfirm.$bikeShed").assertDoesNotExist()
        tag("stewardship.assign").assertDoesNotExist()
        for (role in listOf("member", "future")) {
            compose.runOnIdle { list = lists(role) }
            for (id in listOf(bikeShed, garden, pantry)) tag("stewardship.reconfirm.$id").assertDoesNotExist()
            tag("stewardship.assign").assertDoesNotExist()
        }
        compose.runOnIdle {
            list = lists("owner").let { it.copy(holdings = it.holdings!!.copy(
                stewardships = listOf(stewardships[0].copy(status = "paused")))) }
        }
        tag("stewardship.standing.$bikeShed").assertTextEquals("Status not recognized")
        tag("stewardship.reconfirm.$bikeShed").assertDoesNotExist()
    }

    @Test fun anAdminAssignsAListingToSomeoneWhoMayLookAfterIt() {
        list = lists("owner")
        showLists()
        tag("stewardship.assign").performScrollTo().assertIsNotEnabled()
        tag("stewardship.steward").performScrollTo().performClick()
        tag("stewardship.steward.did:plc:fictionalmember").assertDoesNotExist()
        tag("stewardship.steward.$steward").performClick()
        compose.runOnIdle { list = list.copy(resourceUri = resources[3].uri, stewardDid = steward) }
        tag("stewardship.assign").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("steward $steward", "assign"), done)
    }

    @Test fun loadingEmptyErrorAndClaimHistoryAreDistinct() {
        list = StewardshipState(busy = true)
        showLists()
        tag("stewardship.loading").assertExists()
        tag("stewardship.noOrganizations").assertDoesNotExist()
        tag("claim.empty").assertDoesNotExist()
        compose.runOnIdle { list = StewardshipState(loadFailure = R.string.member_offline) }
        tag("stewardship.retry").performClick()
        compose.runOnIdle { list = StewardshipState(emptyList(), emptyList()) }
        tag("stewardship.error").assertDoesNotExist()
        tag("stewardship.noOrganizations").assertExists()
        tag("claim.empty").assertExists()
        compose.runOnIdle { list = lists("member").copy(notice = R.string.stewardship_gone) }
        tag("stewardship.notice").assertExists()
        assertEquals(3, count("claim.row"))
        compose.onNodeWithText(claims[0].evidence).performScrollTo().assertIsDisplayed()
        tag("claim.view.${claims[0].id}").performScrollTo().assertIsEnabled()
        assertEquals(listOf("reload"), done)
    }

    @Test fun theListsStayUsableAtNarrowWidthAndDoubleTextSize() {
        list = lists("owner")
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        StewardshipPanel(list, viewer, listActions)
                    }
                }
            }
        }
        tag("stewardship.reconfirm.$pantry").performScrollTo().assertIsDisplayed().performClick()
        tag("stewardship.confirm.yes").assertIsDisplayed()
        tag("stewardship.confirm.no").assertIsDisplayed().performClick()
        tag("stewardship.assign").performScrollTo().assertIsDisplayed()
    }
}
