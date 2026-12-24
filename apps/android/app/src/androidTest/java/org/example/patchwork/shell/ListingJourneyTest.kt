package org.example.patchwork.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import org.example.patchwork.shell.discovery.*
import org.example.patchwork.shell.listing.*
import org.example.patchwork.shell.posting.AidCategory
import org.example.patchwork.shell.posting.PostingDraft
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ListingJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val uri = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
    private val now = Instant.parse("2026-11-16T12:00:00Z")
    private val card = PublicCard(uri, "Fictional Community Kitchen", "", "sourced-public", category = "food-bank",
        phone = "+1-202-555-0100", sourceName = "Fictional source", retrievedAt = "2026-11-10T00:00:00.000Z")

    private fun listing(name: String): Listing {
        val body = InstrumentationRegistry.getInstrumentation().context.assets.open("$name.json")
            .bufferedReader().use { it.readText() }
        return ListingDecoder.decode(JSONObject(body), uri, now)
    }
    private fun state(name: String) = ListingState(ListingTarget(uri, "all", card), listing(name))

    private fun show(state: () -> ListingState, retry: () -> Unit = {}, ask: (PostingDraft) -> Unit = {},
        act: (ListingAction) -> Boolean = { true }) {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ListingPanel(state(), "https://web.example.test", retry, act, ask)
                }
            }
        }
    }
    private fun press(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()

    @Test fun listingOpensContactAppsSharesItsPageAndPrints() {
        val actions = mutableListOf<ListingAction>()
        show({ state("listing-detail") }) { actions.add(it) }
        compose.onNodeWithTag("listing.address").performScrollTo().assertTextContains("100 Example Street", substring = true)
        compose.onNodeWithTag("listing.lastChecked").assertDoesNotExist()
        compose.onNodeWithText("Availability not confirmed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Published hours").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Before you visit").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("listing.confirmed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("listing.source").performScrollTo().assertTextContains("Fictional source", substring = true)
        for (tag in listOf("website", "call", "directions", "share", "print")) press("listing.$tag")
        compose.runOnIdle {
            assertEquals(ListingAction.Open("https://resources.example.test/info"), actions[0])
            assertEquals(ListingAction.Open("tel:+12025550100"), actions[1])
            assertEquals(ListingAction.Open("geo:41.0,-87.0?q=41.0,-87.0"), actions[2])
            assertEquals(ListingAction.Share("Fictional Community Kitchen",
                "https://web.example.test/places/fictional-community-kitchen"), actions[3])
            val page = (actions[4] as ListingAction.Print).page.html()
            assertTrue(page.contains("100 Example Street"))
            assertTrue(page.contains("https://web.example.test/places/fictional-community-kitchen"))
        }
        compose.onNodeWithTag("listing.unopened").assertDoesNotExist()
    }

    @Test fun askingTheCommunityHandsOverARequestToFinish() {
        val asked = mutableListOf<PostingDraft>()
        var state by mutableStateOf(state("listing-detail"))
        show({ state }, ask = { asked += it })
        press("listing.ask")
        compose.runOnIdle { state = state.copy(target = state.target.copy(searchedZip = "60601")) }
        press("listing.ask")
        compose.runOnIdle {
            val request = PostingDraft(title = "I need help accessing Fictional Community Kitchen.", postalCode = "60000",
                category = AidCategory.FOOD)
            assertEquals(listOf(request, request.copy(postalCode = "60601")), asked)
        }
    }

    @Test fun expiredAddressIsDatedAndAWithheldOneHasNoDirections() {
        var state by mutableStateOf(state("listing-detail-expired"))
        show({ state })
        compose.onNodeWithTag("listing.address").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("listing.lastChecked").performScrollTo().assertTextContains("2026", substring = true)
        compose.runOnIdle { state = state("listing-detail-no-address") }
        compose.onNodeWithTag("listing.address").assertDoesNotExist()
        compose.onNodeWithTag("listing.directions").assertDoesNotExist()
        compose.onNodeWithTag("listing.approximate").performScrollTo().assertIsDisplayed()
    }

    @Test fun missingPhoneAppsLeaveTheTextToUse() {
        show({ state("listing-detail") }) { false }
        press("listing.call")
        compose.onNodeWithTag("listing.unopened").performScrollTo().assertTextContains("+1-202-555-0100", substring = true)
        press("listing.directions")
        compose.onNodeWithTag("listing.unopened").performScrollTo().assertTextContains("100 Example Street", substring = true)
        press("listing.print")
        compose.onNodeWithTag("listing.printFailed").performScrollTo().assertIsDisplayed()
    }

    @Test fun failedReadShowsTheSavedSummaryWithoutAnAddressAndAGoneListingShowsNothing() {
        val target = ListingTarget(uri, "all", card)
        var state by mutableStateOf(ListingState(target))
        var retries = 0
        show({ state }, { retries++ })
        compose.onNodeWithTag("listing.loading").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("listing.call").assertDoesNotExist()
        compose.runOnIdle { state = ListingState(target, failure = "REQUEST_FAILED") }
        compose.onNodeWithTag("listing.saved").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("listing.call").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("listing.address").assertDoesNotExist()
        compose.onNodeWithTag("listing.directions").assertDoesNotExist()
        compose.onNodeWithTag("listing.print").assertDoesNotExist()
        press("listing.retry")
        compose.runOnIdle { assertEquals(1, retries) }
        compose.runOnIdle { state = ListingState(target, failure = "NOT_FOUND") }
        compose.onNodeWithTag("listing.error").performScrollTo().assertTextContains("not available", substring = true)
        compose.onNodeWithTag("listing.call").assertDoesNotExist()
        compose.onNodeWithTag("listing.saved").assertDoesNotExist()
        compose.onNodeWithTag("listing.retry").assertDoesNotExist()
    }

    @Test fun onlyPublicResourcesOpenTheFullListing() {
        var state by mutableStateOf(DiscoveryState(DiscoveryQuery(DiscoveryKind.RESOURCES),
            DiscoveryResult(PublicPage(listOf(card), 1, 1, false, now), false)))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DiscoveryPanel(state, {}, { state = state.copy(selected = it) },
                        { state = state.copy(selected = null, linked = null) }, {}) { Text("opened ${it.uri}") }
                }
            }
        }
        compose.onNodeWithTag("discovery.card").performScrollTo().performClick()
        compose.onNodeWithText("opened $uri").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            state = DiscoveryState(DiscoveryQuery(DiscoveryKind.ORGANIZATIONS), selected = card.copy(id = "organization"))
        }
        compose.onNodeWithText("opened $uri").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(linked = uri) }
        compose.onNodeWithText("opened $uri").performScrollTo().assertIsDisplayed()
    }
}
