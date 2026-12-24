package org.example.patchwork.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import java.time.Instant
import org.example.patchwork.shell.discovery.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class FilterJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val now = Instant.parse("2026-11-16T12:00:00Z")
    private val card = PublicCard("at://did:example:fixture/resource/one", "Fictional Community Kitchen",
        "A fictional public example.", "synthetic", distanceKm = 8.0)
    private val registry = SaveableStateRegistry(null) { true }
    private var state by mutableStateOf(DiscoveryState(DiscoveryQuery(DiscoveryKind.RESOURCES),
        DiscoveryResult(PublicPage(listOf(card), 1, 1, false, now), false)))
    private val searches = mutableListOf<DiscoveryQuery>()
    private val nearby = mutableListOf<DiscoveryQuery>()

    private fun show() {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        DiscoveryPanel(state, { searches.add(it); state = state.copy(query = it) }, {}, {}, {},
                            near = { nearby.add(it) }, clearArea = { state = state.copy(position = null) })
                    }
                }
            }
        }
    }
    private fun tap(tag: String) { compose.onNodeWithTag(tag).performScrollTo().performClick() }
    private fun choose(menu: String, choice: String) { tap(menu); compose.onNodeWithTag("$menu.$choice").performClick() }

    @Test fun filtersAreAppliedShownAndTakenOffOneAtATimeOrAllTogether() {
        show()
        choose("discovery.service", "food")
        choose("discovery.program", "wic")
        choose("discovery.category", "food-bank")
        tap("discovery.libraries")
        tap("discovery.apply")
        val applied = searches.last()
        assertEquals(listOf("food", "wic", "food-bank", "true"),
            listOf(applied.service, applied.program, applied.category, applied.includeLibraries.toString()))

        compose.onNodeWithContentDescription("Remove filter: WIC nutrition program").performScrollTo().performClick()
        assertEquals("", searches.last().program)
        assertEquals("food", searches.last().service)
        compose.onNodeWithTag("discovery.chip.PROGRAM").assertDoesNotExist()
        // The menu follows the filter that was taken off, so the next search does not bring it back.
        tap("discovery.apply")
        assertEquals("", searches.last().program)

        tap("discovery.clear")
        assertEquals(DiscoveryQuery(DiscoveryKind.RESOURCES), searches.last())
        compose.onNodeWithTag("discovery.filters").assertDoesNotExist()
    }

    @Test fun requestsFilterByUrgencyAndAgeAndTheTypeComesOff() {
        state = DiscoveryState(defaultQuery(DiscoveryKind.REQUESTS))
        show()
        choose("discovery.urgency", "4")
        choose("discovery.age", "168")
        tap("discovery.apply")
        assertEquals(4, searches.last().urgency)
        assertEquals(168, searches.last().maxAgeHours)
        assertEquals("open", searches.last().status)
        tap("discovery.chip.TYPE")
        assertEquals(DiscoveryKind.POSTS, searches.last().kind)
        assertEquals(4, searches.last().urgency)
    }

    @Test fun aDeniedPermissionSaysSoAndLeavesZipSearchWorking() {
        show()
        // Nothing asks for the position until the button is pressed.
        assertTrue(nearby.isEmpty())
        tap("discovery.near")
        assertEquals(1, nearby.size)
        compose.runOnIdle { state = state.copy(problem = LocationProblem.DENIED) }
        compose.onNodeWithTag("discovery.location.problem").performScrollTo()
            .assertTextContains("did not allow", substring = true)
        compose.onNodeWithTag("discovery.zip").performScrollTo().performTextInput("60601")
        tap("discovery.apply")
        assertEquals("60601", searches.last().postalCode)
        for (problem in LocationProblem.entries) {
            compose.runOnIdle { state = state.copy(problem = problem) }
            compose.onNodeWithTag("discovery.location.problem").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("discovery.near").assertIsEnabled()
        }
    }

    @Test fun aPositionSearchShowsDistancesAndNeverSavesThePosition() {
        show()
        compose.onNodeWithTag("discovery.zip").performScrollTo().performTextInput("60601")
        compose.runOnIdle { state = state.copy(position = GeoPoint.coarse(11.111111, -22.222222)) }
        compose.onNodeWithTag("discovery.location.active").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("discovery.distance", useUnmergedTree = true).assertTextEquals("About 5 mi from you")
        // The unapplied ZIP is dropped, so the next search stays near the phone.
        tap("discovery.apply")
        assertEquals("", searches.last().postalCode)
        compose.onNodeWithTag("discovery.search").performScrollTo().performTextInput("saved-marker")
        compose.runOnIdle {
            val saved = registry.performSave().toString()
            assertTrue(saved.contains("saved-marker"))
            assertFalse(saved.contains("11.11"))
            assertFalse(saved.contains("22.22"))
        }
        tap("discovery.area.clear")
        compose.onNodeWithTag("discovery.location.active").assertDoesNotExist()
    }
}
